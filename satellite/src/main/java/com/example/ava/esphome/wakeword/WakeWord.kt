package com.example.ava.esphome.wakeword

import com.example.ava.wakewords.models.WakeWordWithId
import java.nio.ByteBuffer

/**
 * A wake word (or stop word) detection with optional model probability metadata
 * used for Home Assistant's server-side wake-word verification.
 */
data class WakeWordDetection(
    val id: String,
    val probability: Float = 0f,
    val probabilityCutoff: Float = 0f,
)

/**
 * Interface for detecting wake words in audio.
 */
interface WakeWord : AutoCloseable {
    /**
     * Sets the wake words to detect.
     */
    suspend fun setWakeWords(wakeWords: List<WakeWordWithId>)

    /**
     * Clears the wake words to detect.
     */
    fun clearWakeWords()

    /**
     * Detects wake words in the provided audio.
     * Returns a list of wake word ids that were detected.
     */
    fun detect(audio: ByteBuffer): List<String>

    /**
     * Detects wake words in the provided audio, returning probability metadata
     * alongside each detected ID when available.
     */
    fun detectWithMetadata(audio: ByteBuffer): List<WakeWordDetection> =
        detect(audio).map { WakeWordDetection(id = it) }
}