package tools.fmc.companion.hub

import java.util.zip.CRC32

/** Wire format of CMF Hub (see docs/protocol.md): `CH` + cmd + little-endian body. Mirrors watch/crates/cmf-hub/src/logic.rs. */
object Hub {
    const val HELLO = 0x01; const val LIST_REQ = 0x10; const val PLAY = 0x11; const val CTRL = 0x12; const val CREDIT = 0x14
    const val REC_META = 0x20; const val REC_CHUNK = 0x21; const val REC_END = 0x22
    const val HS_REQ = 0x30; const val HS_TOGGLE = 0x31; const val HS_QR_REQ = 0x32
    const val PHONE_REQ = 0x40; const val PHONE_ACT = 0x41
    const val ITEM = 0x18; const val OPEN = 0x19; const val ADPCM = 0x1A; const val CLOSE = 0x1B; const val STATE = 0x1C
    const val REC_ACK = 0x28; const val HS_STATE = 0x38; const val HS_CLIENT = 0x39; const val HS_QR_CHUNK = 0x3A
    const val PHONE_STATE = 0x48
    const val PACKAGE = "cmf-hub"

    const val ACT_TORCH = 0
    const val ACT_RINGER = 1
    const val ACT_DND = 2
    const val ACT_RING_LOUD = 3
    const val ACT_LOCK = 4

    fun isHub(m: ByteArray) = m.size >= 3 && m[0] == 'C'.code.toByte() && m[1] == 'H'.code.toByte()

    fun frame(cmd: Int, vararg body: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write('C'.code); out.write('H'.code); out.write(cmd)
        for (b in body) out.write(b)
        return out.toByteArray().also { require(it.size <= 128) { "message too long" } }
    }

    fun u16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())
    fun i16(v: Int) = u16(v and 0xFFFF)
    fun u32(v: Long) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
    fun rd16(b: ByteArray, o: Int) = (b[o].toInt() and 255) or ((b[o + 1].toInt() and 255) shl 8)
    fun rd32(b: ByteArray, o: Int) = rd16(b, o).toLong() or (rd16(b, o + 2).toLong() shl 16)

    fun crc32(d: ByteArray, off: Int = 0, len: Int = d.size) = CRC32().also { it.update(d, off, len) }.value
}

/** IMA ADPCM, block = predictor i16 LE + index u8 + 4-bit codes (low nibble first): the SDK's `cmf_wp2_app::adpcm`. */
class Adpcm {
    var pred = 0
    var idx = 0

    fun encode(pcm: ShortArray, off: Int, n: Int): ByteArray {
        val out = ByteArray(3 + n / 2)
        out[0] = pred.toByte(); out[1] = (pred shr 8).toByte(); out[2] = idx.toByte()
        for (i in 0 until n) {
            val code = encodeSample(pcm[off + i].toInt())
            if (i % 2 == 0) out[3 + i / 2] = code.toByte() else out[3 + i / 2] = (out[3 + i / 2].toInt() or (code shl 4)).toByte()
        }
        return out
    }

    private fun encodeSample(s: Int): Int {
        val step = STEP[idx]
        var diff = s - pred
        var code = 0
        if (diff < 0) { code = 8; diff = -diff }
        var d = step shr 3
        var t = step
        if (diff >= t) { code = code or 4; diff -= t; d += t }
        t = t shr 1
        if (diff >= t) { code = code or 2; diff -= t; d += t }
        t = t shr 1
        if (diff >= t) { code = code or 1; d += t }
        pred = (if (code and 8 != 0) pred - d else pred + d).coerceIn(-32768, 32767)
        idx = (idx + INDEX[code and 7]).coerceIn(0, 88)
        return code
    }

    companion object {
        val INDEX = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)
        val STEP = intArrayOf(7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
            130, 143, 157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411,
            1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487,
            12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767)

        /** PCM of one block (the first sample after the header state). */
        fun decode(block: ByteArray, off: Int = 0, len: Int = block.size): ShortArray {
            var pred = (block[off].toInt() and 255) or (block[off + 1].toInt() shl 8)
            var idx = (block[off + 2].toInt() and 255).coerceIn(0, 88)
            val out = ShortArray((len - 3) * 2)
            for (i in out.indices) {
                val byte = block[off + 3 + i / 2].toInt()
                val code = if (i % 2 == 0) byte and 15 else (byte shr 4) and 15
                val step = STEP[idx]
                var d = step shr 3
                if (code and 4 != 0) d += step
                if (code and 2 != 0) d += step shr 1
                if (code and 1 != 0) d += step shr 2
                pred = (if (code and 8 != 0) pred - d else pred + d).coerceIn(-32768, 32767)
                idx = (idx + INDEX[code and 7]).coerceIn(0, 88)
                out[i] = pred.toShort()
            }
            return out
        }
    }
}
