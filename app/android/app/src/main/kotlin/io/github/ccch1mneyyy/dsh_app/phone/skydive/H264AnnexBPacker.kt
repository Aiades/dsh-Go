package io.github.ccch1mneyyy.dsh_app.phone.skydive

import java.io.ByteArrayOutputStream

data class PackedFrame(
    val bytes: ByteArray,
    val isKeyFrame: Boolean,
    val width: Int,
    val height: Int,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PackedFrame) return false
        return isKeyFrame == other.isKeyFrame &&
            width == other.width &&
            height == other.height &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + isKeyFrame.hashCode()
        result = 31 * result + width
        result = 31 * result + height
        return result
    }
}

/**
 * Normalizes raw Annex-B H.264 access units to 4-byte start codes (`00 00 00 01`), caches SPS/PPS,
 * drops pre-IDR delta frames on start or resize, and prepends SPS+PPS onto every IDR without
 * duplicating parameter sets when the encoder already prepends them.
 */
class H264AnnexBPacker {
    private var cachedSps: ByteArray? = null
    private var cachedPps: ByteArray? = null
    private var awaitingIdr: Boolean = true
    private var lastIdr: PackedFrame? = null
    private var lastWidth: Int = 0
    private var lastHeight: Int = 0

    @Synchronized
    fun reset() {
        cachedSps = null
        cachedPps = null
        awaitingIdr = true
        lastIdr = null
        lastWidth = 0
        lastHeight = 0
    }

    @Synchronized
    fun lastIdrFrame(): PackedFrame? = lastIdr

    @Synchronized
    fun processFrame(data: ByteArray, isKeyFrameHint: Boolean, width: Int, height: Int): PackedFrame? {
        if (data.isEmpty() || width <= 0 || height <= 0) return null

        if (lastWidth != 0 && lastHeight != 0 && (lastWidth != width || lastHeight != height)) {
            reset()
        }

        val nalus = splitAnnexBNalus(data)
        if (nalus.isEmpty()) return null

        var hasIdr = false
        var hasVcl = false
        for (nalu in nalus) {
            when (nalu[0].toInt() and 0x1F) {
                NAL_SPS -> cachedSps = nalu
                NAL_PPS -> cachedPps = nalu
                NAL_IDR_SLICE -> {
                    hasIdr = true
                    hasVcl = true
                }
                NAL_NON_IDR_SLICE, NAL_DPA, NAL_DPB, NAL_DPC -> {
                    hasVcl = true
                }
            }
        }
        lastWidth = width
        lastHeight = height

        if (!hasVcl) {
            // Codec-config (SPS/PPS only) or SEI-only packet: parameter sets are now cached.
            return null
        }

        if (hasIdr) {
            val sps = cachedSps ?: return null
            val pps = cachedPps ?: return null
            val out = ByteArrayOutputStream(data.size + sps.size + pps.size + 16)
            writeStartCodeNalu(out, sps)
            writeStartCodeNalu(out, pps)
            for (nalu in nalus) {
                val nalType = nalu[0].toInt() and 0x1F
                // Strip inline SPS/PPS so KEY_PREPEND_HEADER_TO_SYNC_FRAMES=1 never produces duplicates.
                if (nalType == NAL_SPS || nalType == NAL_PPS) continue
                writeStartCodeNalu(out, nalu)
            }
            val packed = PackedFrame(
                bytes = out.toByteArray(),
                isKeyFrame = true,
                width = width,
                height = height,
            )
            awaitingIdr = false
            lastIdr = packed
            return packed
        }

        if (awaitingIdr) {
            return null
        }

        val out = ByteArrayOutputStream(data.size + nalus.size * 4)
        for (nalu in nalus) {
            writeStartCodeNalu(out, nalu)
        }
        return PackedFrame(
            bytes = out.toByteArray(),
            isKeyFrame = false,
            width = width,
            height = height,
        )
    }

    private fun writeStartCodeNalu(out: ByteArrayOutputStream, nalu: ByteArray) {
        out.write(START_CODE_4)
        out.write(nalu)
    }

    private fun splitAnnexBNalus(data: ByteArray): List<ByteArray> {
        val starts = ArrayList<Pair<Int, Int>>(4) // (startCodeOffset, payloadOffset)
        var i = 0
        val n = data.size
        while (i + 2 < n) {
            if (data[i] == ZERO && data[i + 1] == ZERO) {
                if (i + 3 < n && data[i + 2] == ZERO && data[i + 3] == ONE) {
                    starts += i to (i + 4)
                    i += 4
                    continue
                }
                if (data[i + 2] == ONE) {
                    starts += i to (i + 3)
                    i += 3
                    continue
                }
            }
            i++
        }
        if (starts.isEmpty()) return emptyList()

        val result = ArrayList<ByteArray>(starts.size)
        for (idx in starts.indices) {
            val payloadStart = starts[idx].second
            val payloadEnd = if (idx + 1 < starts.size) starts[idx + 1].first else n
            if (payloadEnd > payloadStart) {
                result += data.copyOfRange(payloadStart, payloadEnd)
            }
        }
        return result
    }

    private companion object {
        private const val ZERO: Byte = 0
        private const val ONE: Byte = 1
        private val START_CODE_4 = byteArrayOf(0, 0, 0, 1)

        private const val NAL_NON_IDR_SLICE = 1
        private const val NAL_DPA = 2
        private const val NAL_DPB = 3
        private const val NAL_DPC = 4
        private const val NAL_IDR_SLICE = 5
        private const val NAL_SPS = 7
        private const val NAL_PPS = 8
    }
}
