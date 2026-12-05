package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.atomic.AtomicBoolean

/** A request can outlive its page while JNI finishes, but can never become current again. */
internal class ChatPreloadTicket(initiallyVisible: Boolean) {
    private val active = AtomicBoolean(initiallyVisible)
    fun isCurrent(): Boolean = active.get()
    fun invalidate() { active.set(false) }
}

/** Invalidate queued work synchronously on pause or disposal, without cancelling native init. */
@Composable
internal fun ForegroundPreloadEffect(vararg keys: Any?, start: (() -> Boolean) -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, *keys) {
        var ticket: ChatPreloadTicket? = null
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    ticket?.invalidate()
                    val current = ChatPreloadTicket(true)
                    ticket = current
                    start(current::isCurrent)
                }
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> {
                    ticket?.invalidate()
                    ticket = null
                }
                else -> Unit
            }
        }
        // Registration synchronously catches up to the current lifecycle state.
        // Observe events directly so even a very fast pause/resume creates a fresh ticket.
        lifecycle.addObserver(observer)
        onDispose {
            ticket?.invalidate()
            lifecycle.removeObserver(observer)
        }
    }
}
