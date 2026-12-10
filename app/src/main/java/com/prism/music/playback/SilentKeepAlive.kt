package com.prism.music.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal enum class SilentPulseAction {
    STOP_ALL,
    RELEASE_TRACK,
    KEEP,
    PULSE,
}

/**
 * Decides what compatibility mode's silent keep-alive should do next without holding an audio track (or AudioMix
 * wakelock) while the screen is off, while asleep, or over another app's audio.
 */
internal object SilentKeepAlivePolicy {
    fun decide(
        wanted: Boolean,
        screenOn: Boolean,
        pulsed: Boolean,
        hasFocus: Boolean,
        cardMissing: Boolean,
        inCall: Boolean,
        otherMusicActive: Boolean,
        respectOtherAudio: Boolean,
    ): SilentPulseAction {
        if (!wanted) return SilentPulseAction.STOP_ALL
        if (!screenOn) return SilentPulseAction.RELEASE_TRACK
        if (inCall || (respectOtherAudio && otherMusicActive)) return SilentPulseAction.KEEP
        return if (!pulsed || !hasFocus || cardMissing) SilentPulseAction.PULSE else SilentPulseAction.KEEP
    }
}

/**
 * Compatibility mode's silent playback: a brief zero-volume AudioTrack pulse that registers Prism as a playing media
 * app while the placeholder card is up, then immediately stops and releases the AudioTrack so AudioFlinger and the
 * kernel can enter deep sleep without holding an AudioMix wakelock.
 *
 * All track and audio-focus operations run sequentially on a single-threaded scheduled executor (`PrismSilence`) so
 * the main thread is never blocked and quick start/stop/screen transitions settle in the latest requested state.
 */
internal class SilentKeepAlive(context: Context) {
    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var track: AudioTrack? = null
    private var focus: AudioFocusRequest? = null
    private var pulsed = false
    private var stopTrackTask: ScheduledFuture<*>? = null

    /** Latest desired active state and screen state; read on [worker] so overtaken tasks see the current intent. */
    @Volatile private var wanted = false
    @Volatile private var screenOn = true

    private val worker = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "PrismSilence").apply { isDaemon = true }
    }.apply {
        (this as? ScheduledThreadPoolExecutor)?.apply {
            removeOnCancelPolicy = true
            executeExistingDelayedTasksAfterShutdownPolicy = false
        }
    }

    fun start(screenOn: Boolean, respectOtherAudio: Boolean = true) {
        wanted = true
        this.screenOn = screenOn
        submit { reconcile(cardMissing = false, respectOtherAudio = respectOtherAudio) }
    }

    fun repulse(screenOn: Boolean, respectOtherAudio: Boolean = true) {
        wanted = true
        this.screenOn = screenOn
        submit {
            if (!wanted || !this.screenOn) {
                reconcile(cardMissing = false, respectOtherAudio = respectOtherAudio)
                return@submit
            }
            pulsed = false
            reconcile(cardMissing = false, respectOtherAudio = respectOtherAudio)
        }
    }

    fun onScreenOff() {
        screenOn = false
        submit { reconcile(cardMissing = false, respectOtherAudio = true) }
    }

    fun onScreenOn(cardMissing: Boolean) {
        screenOn = true
        submit { reconcile(cardMissing = cardMissing, respectOtherAudio = true) }
    }

    fun stop() {
        wanted = false
        submit { if (!wanted) stopNow() }
    }

    fun shutdown() {
        wanted = false
        submit { stopNow() }
        worker.shutdown()
    }

    private fun submit(block: () -> Unit) {
        if (!worker.isShutdown) runCatching { worker.execute(block) }
    }

    private fun reconcile(cardMissing: Boolean, respectOtherAudio: Boolean) {
        val inCall = (audioManager?.mode ?: AudioManager.MODE_NORMAL) != AudioManager.MODE_NORMAL
        val otherMusicActive = track == null && audioManager?.isMusicActive == true
        when (
            SilentKeepAlivePolicy.decide(
                wanted = wanted,
                screenOn = screenOn,
                pulsed = pulsed,
                hasFocus = focus != null,
                cardMissing = cardMissing,
                inCall = inCall,
                otherMusicActive = otherMusicActive,
                respectOtherAudio = respectOtherAudio,
            )
        ) {
            SilentPulseAction.STOP_ALL -> stopNow()
            SilentPulseAction.RELEASE_TRACK -> releaseTrackNow()
            SilentPulseAction.KEEP -> Unit
            SilentPulseAction.PULSE -> pulseNow()
        }
    }

    private fun pulseNow() {
        releaseTrackNow()
        runCatching {
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            if (focus == null) {
                var requestRef: AudioFocusRequest? = null
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attributes)
                    .setOnAudioFocusChangeListener { change ->
                        submit {
                            if (focus !== requestRef) return@submit
                            when (change) {
                                AudioManager.AUDIOFOCUS_LOSS -> {
                                    focus = null
                                    pulsed = false
                                    releaseTrackNow()
                                }
                                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> releaseTrackNow()
                            }
                        }
                    }
                    .build()
                requestRef = request
                val granted = audioManager?.requestAudioFocus(request)
                if (granted == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    focus = request
                } else {
                    android.util.Log.i("PrismControl", "compatibility mode: audio focus not granted ($granted), skipping silent pulse")
                    return
                }
            }
            val buffer = ShortArray(PULSE_SAMPLES)
            val t = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE_HZ)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(buffer.size * 2)
                .build()
            t.write(buffer, 0, buffer.size)
            t.setVolume(0f)
            t.play()
            track = t
            pulsed = true
            stopTrackTask = worker.schedule(
                { if (track === t) releaseTrackNow() },
                PULSE_MS,
                TimeUnit.MILLISECONDS,
            )
            android.util.Log.i("PrismControl", "compatibility mode: silent pulse on (${PULSE_MS} ms)")
        }.onFailure {
            releaseTrackNow()
            android.util.Log.w("PrismControl", "compatibility mode: couldn't pulse silence: $it")
        }
    }

    private fun releaseTrackNow() {
        stopTrackTask?.cancel(false)
        stopTrackTask = null
        track?.let { t ->
            runCatching { t.stop() }
            runCatching { t.release() }
        }
        track = null
    }

    private fun stopNow() {
        releaseTrackNow()
        focus?.let { request -> runCatching { audioManager?.abandonAudioFocusRequest(request) } }
        focus = null
        pulsed = false
    }

    private companion object {
        const val SAMPLE_RATE_HZ = 8_000
        const val PULSE_MS = 500L
        const val PULSE_SAMPLES = SAMPLE_RATE_HZ / 2
    }
}
