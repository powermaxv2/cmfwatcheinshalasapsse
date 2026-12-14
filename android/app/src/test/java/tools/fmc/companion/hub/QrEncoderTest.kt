package tools.fmc.companion.hub

import org.junit.Assert.*
import org.junit.Test

class QrEncoderTest {
    @Test fun formatBitsMatchIsoStandard() {
        // ISO/IEC 18004 Table C.1: ECC Level L (01), mask 0..3
        assertEquals(0x77C4, QrEncoder.formatBitsL(0))
        assertEquals(0x72F3, QrEncoder.formatBitsL(1))
        assertEquals(0x7DAA, QrEncoder.formatBitsL(2))
        assertEquals(0x789D, QrEncoder.formatBitsL(3))
    }

    @Test fun wifiPayloadEscapesSpecialChars() {
        assertEquals("WIFI:T:WPA;S:Mon\\;WiFi;P:a\\:b\\\\c;;", QrEncoder.wifiPayload("Mon;WiFi", "a:b\\c"))
        assertEquals("WIFI:T:nopass;S:OpenNet;;", QrEncoder.wifiPayload("OpenNet", ""))
    }

    @Test fun encodesVersions1To4WithValidFindersAndDarkModule() {
        val samples = listOf(
            "WIFI:T:nopass;S:A;;" to 25, // 19 bytes -> v2 (25x25)
            "hello" to 21, // 5 bytes -> v1 (21x21)
            "WIFI:T:WPA;S:NothingPhone2;P:SuperSecret12345;;" to 29, // 47 bytes -> v3 (29x29)
            "WIFI:T:WPA;S:MonHotspotTresLong2026;P:MotDePasseSuperLongEtSecurise99;;" to 33, // 71 bytes -> v4 (33x33)
        )
        for ((text, expectedSize) in samples) {
            val m = QrEncoder.encode(text)
            assertNotNull("encode failed for $text", m)
            assertEquals(expectedSize, m!!.size)
            // Top-left 7x7 finder corners & center must be dark, inner ring light
            assertTrue(m[0, 0]); assertTrue(m[6, 0]); assertTrue(m[0, 6]); assertTrue(m[3, 3])
            assertFalse(m[1, 1]); assertFalse(m[5, 5])
            // Fixed dark module at (8, size - 8)
            assertTrue(m[8, m.size - 8])
            // Packed bit buffer fits in 2 BLE frames (<= 137 bytes)
            val packed = m.packBits()
            assertEquals((m.size * m.size + 7) / 8, packed.size)
            assertTrue(packed.size <= 137)
        }
    }
}
