package dev.kestrel.linux.system

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Low-Latency Linux PulseAudio -> Android AAudio/AudioTrack PCM Bridge:
 * Streams raw 48kHz 16-bit stereo PCM from PulseAudio `module-simple-protocol-tcp`
 * on `127.0.0.1:47293` straight into Android's low-latency audio fast path,
 * with proper Android AudioFocus ducking/pause on phone calls and voice messages.
 */
class KestrelAudioBridge(
    private val context: Context,
    private val scope: CoroutineScope,
    private val port: Int = 47293,
) {
    private var streamJob: Job? = null
    @Volatile
    private var activeTrack: AudioTrack? = null
    @Volatile
    private var pausedByFocus: Boolean = false
    private var focusRequest: AudioFocusRequest? = null

    private val audioManager: AudioManager?
        get() = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        val tr = activeTrack ?: return@OnAudioFocusChangeListener
        runCatching {
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    tr.setVolume(0.18f)
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS -> {
                    pausedByFocus = true
                    tr.setVolume(0f)
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    pausedByFocus = false
                    tr.setVolume(1.0f)
                }
            }
        }
    }

    fun start() {
        if (streamJob?.isActive == true) return
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener(focusListener)
            .build()
        focusRequest = req
        runCatching { audioManager?.requestAudioFocus(req) }

        streamJob = scope.launch(Dispatchers.IO) {
            val sampleRate = 48_000
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(1920)

            val track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build(),
                    )
                    .setBufferSizeInBytes(minBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build()
            }.getOrNull() ?: return@launch

            activeTrack = track
            val pcmBuf = ByteArray(1920) // 10ms @ 48kHz stereo s16le for tight A/V lip-sync
            val maxBacklogBytes = 11520 // 60ms ceiling: auto-drain stale TCP backlog to prevent A/V drift
            try {
                track.play()
                while (isActive) {
                    var sock: Socket? = null
                    try {
                        sock = Socket()
                        sock.tcpNoDelay = true
                        sock.receiveBufferSize = 8192
                        sock.connect(InetSocketAddress("127.0.0.1", port), 1500)
                        val input = sock.getInputStream()
                        while (isActive) {
                            val avail = input.available()
                            if (avail > maxBacklogBytes) {
                                // Align skipped bytes to 4-byte stereo s16le frame boundary
                                val toSkip = ((avail - 3840) and -4).toLong()
                                if (toSkip > 0) input.skip(toSkip)
                            }
                            val n = input.read(pcmBuf)
                            if (n <= 0) break
                            if (!pausedByFocus) {
                                track.write(pcmBuf, 0, n, AudioTrack.WRITE_BLOCKING)
                            }
                        }
                    } catch (_: Throwable) {
                        delay(800L)
                    } finally {
                        runCatching { sock?.close() }
                    }
                }
            } finally {
                activeTrack = null
                runCatching { track.stop() }
                runCatching { track.release() }
            }
        }
    }

    fun stop() {
        streamJob?.cancel()
        streamJob = null
        focusRequest?.let { req ->
            runCatching { audioManager?.abandonAudioFocusRequest(req) }
        }
        focusRequest = null
    }
}
