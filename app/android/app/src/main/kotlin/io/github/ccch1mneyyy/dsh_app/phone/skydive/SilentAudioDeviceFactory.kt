package io.github.ccch1mneyyy.dsh_app.phone.skydive

import android.content.Context
import android.media.AudioAttributes
import org.webrtc.ContextUtils
import org.webrtc.PeerConnectionFactory
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.locks.LockSupport

/**
 * Safely initializes libwebrtc without clobbering flutter_webrtc's global LogSink, and creates a
 * silent 48kHz AudioDeviceModule that never opens AudioRecord, never needs RECORD_AUDIO, and never
 * touches Bluetooth SCO or Android audio focus.
 */
object SilentAudioDeviceFactory {
    private const val SAMPLE_RATE_HZ = 48_000
    private const val FRAME_INTERVAL_NS = 10_000_000L // WebRtcAudioRecord pumps 10ms chunks -> 20ms Opus frames.
    private const val MAX_DRIFT_NS = 100_000_000L

    @Synchronized
    @Suppress("DEPRECATION") // ContextUtils.getApplicationContext() is the only way to detect prior flutter_webrtc init.
    fun ensureWebRtcInitialized(appContext: Context) {
        if (ContextUtils.getApplicationContext() != null) return
        val options = PeerConnectionFactory.InitializationOptions
            .builder(appContext.applicationContext)
            .createInitializationOptions()
        PeerConnectionFactory.initialize(options)
    }

    fun createSilentAudioDeviceModule(appContext: Context): JavaAudioDeviceModule {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val adm = JavaAudioDeviceModule.builder(appContext.applicationContext)
            .setSampleRate(SAMPLE_RATE_HZ)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .setEnableVolumeLogger(false)
            .setAudioAttributes(attributes)
            .setAudioBufferCallback(SilentPacingAudioBufferCallback())
            .createAudioDeviceModule()
        // Skip android.media.AudioRecord entirely; WebRtcAudioRecord fills emptyBytes and relies on
        // SilentPacingAudioBufferCallback to pace 10ms ticks into Opus 48000/2 silence packets.
        adm.setAudioRecordEnabled(false)
        adm.setSpeakerMute(true)
        return adm
    }

    private class SilentPacingAudioBufferCallback : JavaAudioDeviceModule.AudioBufferCallback {
        private var nextTickNs: Long = 0L

        override fun onBuffer(
            buffer: ByteBuffer,
            audioFormat: Int,
            channelCount: Int,
            sampleRate: Int,
            samplesRead: Int,
            captureTimeNs: Long,
        ): Long {
            val now = System.nanoTime()
            if (nextTickNs == 0L || now - nextTickNs > MAX_DRIFT_NS) {
                nextTickNs = now + FRAME_INTERVAL_NS
            } else {
                nextTickNs += FRAME_INTERVAL_NS
            }
            val remaining = nextTickNs - now
            if (remaining > 0L) {
                LockSupport.parkNanos(remaining)
            }
            return System.nanoTime()
        }
    }
}
