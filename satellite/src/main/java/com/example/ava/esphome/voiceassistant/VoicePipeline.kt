package com.example.ava.esphome.voiceassistant

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.example.ava.esphome.Connected
import com.example.ava.esphome.EspHomeState
import com.example.esphomeproto.api.VoiceAssistantEvent
import com.example.esphomeproto.api.VoiceAssistantEventResponse
import com.example.esphomeproto.api.voiceAssistantAnnounceFinished
import com.example.esphomeproto.api.voiceAssistantAudio
import com.example.esphomeproto.api.voiceAssistantRequest
import com.google.protobuf.ByteString
import com.google.protobuf.MessageLite
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Tracks the state of a voice pipeline run.
 */
@OptIn(UnstableApi::class)
class VoicePipeline(
    private val scope: CoroutineScope,
    private val voiceOutput: VoiceOutput,
    private val sendMessage: suspend (MessageLite) -> Unit,
    private val listeningChanged: (listening: Boolean) -> Unit,
    private val stateChanged: (state: EspHomeState) -> Unit,
    private val ended: suspend (continueConversation: Boolean) -> Unit
) {
    private var continueConversation = false
    private val micAudioBuffer = ArrayDeque<ByteString>()
    private var isRunning = false
    private var awaitingVerification = false
    private var ttsStreamUrl: String? = null
    private var ttsPlayed = false

    private var _state: EspHomeState = Listening
    val state get() = _state

    /**
     * Requests that a new pipeline run be started.
     * Calls the stateChanged and listeningChanged callbacks with the initial state.
     */
    suspend fun start(wakeWordPhrase: String = "") {
        awaitingVerification = false
        stateChanged(state)
        listeningChanged(state == Listening)
        sendMessage(voiceAssistantRequest {
            start = true
            this.wakeWordPhrase = wakeWordPhrase
        })
    }

    /**
     * Starts a Next-Generation Voice pipeline run with pre-roll wake-word audio
     * for server-side verification ("second opinion") and one-breath commands.
     *
     * Mic streaming begins immediately without announcing `Listening` or ducking
     * media yet; if Home Assistant rejects the wake word, the run ends silently.
     */
    suspend fun startWithWakeWordAudio(
        wakeWordPhrase: String,
        wakeWordId: String,
        preRollAudio: ByteString,
        probability: Float,
        probabilityCutoff: Float,
    ) {
        awaitingVerification = true
        micAudioBuffer.clear()
        // Split pre-roll into 1024-byte (32 ms) frames so it streams cleanly
        // over ESPHome's TCP API ahead of live mic audio.
        val chunkBytes = 1024
        var offset = 0
        val total = preRollAudio.size()
        while (offset < total) {
            val end = minOf(offset + chunkBytes, total)
            micAudioBuffer.addLast(preRollAudio.substring(offset, end))
            offset = end
        }
        listeningChanged(true)
        sendMessage(voiceAssistantRequest {
            start = true
            this.wakeWordPhrase = wakeWordPhrase
            if (wakeWordId.isNotEmpty()) this.wakeWordId = wakeWordId
            if (total > 0) {
                this.wakeWordAudioBytes = total
                this.wakeWordProbability = probability
                this.wakeWordProbabilityCutoff = probabilityCutoff
            }
        })
    }

    suspend fun stop() {
        val state = _state
        if (state is Responding) {
            voiceOutput.stopTTS()
            sendMessage(voiceAssistantAnnounceFinished { })
        } else if (isRunning) {
            sendMessage(voiceAssistantRequest { start = false })
        }
        isRunning = false
        awaitingVerification = false
        ttsPlayed = false
        continueConversation = false
        micAudioBuffer.clear()
        updateState(Connected)
    }

    /**
     * Handles a new voice assistant event, updating state and TTS playback as required..
     */
    suspend fun handleEvent(voiceEvent: VoiceAssistantEventResponse) {
        when (voiceEvent.eventType) {
            VoiceAssistantEvent.VOICE_ASSISTANT_RUN_START -> {
                // From this point microphone audio can be sent
                isRunning = true
                continueConversation = false
                ttsPlayed = false
                // Prepare TTS playback
                ttsStreamUrl = voiceEvent.dataList.firstOrNull { data -> data.name == "url" }?.value
                // Drain pre-roll / buffered audio immediately so HA's second-opinion
                // verifier gets the full wake word audio without waiting for the next mic chunk.
                drainMicBuffer()
                if (!awaitingVerification) {
                    // Init the player early so it gains system audio focus, this ducks any
                    // background audio whilst the microphone is capturing voice
                    voiceOutput.duck()
                    updateState(Listening)
                }
            }

            VoiceAssistantEvent.VOICE_ASSISTANT_WAKE_WORD_END,
            VoiceAssistantEvent.VOICE_ASSISTANT_STT_START -> {
                if (awaitingVerification) {
                    Timber.d("Wake word verified by Home Assistant (${voiceEvent.eventType})")
                    awaitingVerification = false
                    voiceOutput.duck()
                    stateChanged(Listening)
                }
            }

            VoiceAssistantEvent.VOICE_ASSISTANT_WAKE_WORD_REJECTED -> {
                Timber.i("Wake word rejected by Home Assistant second-opinion check; ending silently")
                awaitingVerification = false
                continueConversation = false
                // Silently end without playing an error sound or ducking.
                isRunning = false
                micAudioBuffer.clear()
                listeningChanged(false)
                _state = Connected
                stateChanged(Connected)
                ended(false)
            }

            VoiceAssistantEvent.VOICE_ASSISTANT_STT_VAD_END, VoiceAssistantEvent.VOICE_ASSISTANT_STT_END -> {
                // Received after the user has finished speaking
                updateState(Processing)
            }

            VoiceAssistantEvent.VOICE_ASSISTANT_INTENT_PROGRESS -> {
                // If the pipeline supports TTS streaming it is started here
                if (voiceEvent.dataList.firstOrNull { data -> data.name == "tts_start_streaming" }?.value == "1") {
                    ttsStreamUrl?.let {
                        ttsPlayed = true
                        voiceOutput.playTTS(it) { scope.launch { fireEnded() } }
                    }
                }
            }

            VoiceAssistantEvent.VOICE_ASSISTANT_INTENT_END -> {
                // Get whether a further response is required from the user and
                // therefore a new pipeline should be started when this one ends
                if (voiceEvent.dataList.firstOrNull { data -> data.name == "continue_conversation" }?.value == "1") {
                    continueConversation = true
                }
            }

            VoiceAssistantEvent.VOICE_ASSISTANT_TTS_START -> {
                // TTS response is being generated
                updateState(Responding)
            }

            VoiceAssistantEvent.VOICE_ASSISTANT_TTS_END -> {
                // If the pipeline doesn't support TTS streaming, play the complete TTS response now
                if (!ttsPlayed) {
                    voiceEvent.dataList.firstOrNull { data -> data.name == "url" }?.value?.let {
                        ttsPlayed = true
                        voiceOutput.playTTS(it) { scope.launch { fireEnded() } }
                    }
                }
            }

            VoiceAssistantEvent.VOICE_ASSISTANT_RUN_END -> {
                // If playback was never started, fire the ended callback,
                // otherwise it will/was fired when playback finished
                if (!ttsPlayed)
                    fireEnded()
            }

            VoiceAssistantEvent.VOICE_ASSISTANT_ERROR -> {
                val code = voiceEvent.dataList.firstOrNull { it.name == "code" }?.value ?: "unknown"
                val message = voiceEvent.dataList.firstOrNull { it.name == "message" }?.value
                    ?: "Unknown error"
                if (awaitingVerification && code == "no_wake_word") {
                    Timber.i("Wake word not confirmed by Home Assistant ($code); ending silently")
                    awaitingVerification = false
                    continueConversation = false
                    isRunning = false
                    micAudioBuffer.clear()
                    listeningChanged(false)
                    _state = Connected
                    stateChanged(Connected)
                    ended(false)
                    return
                }
                Timber.w("Voice assistant error ($code): $message")
                updateState(VoiceError(message))
                voiceOutput.playErrorSound {
                    scope.launch { fireEnded() }
                }
            }

            else -> {
                Timber.d("Unhandled voice assistant event: ${voiceEvent.eventType}")
            }
        }
    }

    private suspend fun fireEnded() {
        // Stash the value here as it will be reset by the call to stop()
        val continueConversation = this.continueConversation
        stop()
        ended(continueConversation)
    }

    /**
     * Updates the state of the pipeline and calls the listeningChanged callback
     * if the state has changed from or to Listening.
     */
    private fun updateState(state: EspHomeState) {
        if (state != _state) {
            val oldState = _state
            _state = state
            stateChanged(state)
            // Started listening
            if (state == Listening)
                listeningChanged(true)
            // Stopped listening
            else if (oldState == Listening)
                listeningChanged(false)
        }
    }

    private suspend fun drainMicBuffer() {
        while (micAudioBuffer.isNotEmpty()) {
            sendMessage(voiceAssistantAudio { data = micAudioBuffer.removeFirst() })
        }
    }

    /**
     * If the pipeline is not in the Listening state, drops the microphone audio.
     * Else either buffers the audio internally if the pipeline is not yet ready,
     * or sends any buffered audio and the new audio.
     */
    suspend fun processMicAudio(audio: ByteString) {
        if (_state != Listening)
            return
        if (!isRunning) {
            micAudioBuffer.add(audio)
            Timber.d("Buffering mic audio, current size: ${micAudioBuffer.size}")
        } else {
            drainMicBuffer()
            sendMessage(voiceAssistantAudio { data = audio })
        }
    }
}