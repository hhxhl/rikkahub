package me.rerere.locallm

import com.google.ai.edge.litertlm.NoRepeatNgramConfig
import com.google.ai.edge.litertlm.RepetitionPenaltyConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingMode

/** Per-request native decoding controls; not part of the Engine or Conversation identity. */
data class LiteRtDecodingSettings(
    val repetitionPenalty: Float = 1.1f,
    val presencePenalty: Float = 0f,
    val frequencyPenalty: Float = 0f,
    val penaltyWindowSize: Int = 0,
    val noRepeatNgramSize: Int = 0,
    val ngramWindowSize: Int = 0,
) {
    init {
        require(repetitionPenalty.isFinite() && repetitionPenalty >= 1f)
        require(presencePenalty.isFinite())
        require(frequencyPenalty.isFinite())
        require(penaltyWindowSize >= 0)
        require(noRepeatNgramSize >= 0)
        require(ngramWindowSize >= 0)
    }

    internal fun nativePenalty(): RepetitionPenaltyConfig? =
        if (repetitionPenalty == 1f && presencePenalty == 0f && frequencyPenalty == 0f) null
        else RepetitionPenaltyConfig(
            repetitionPenalty = repetitionPenalty,
            presencePenalty = presencePenalty,
            frequencyPenalty = frequencyPenalty,
            windowSize = penaltyWindowSize,
        )

    internal fun nativeNgram(): NoRepeatNgramConfig? =
        if (noRepeatNgramSize == 0) null
        else NoRepeatNgramConfig(
            noRepeatNgramSize = noRepeatNgramSize,
            windowSize = ngramWindowSize,
        )
}

/** Preserve legacy OFF/ON and the SDK default lossless acceptance. */
internal fun nativeSpeculativeConfig(enabled: Boolean, adaptive: Boolean): SpeculativeDecodingConfig =
    SpeculativeDecodingConfig(mode = when {
        !enabled -> SpeculativeDecodingMode.OFF
        adaptive -> SpeculativeDecodingMode.ADAPTIVE
        else -> SpeculativeDecodingMode.ON
    })
