package tools.fmc.companion.hub

import org.junit.Assert.*
import org.junit.Test

class HubCodecTest {
    @Test fun frameRoundTrip() {
        val m = Hub.frame(Hub.REC_ACK, Hub.u16(7), Hub.u32(123456L), byteArrayOf(1))
        assertTrue(Hub.isHub(m)); assertEquals(Hub.REC_ACK, m[2].toInt())
        assertEquals(7, Hub.rd16(m, 3)); assertEquals(123456L, Hub.rd32(m, 5))
    }
    @Test fun crcKnown() = assertEquals(0xCBF43926L, Hub.crc32("123456789".toByteArray()))
    @Test fun adpcmTracksSine() {
        val pcm = ShortArray(240) { (8000 * Math.sin(it * 0.2)).toInt().toShort() }
        val blk = Adpcm().encode(pcm, 0, 240)
        assertEquals(123, blk.size)
        val dec = Adpcm.decode(blk)
        assertEquals(240, dec.size)
        var err = 0L; for (i in 100 until 240) err += Math.abs(dec[i] - pcm[i])
        assertTrue("avg err ${err / 140}", err / 140 < 600)
    }
}
