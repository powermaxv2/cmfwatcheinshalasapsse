package tools.fmc.companion.hub

import kotlin.math.*

/**
 * Real-time port of the official CMF Watch Pro 2 speaker tuning (cmf-watch-sdk `wp2apps/tune.py`),
 * plus anti-aliasing low-pass before downsampling to 10 667 Hz.
 *
 * Key hardware limits measured on a real Watch Pro 2 speaker:
 * - Anything < 500 Hz collapses into distortion above -18 dBFS (0.125 FS -> soft-limited at 4096).
 * - Speaker resonance at 800-1200 Hz saturates first (-6 dB dip at 900 Hz + dynamic EQ 900-1800 Hz).
 * - Amplifier protection knee starts near -6 dBFS (0.5 FS -> soft ceiling at 0.42 FS = 13 760).
 */
class SpeakerDsp(private val rate: Double = 10667.0) {
    private class Biquad(b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double) {
        private val nb0 = b0 / a0
        private val nb1 = b1 / a0
        private val nb2 = b2 / a0
        private val na1 = a1 / a0
        private val na2 = a2 / a0
        private var x1 = 0.0
        private var x2 = 0.0
        private var y1 = 0.0
        private var y2 = 0.0

        fun run(v: Double): Double {
            val o = nb0 * v + nb1 * x1 + nb2 * x2 - na1 * y1 - na2 * y2
            x2 = x1; x1 = v; y2 = y1; y1 = o
            return o
        }

