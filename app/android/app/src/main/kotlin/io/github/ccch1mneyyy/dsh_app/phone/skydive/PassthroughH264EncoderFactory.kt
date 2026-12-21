package io.github.ccch1mneyyy.dsh_app.phone.skydive

import org.webrtc.CapturerObserver
import org.webrtc.EncodedImage
import org.webrtc.JavaI420Buffer
import org.webrtc.VideoCodecInfo
import org.webrtc.VideoCodecStatus
import org.webrtc.VideoEncoder
import org.webrtc.VideoEncoderFactory
import org.webrtc.VideoFrame
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

/**
 * Zero-transcode H.264 encoder factory that passes pre-encoded Annex-B frames from MediaCodec
 * directly into libwebrtc's RTP packetizer without EGL or software re-encoding.
 */
class PassthroughH264EncoderFactory(
    private val onKeyFrameRequested: () -> Unit,
) : VideoEncoderFactory {
    internal data class QueuedFrame(
        val frame: PackedFrame,
        val timestampNs: Long,
    )

    private val queueLock = Any()
    private val pendingFrames = ArrayDeque<QueuedFrame>(MAX_PENDING_FRAMES)

    private val bufferLock = Any()
    private var reusableBuffer: JavaI420Buffer? = null
    private var reusableW = 0
    private var reusableH = 0
    private var released = false

    private val h264Codec = VideoCodecInfo(
        H264_NAME,
        linkedMapOf(
            VideoCodecInfo.H264_FMTP_LEVEL_ASYMMETRY_ALLOWED to "1",
            VideoCodecInfo.H264_FMTP_PACKETIZATION_MODE to "1",
            VideoCodecInfo.H264_FMTP_PROFILE_LEVEL_ID to VideoCodecInfo.H264_CONSTRAINED_BASELINE_3_1,
        ),
        emptyList(),
    )

    override fun getSupportedCodecs(): Array<VideoCodecInfo> = arrayOf(h264Codec)

    override fun createEncoder(info: VideoCodecInfo): VideoEncoder? {
        if (!info.name.equals(H264_NAME, ignoreCase = true)) return null
        return PassthroughH264Encoder(
            pollNextFrame = ::pollNextFrame,
            onKeyFrameRequested = onKeyFrameRequested,
        )
    }

    fun enqueueAndTrigger(frame: PackedFrame, timestampNs: Long, observer: CapturerObserver) {
        val triggerBuffer: JavaI420Buffer = synchronized(bufferLock) {
            if (released) return
            if (reusableBuffer == null || reusableW != frame.width || reusableH != frame.height) {
                reusableBuffer?.release()
                reusableBuffer = JavaI420Buffer.allocate(frame.width, frame.height)
                reusableW = frame.width
                reusableH = frame.height
            }
            val buf = reusableBuffer!!
            // VideoFrame does not retain its buffer in its constructor, so retain one ref for it.
            buf.retain()
            buf
        }

        synchronized(queueLock) {
            if (pendingFrames.size >= MAX_PENDING_FRAMES) {
                val nonKeyIdx = pendingFrames.indexOfFirst { !it.frame.isKeyFrame }
                if (nonKeyIdx >= 0) {
                    pendingFrames.removeAt(nonKeyIdx)
                } else {
                    pendingFrames.removeFirst()
                }
            }
            pendingFrames.addLast(QueuedFrame(frame, timestampNs))
        }

        val videoFrame = VideoFrame(triggerBuffer, 0, timestampNs)
        try {
            observer.onFrameCaptured(videoFrame)
        } finally {
            videoFrame.release()
        }
    }

    fun releaseResources() {
        synchronized(queueLock) {
            pendingFrames.clear()
        }
        synchronized(bufferLock) {
            released = true
            reusableBuffer?.release()
            reusableBuffer = null
            reusableW = 0
            reusableH = 0
        }
    }

    private fun pollNextFrame(): QueuedFrame? = synchronized(queueLock) {
        pendingFrames.removeFirstOrNull()
    }

    private companion object {
        private const val H264_NAME = "H264"
        private const val MAX_PENDING_FRAMES = 4
    }
}

internal class PassthroughH264Encoder(
    private val pollNextFrame: () -> PassthroughH264EncoderFactory.QueuedFrame?,
    private val onKeyFrameRequested: () -> Unit,
) : VideoEncoder {
    @Volatile
    private var callback: VideoEncoder.Callback? = null
    private val lastKeyFrameRequestMs = AtomicLong(Long.MIN_VALUE)

    override fun initEncode(
        settings: VideoEncoder.Settings,
        encodeCallback: VideoEncoder.Callback,
    ): VideoCodecStatus {
        callback = encodeCallback
        return VideoCodecStatus.OK
    }

    override fun release(): VideoCodecStatus {
        callback = null
        return VideoCodecStatus.OK
    }

    override fun encode(frame: VideoFrame, info: VideoEncoder.EncodeInfo): VideoCodecStatus {
        val keyRequested = info.frameTypes?.any { it == EncodedImage.FrameType.VideoFrameKey } == true
        if (keyRequested) {
            maybeRequestKeyFrame()
        }

        val queued = pollNextFrame() ?: return VideoCodecStatus.NO_OUTPUT
        val cb = callback ?: return VideoCodecStatus.UNINITIALIZED

        // Native WebRTC requires a direct ByteBuffer for EncodedImage.
        val bytes = queued.frame.bytes
        val direct = ByteBuffer.allocateDirect(bytes.size)
        direct.put(bytes)
        direct.flip()

        val encoded = EncodedImage.builder()
            .setBuffer(direct, null)
            .setEncodedWidth(queued.frame.width)
            .setEncodedHeight(queued.frame.height)
            .setCaptureTimeNs(frame.timestampNs)
            .setFrameType(
                if (queued.frame.isKeyFrame) {
                    EncodedImage.FrameType.VideoFrameKey
                } else {
                    EncodedImage.FrameType.VideoFrameDelta
                },
            )
            .setRotation(0)
            .createEncodedImage()
        try {
            cb.onEncodedFrame(encoded, VideoEncoder.CodecSpecificInfoH264())
        } finally {
            encoded.release()
        }
        return VideoCodecStatus.OK
    }

    override fun setRateAllocation(
        allocation: VideoEncoder.BitrateAllocation,
        framerate: Int,
    ): VideoCodecStatus = VideoCodecStatus.OK

    override fun getScalingSettings(): VideoEncoder.ScalingSettings = VideoEncoder.ScalingSettings.OFF

    override fun getImplementationName(): String = "SkydivePassthroughH264"

    private fun maybeRequestKeyFrame() {
        val nowMs = System.nanoTime() / 1_000_000L
        val prev = lastKeyFrameRequestMs.get()
        if (prev == Long.MIN_VALUE || nowMs - prev >= KEYFRAME_DEBOUNCE_MS) {
            if (lastKeyFrameRequestMs.compareAndSet(prev, nowMs)) {
                onKeyFrameRequested()
            }
        }
    }

    private companion object {
        private const val KEYFRAME_DEBOUNCE_MS = 1_500L
    }
}
