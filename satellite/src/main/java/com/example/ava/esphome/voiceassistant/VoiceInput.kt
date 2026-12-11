package com.example.ava.esphome.voiceassistant

import com.example.ava.esphome.microphone.Microphone
import com.example.ava.esphome.wakeword.WakeWord
import com.example.ava.settings.SettingState
import com.example.ava.wakewords.models.WakeWordWithId
import com.google.protobuf.ByteString
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.isActive
import java.util.concurrent.atomic.AtomicBoolean

/** 1.5 seconds of 16 kHz, 16-bit mono PCM audio (32 bytes/ms * 1500 ms). */
internal const val PRE_ROLL_AUDIO_BYTES = 16000 * 2 * 3 / 2

/**
 * Fixed-capacity circular byte buffer holding the most recent PCM audio
 * leading up to a wake word detection for server-side verification.
 */
internal class PcmRingBuffer(val capacity: Int = PRE_ROLL_AUDIO_BYTES) {
    private val data = ByteArray(capacity)
    private var writePos = 0
    private var size = 0

    fun write(bytes: ByteArray) {
        if (bytes.isEmpty() || capacity <= 0) return
        if (bytes.size >= capacity) {
            bytes.copyInto(data, destinationOffset = 0, startIndex = bytes.size - capacity)
            writePos = 0
            size = capacity
            return
        }
        val firstPart = minOf(bytes.size, capacity - writePos)
        bytes.copyInto(data, destinationOffset = writePos, startIndex = 0, endIndex = firstPart)
        val remaining = bytes.size - firstPart
        if (remaining > 0) {
            bytes.copyInto(data, destinationOffset = 0, startIndex = firstPart, endIndex = bytes.size)
        }
        writePos = (writePos + bytes.size) % capacity
        size = minOf(capacity, size + bytes.size)
    }

    fun snapshot(): ByteArray {
        if (size == 0) return ByteArray(0)
        val out = ByteArray(size)
        val start = if (size < capacity) 0 else writePos
        val firstPart = minOf(size, capacity - start)
        data.copyInto(out, destinationOffset = 0, startIndex = start, endIndex = start + firstPart)
        val remaining = size - firstPart
        if (remaining > 0) {
            data.copyInto(out, destinationOffset = firstPart, startIndex = 0, endIndex = remaining)
        }
        return out
    }

    fun clear() {
        writePos = 0
        size = 0
    }
}

sealed class AudioResult {
    data class Audio(val audio: ByteString) : AudioResult()
    data class WakeDetected(
        val wakeWord: String,
        val wakeWordId: String = "",
        val preRollAudio: ByteString = ByteString.EMPTY,
        val probability: Float = 0f,
        val probabilityCutoff: Float = 0f,
    ) : AudioResult()
    class StopDetected() : AudioResult()
}

interface VoiceInput {
    /**
     * The list of wake words available for selection.
     */
    suspend fun getAvailableWakeWords(): List<WakeWordWithId>

    /**
     * The list of stop words available for selection.
     */
    suspend fun getAvailableStopWords(): List<WakeWordWithId>

    /**
     * The list of currently active wake words.
     */
    val activeWakeWords: SettingState<List<String>>

    /**
     * The list of currently active stop words.
     */
    val activeStopWords: SettingState<List<String>>

    /**
     * Whether the microphone is muted.
     */
    val muted: SettingState<Boolean>

    /**
     * Whether the microphone is currently streaming audio.
     */
    var isStreaming: Boolean

    /**
     * Starts listening to audio from the microphone for wake word detection and streaming.
     * If an active wake word or stop word is detected, emits [AudioResult.WakeDetected] or
     * [AudioResult.StopDetected] respectively. If [isStreaming] is true, [AudioResult.Audio] is
     * also emitted with the raw audio data.
     */
    fun start(): Flow<AudioResult>
}

class VoiceInputImpl(
    private val microphone: Flow<Microphone>,
    private val wakeWord: WakeWord,
    private val availableWakeWords: suspend () -> List<WakeWordWithId>,
    private val availableStopWords: suspend () -> List<WakeWordWithId>,
    override val activeWakeWords: SettingState<List<String>>,
    override val activeStopWords: SettingState<List<String>>,
    override val muted: SettingState<Boolean>,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO
) : VoiceInput {
    private data class InputConfig(
        val microphone: Microphone,
        val activeWakeWords: Map<String, WakeWordWithId>,
        val activeStopWords: Map<String, WakeWordWithId>
    )

    private val _isStreaming = AtomicBoolean(false)
    override var isStreaming: Boolean
        get() = _isStreaming.get()
        set(value) = _isStreaming.set(value)

    override suspend fun getAvailableWakeWords() = availableWakeWords()
    override suspend fun getAvailableStopWords() = availableStopWords()

    private val currentInput = combine(
        microphone,
        activeWakeWords,
        activeStopWords
    ) { microphone, activeWakeWords, activeStopWords ->
        InputConfig(
            microphone = microphone,
            activeWakeWords = getAvailableWakeWords().filter { it.id in activeWakeWords }
                .associateBy { it.id },
            activeStopWords = getAvailableStopWords().filter { it.id in activeStopWords }
                .associateBy { it.id }
        )
    }

    override fun start() = muted.flatMapLatest { muted ->
        if (muted) emptyFlow()
        else currentInput.flatMapLatest { (microphone, wakeWords, stopWords) ->
            val preRoll = PcmRingBuffer()
            channelFlow {
                while (isActive) {
                    val audio = microphone.read()
                    val chunk = ByteString.copyFrom(audio)
                    audio.rewind()
                    if (isStreaming) {
                        send(AudioResult.Audio(chunk))
                    } else {
                        preRoll.write(chunk.toByteArray())
                    }
                    // Always run audio through the models, even if not currently streaming, to keep
                    // their internal state up to date
                    wakeWord.detectWithMetadata(audio).forEach { hit ->
                        wakeWords[hit.id]?.let { detected ->
                            val preRollSnapshot = ByteString.copyFrom(preRoll.snapshot())
                            preRoll.clear()
                            send(
                                AudioResult.WakeDetected(
                                    wakeWord = detected.wakeWord.wake_word,
                                    wakeWordId = detected.id,
                                    preRollAudio = preRollSnapshot,
                                    probability = hit.probability,
                                    probabilityCutoff = hit.probabilityCutoff,
                                )
                            )
                        } ?: stopWords[hit.id]?.let {
                            send(AudioResult.StopDetected())
                        }
                    }
                }
            }.onStart {
                preRoll.clear()
                microphone.start()
                wakeWord.setWakeWords(wakeWords.values.toList() + stopWords.values.toList())
            }.onCompletion {
                preRoll.clear()
                microphone.stop()
                wakeWord.clearWakeWords()
            }.flowOn(dispatcher)
        }
    }
}