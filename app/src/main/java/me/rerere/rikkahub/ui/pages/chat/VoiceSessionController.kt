package me.rerere.rikkahub.ui.pages.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import me.rerere.asr.ASRController
import me.rerere.asr.ASRStatus
import me.rerere.asr.ReusableASRController
import me.rerere.rikkahub.R
import me.rerere.rikkahub.service.MessageQueuePausedException

enum class VoicePhase { Off, Connecting, Listening, Transcribing, Waiting, AwaitingApproval, Speaking, Error }

data class VoiceSessionState(
    val phase: VoicePhase = VoicePhase.Off,
    val transcript: String = "",
    val error: String? = null,
    val pendingReplies: Int = 0,
) {
    val isActive: Boolean get() = phase != VoicePhase.Off && phase != VoicePhase.Error
}

/** Capture and generation run independently. Only TTS owns an exclusive microphone pause. */
class VoiceSessionController(
    private val scope: CoroutineScope,
    private val getString: (Int) -> String,
    private val approvalRequired: Flow<Boolean> = flowOf(false),
    private val enqueueMessage: (String) -> Deferred<String?>,
) {
    private val mutableState = MutableStateFlow(VoiceSessionState())
    val state = mutableState.asStateFlow()
    private var job: Job? = null

    private sealed interface Event {
        data class Utterance(val text: String, val captureId: Long) : Event
        data class CaptureFailed(val error: Exception, val captureId: Long) : Event
        data class Approval(val required: Boolean) : Event
        data class Reply(val text: String?) : Event
        data class Failed(val error: Exception) : Event
    }

    fun start(
        createAsr: () -> ASRController,
        speak: (suspend (String) -> Unit)?,
        stopSpeaking: () -> Unit,
        listenWhileReplying: Boolean = true,
    ) {
        if (job?.isCompleted == false) return
        mutableState.value = VoiceSessionState(VoicePhase.Connecting)
        job = scope.launch {
            try {
                stopSpeaking()
                delay(200)
                runSession(createAsr, speak, listenWhileReplying)
            } catch (e: Exception) {
                if (e is CancellationException && !currentCoroutineContext().isActive) throw e
                mutableState.update {
                    it.copy(
                        phase = VoicePhase.Error,
                        error = when (e) {
                            is TimeoutCancellationException -> "Speech recognition timed out. Restart voice mode."
                            is MessageQueuePausedException -> getString(R.string.chat_page_voice_queue_paused)
                            else -> e.message ?: getString(R.string.chat_page_voice_failed)
                        },
                    )
                }
            } finally {
                stopSpeaking()
            }
        }
    }

    private suspend fun runSession(
        createAsr: () -> ASRController,
        speak: (suspend (String) -> Unit)?,
        listenWhileReplying: Boolean,
    ) = coroutineScope {
        val events = Channel<Event>(Channel.UNLIMITED)
        val submitted = Channel<Deferred<String?>>(Channel.UNLIMITED)
        val replies = ArrayDeque<String>()
        var asr: ASRController? = null
        var reusableAsr: ReusableASRController? = null
        var capture: Job? = null
        var captureId = 0L
        var approvalPending = false
        var awaitingApprovalReply = false

        launch(start = CoroutineStart.UNDISPATCHED) {
            approvalRequired.collect { events.send(Event.Approval(it)) }
        }

        // Await replies in submission order, without blocking capture. Queue removal returns null.
        launch {
            try {
                for (reply in submitted) events.send(Event.Reply(reply.await()))
            } catch (e: Exception) {
                if (e is CancellationException && !isActive) throw e
                events.send(Event.Failed(e))
            }
        }

        try {
            while (isActive) {
                // Approval pauses capture until the original reply has arrived.
                if (approvalPending || awaitingApprovalReply) {
                    mutableState.update {
                        it.copy(phase = if (approvalPending) VoicePhase.AwaitingApproval else VoicePhase.Waiting)
                    }
                } else {
                    // Finish any sentence already in progress before giving TTS the microphone pause.
                    if (speak != null && replies.isNotEmpty() && asr?.state?.value?.voiceTurn?.itemId == null) {
                        captureId++
                        capture?.cancelAndJoin()
                        capture = null
                        asr = null
                        mutableState.update { it.copy(phase = VoicePhase.Speaking) }
                        speak(replies.removeFirst())
                        delay(300) // Let the loudspeaker's tail decay before opening the microphone.
                        continue
                    }
                    // Turn-based mode keeps the microphone closed until every reply has arrived and been spoken.
                    if (capture == null && !listenWhileReplying && state.value.pendingReplies > 0) {
                        mutableState.update { it.copy(phase = VoicePhase.Waiting) }
                    } else if (capture == null) {
                        mutableState.update { it.copy(phase = VoicePhase.Connecting, transcript = "") }
                        val recorder = reusableAsr ?: createAsr().also { created ->
                            if (created is ReusableASRController) reusableAsr = created
                        }
                        asr = recorder
                        val id = ++captureId
                        capture = launch(start = CoroutineStart.UNDISPATCHED) {
                            try {
                                events.send(Event.Utterance(listen(recorder), id))
                            } catch (e: Exception) {
                                if (e is CancellationException && !isActive) throw e
                                events.send(Event.CaptureFailed(e, id))
                            }
                        }
                    }
                }
                when (val event = events.receive()) {
                    is Event.Approval -> {
                        if (event.required && !approvalPending) {
                            approvalPending = true
                            awaitingApprovalReply = state.value.pendingReplies > 0
                            captureId++
                            capture?.cancelAndJoin()
                            capture = null
                            asr = null
                            mutableState.update { it.copy(phase = VoicePhase.AwaitingApproval, transcript = "") }
                        } else if (!event.required) {
                            approvalPending = false
                        }
                    }
                    is Event.Utterance -> {
                        if (event.captureId != captureId || approvalPending || awaitingApprovalReply) continue
                        capture?.join()
                        capture = null
                        asr = null
                        if (event.text.isNotBlank()) {
                            val reply = enqueueMessage(event.text)
                            mutableState.update {
                                it.copy(transcript = event.text, pendingReplies =
                                    it.pendingReplies + 1)
                            }
                            submitted.send(reply)
                        }
                    }
                    is Event.Reply -> {
                        awaitingApprovalReply = false
                        mutableState.update { it.copy(pendingReplies = (it.pendingReplies - 1).coerceAtLeast(0)) }
                        event.text?.takeIf { speak != null && it.isNotBlank() }?.let { replies.addLast(it) }
                    }
                    is Event.CaptureFailed -> if (event.captureId == captureId) throw event.error
                    is Event.Failed -> throw event.error
                }
            }
        } finally {
            // A reusable Android SpeechRecognizer survives individual turns, but must be
            // destroyed exactly once on exit. Wait for listen()'s per-turn cleanup first.
            withContext(NonCancellable) {
                capture?.cancelAndJoin()
                reusableAsr?.dispose()
            }
            // Submitted messages belong to the chat queue; leaving voice mode only detaches observers.
            submitted.close()
        }
    }

    private suspend fun listen(asr: ASRController): String {
        try {
            asr.start {}
            withTimeout(15_000) {
                asr.state.first {
                    check(it.errorMessage == null) { it.errorMessage.orEmpty() }
                    it.status != ASRStatus.Connecting
                }.also {
                    check(
                        it.status == ASRStatus.Listening || it.voiceTurn.isComplete
                    ) { "Unable to start speech recognition" }
                }
            }
            val ended = withTimeout(120_000) {
                asr.state.onEach {
                    check(it.errorMessage == null) { it.errorMessage.orEmpty() }
                    check(
                        it.status == ASRStatus.Listening || it.voiceTurn.isComplete
                    ) { "Speech recognition disconnected" }
                    mutableState.update { current ->
                        current.copy(
                            phase = VoicePhase.Listening,
                            transcript = it.transcript
                        )
                    }
                }.first { it.voiceTurn.speechEnded }
            }
            asr.pauseCapture()
            mutableState.update { it.copy(phase = VoicePhase.Transcribing, transcript = ended.transcript) }
            return withTimeout(15_000) {
                asr.state.first {
                    check(it.errorMessage == null) { it.errorMessage.orEmpty() }
                    check(it.voiceTurn.isComplete || it.status == ASRStatus.Listening) {
                        "Speech recognition disconnected before the final transcript was received"
                    }
                    it.voiceTurn.isComplete
                }.voiceTurn.finalText.orEmpty()
            }
        } finally {
            if (asr is ReusableASRController) asr.finishTurn() else asr.dispose()
        }
    }

    fun stop() {
        job?.cancel()
        mutableState.value = VoiceSessionState()
    }

    /** Await microphone, audio focus and TTS cleanup before starting another session. */
    suspend fun stopAndJoin() {
        val previous = job
        stop()
        previous?.join()
    }
}