        companion object {
            fun highpass(rate: Double, hz: Double, q: Double = 0.7071): Biquad {
                val w = 2.0 * PI * hz / rate
                val c = cos(w); val a = sin(w) / (2.0 * q)
                return Biquad((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + a, -2 * c, 1 - a)
            }

            fun lowpass(rate: Double, hz: Double, q: Double = 0.7071): Biquad {
                val w = 2.0 * PI * hz / rate
                val c = cos(w); val a = sin(w) / (2.0 * q)
                return Biquad((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + a, -2 * c, 1 - a)
            }

            fun peak(rate: Double, hz: Double, db: Double, q: Double = 1.0): Biquad {
                val A = 10.0.pow(db / 40.0)
                val w = 2.0 * PI * hz / rate
                val c = cos(w); val a = sin(w) / (2.0 * q)
                return Biquad(1 + a * A, -2 * c, 1 - a * A, 1 + a / A, -2 * c, 1 - a / A)
            }

            fun highShelf(rate: Double, hz: Double, db: Double, s: Double = 0.9): Biquad {
                val A = 10.0.pow(db / 40.0)
                val w = 2.0 * PI * hz / rate
                val c = cos(w); val sn = sin(w)
                val al = sn / 2.0 * sqrt((A + 1.0 / A) * (1.0 / s - 1.0) + 2.0)
                val r = 2.0 * sqrt(A) * al
                return Biquad(
                    A * ((A + 1) + (A - 1) * c + r),
                    -2 * A * ((A - 1) + (A + 1) * c),
                    A * ((A + 1) + (A - 1) * c - r),
                    (A + 1) - (A - 1) * c + r,
                    2 * ((A - 1) - (A + 1) * c),
                    (A + 1) - (A - 1) * c - r,
                )
            }
        }
    }

    // Virtual bass: extract < 160 Hz, synthesize harmonics, bandpass to 380-900 Hz
    private val vbLp1 = Biquad.lowpass(rate, 160.0)
    private val vbLp2 = Biquad.lowpass(rate, 160.0)
    private val vbHp1 = Biquad.highpass(rate, 380.0)
    private val vbHp2 = Biquad.highpass(rate, 380.0)
    private val vbOutLp1 = Biquad.lowpass(rate, 900.0)
    private val vbOutLp2 = Biquad.lowpass(rate, 900.0)
    private var vbPeak = 4000.0

    // Main EQ chain (matches tune.py TUNING, slightly safer resonance dip for real hardware)
    private val mainHp1 = Biquad.highpass(rate, 175.0)
    private val mainHp2 = Biquad.highpass(rate, 175.0)
    private val bodyEq = Biquad.peak(rate, 420.0, 4.0, q = 0.9)
    private val resoEq = Biquad.peak(rate, 900.0, -6.5, q = 0.8)
    private val shelfEq = Biquad.highShelf(rate, 2800.0, -4.0)

    // Dynamic resonance tamer (900-1800 Hz)
    private val tameHp1 = Biquad.highpass(rate, 900.0)
    private val tameHp2 = Biquad.highpass(rate, 900.0)
    private val tameLp1 = Biquad.lowpass(rate, 1800.0)
    private val tameLp2 = Biquad.lowpass(rate, 1800.0)
    private val tameAt = exp(-1.0 / (rate * 0.005))
    private val tameRl = exp(-1.0 / (rate * 0.150))
    private val tameK = 10.0.pow(-18.0 / 20.0)
    private var tameEb = 1.0
    private var tameEa = 1.0

    // Feed-forward compressor (smooths quiet & loud songs cleanly without pumping)
    private val compAt = exp(-1.0 / (rate * 0.010))
    private val compRl = exp(-1.0 / (rate * 0.200))
    private val compThr = 10.0.pow(-20.0 / 20.0) * 32768.0
    private var compEnv = 0.0

    // Linkwitz-Riley 4th-order crossover at 500 Hz (phase-coherent LP4 + HP4 -> zero bass leakage!)
    private val splitLp1 = Biquad.lowpass(rate, 500.0)
    private val splitLp2 = Biquad.lowpass(rate, 500.0)
    private val splitHp1 = Biquad.highpass(rate, 500.0)
    private val splitHp2 = Biquad.highpass(rate, 500.0)

    // Anti-aliasing input filter (created lazily once MediaCodec reports source sample rate)
    private var aaRate = 0
    private var aa1: Biquad? = null
    private var aa2: Biquad? = null

    /** Anti-aliasing 4th-order low-pass at 4.7 kHz at the source sample rate before decimation to 10.67 kHz. */
    fun preFilter(sample: Double, srcRate: Int): Double {
        if (srcRate <= 11000) return sample
        if (srcRate != aaRate) {
            aaRate = srcRate
            val fc = min(4700.0, srcRate * 0.42)
            aa1 = Biquad.lowpass(srcRate.toDouble(), fc)
            aa2 = Biquad.lowpass(srcRate.toDouble(), fc)
        }
        return aa2!!.run(aa1!!.run(sample))
    }

    /** Shapes one 10.667 kHz sample for the Watch Pro 2 tiny speaker without clipping or buzzing. */
    fun process(sample: Double): Short {
        // 1. Virtual bass harmonics (audible bass without shaking the driver)
        val bass = vbLp2.run(vbLp1.run(sample))
        val ab = abs(bass)
        vbPeak = if (ab > vbPeak) ab else vbPeak * 0.9995 + 1.0
        val harm = (bass * ab / vbPeak) + 0.55 * ab
        val vb = 0.70 * vbOutLp2.run(vbOutLp1.run(vbHp2.run(vbHp1.run(harm))))

        // 2. High-pass + speaker EQ
        var x = mainHp2.run(mainHp1.run(sample)) + vb
        x = shelfEq.run(resoEq.run(bodyEq.run(x)))

        // 3. Dynamic EQ taming 900-1800 Hz resonance spikes
        val band = tameLp2.run(tameLp1.run(tameHp2.run(tameHp1.run(x))))
        val sb = abs(band); val sa = abs(x)
        tameEb = (if (sb > tameEb) tameAt else tameRl).let { c -> c * tameEb + (1 - c) * sb }
        tameEa = (if (sa > tameEa) tameAt else tameRl).let { c -> c * tameEa + (1 - c) * sa }
        val limBand = tameK * tameEa
        if (tameEb > limBand && limBand > 0.0) {
            val g = (limBand * (tameEb / limBand).pow(1.0 / 4.0)) / tameEb
            x -= (1.0 - g) * band
        }

        // 4. Gentle compressor (2.5:1 above -20 dBFS) + modest makeup
        val ax = abs(x)
        compEnv = (if (ax > compEnv) compAt else compRl).let { c -> c * compEnv + (1 - c) * ax }
        if (compEnv > compThr) {
            val g = (compThr * (compEnv / compThr).pow(1.0 / 2.5)) / compEnv
            x *= g
        }
        x *= 1.15

        // 5. Phase-coherent LR4 split-band soft limiter for < 500 Hz (driver travel limit = 0.125 FS = 4096)
        val lo = splitLp2.run(splitLp1.run(x))
        val hi = splitHp2.run(splitHp1.run(x))
        val loLim = 3800.0
        x = hi + loLim * tanh(lo / loLim)

        // 6. Smooth soft ceiling well below the watch amplifier's -6 dBFS protection knee
        val ceiling = 13500.0
        val out = ceiling * tanh(x / ceiling)
        return out.toInt().coerceIn(-13500, 13500).toShort()
    }
}
