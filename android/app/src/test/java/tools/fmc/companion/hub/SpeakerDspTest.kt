package tools.fmc.companion.hub

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class SpeakerDspTest {
    @Test fun limitsLoudLowBassWithoutClipping() {
        val dsp = SpeakerDsp(10667.0)
        var maxPeak = 0
        // Full-scale 200 Hz sine (would horribly saturate an untuned watch speaker)
        for (i in 0 until 4000) {
            val s = 32000.0 * sin(2.0 * PI * 200.0 * i / 10667.0)
            val y = dsp.process(s).toInt()
            if (i > 1000) maxPeak = maxOf(maxPeak, abs(y))
        }
        assertTrue("200 Hz peak $maxPeak must stay well below 0.18 FS", maxPeak < 6000)
    }

    @Test fun limitsFullScaleMidBelowAmplifierKnee() {
        val dsp = SpeakerDsp(10667.0)
        var maxPeak = 0
        for (i in 0 until 4000) {
            val s = 32000.0 * sin(2.0 * PI * 1000.0 * i / 10667.0)
            val y = dsp.process(s).toInt()
            if (i > 1000) maxPeak = maxOf(maxPeak, abs(y))
        }
        assertTrue("1 kHz peak $maxPeak must stay below ceiling", maxPeak in 1000..13500)
    }
}
