package tools.fmc.companion.hub

/**
 * Zero-dependency ISO/IEC 18004 QR Code encoder (Versions 1..4, ECC Level L, Byte mode, all 8 masks with penalty
 * scoring). Designed specifically for sending compact Wi-Fi QR matrices over BLE to the CMF Watch Pro 2.
 */
object QrEncoder {
    class Matrix(val size: Int, val modules: BooleanArray) {
        operator fun get(x: Int, y: Int): Boolean = modules[y * size + x]

        /** Packs the matrix row-major, MSB-first per byte (matches watch `logic::render_qr_rgb565`). */
        fun packBits(): ByteArray {
            val out = ByteArray((size * size + 7) / 8)
            for (i in modules.indices) {
                if (modules[i]) {
                    out[i shr 3] = (out[i shr 3].toInt() or (0x80 ushr (i and 7))).toByte()
                }
            }
            return out
        }
    }

    private data class Spec(val ver: Int, val size: Int, val dataBytes: Int, val ecBytes: Int, val align: Int)

    // Versions 1..4, ECC Level L (single Reed-Solomon block each, up to 78 UTF-8 bytes)
    private val SPECS = listOf(
        Spec(1, 21, 19, 7, 0),
        Spec(2, 25, 34, 10, 18),
        Spec(3, 29, 55, 15, 22),
        Spec(4, 33, 80, 20, 26),
    )

    /** Standard Wi-Fi QR URI (`WIFI:T:WPA;S:...;P:...;;`) with proper escaping. */
    fun wifiPayload(ssid: String, password: String, security: String = "WPA"): String {
        fun esc(s: String) = buildString(s.length) {
            for (c in s) {
                if (c in "\\;,:\"") append('\\')
                append(c)
            }
        }
        val t = if (password.isEmpty() || security.equals("nopass", ignoreCase = true)) "nopass" else "WPA"
        return if (t == "nopass") "WIFI:T:nopass;S:${esc(ssid)};;"
        else "WIFI:T:$t;S:${esc(ssid)};P:${esc(password)};;"
    }

    /** Encodes `text` as a QR matrix (versions 1..4, ECC L), or returns null if longer than 78 UTF-8 bytes. */
    fun encode(text: String): Matrix? {
        val raw = text.toByteArray(Charsets.UTF_8)
        val spec = SPECS.firstOrNull { raw.size <= it.dataBytes - 2 } ?: return null

        // 1. Build data codewords (Byte mode 0100 + 8-bit count + payload + terminator + pad bytes 0xEC/0x11)
        val bits = ArrayList<Int>(spec.dataBytes * 8)
        fun push(v: Int, n: Int) { for (i in n - 1 downTo 0) bits += (v ushr i) and 1 }
        push(0b0100, 4) // Byte mode
        push(raw.size, 8)
        for (b in raw) push(b.toInt() and 0xFF, 8)
        val capBits = spec.dataBytes * 8
        push(0, minOf(4, capBits - bits.size))
        while (bits.size % 8 != 0) bits += 0
        val data = ByteArray(spec.dataBytes)
        val usedBytes = bits.size / 8
        for (i in 0 until usedBytes) {
            var v = 0
            for (k in 0 until 8) v = (v shl 1) or bits[i * 8 + k]
            data[i] = v.toByte()
        }
        var padToggle = true
        for (i in usedBytes until spec.dataBytes) {
            data[i] = (if (padToggle) 0xEC else 0x11).toByte()
            padToggle = !padToggle
        }

        // 2. Append Reed-Solomon error-correction codewords
        val ec = rsCompute(data, spec.ecBytes)
        val all = ByteArray(data.size + ec.size)
        data.copyInto(all, 0)
        ec.copyInto(all, data.size)

        // 3. Place function patterns (finders, timing, dark module, optional alignment pattern)
        val n = spec.size
        val fnMask = BooleanArray(n * n)
        val base = BooleanArray(n * n)
        fun setFn(x: Int, y: Int, dark: Boolean) {
            if (x in 0 until n && y in 0 until n) {
                fnMask[y * n + x] = true
                base[y * n + x] = dark
            }
        }
        fun placeFinder(cx: Int, cy: Int) {
            for (dy in -4..4) for (dx in -4..4) {
                val x = cx + dx; val y = cy + dy
                if (x !in 0 until n || y !in 0 until n) continue
                val d = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                setFn(x, y, d != 2 && d != 4)
            }
        }
        placeFinder(3, 3)
        placeFinder(n - 4, 3)
        placeFinder(3, n - 4)

        // Timing patterns
        for (i in 8 until n - 8) {
            setFn(i, 6, i % 2 == 0)
            setFn(6, i, i % 2 == 0)
        }
        // Alignment pattern (versions 2..4 have one at (align, align))
        if (spec.align > 0) {
            val a = spec.align
            for (dy in -2..2) for (dx in -2..2) {
                val d = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                setFn(a + dx, a + dy, d != 1)
            }
        }
        // Reserve format info cells (written per mask below) + fixed dark module
        for (i in 0..8) {
            if (i != 6) {
                setFn(8, i, false)
                setFn(i, 8, false)
            }
        }
        for (i in n - 8 until n) {
            setFn(8, i, false)
            setFn(i, 8, false)
        }
        setFn(8, n - 8, true)

        // 4. Zig-zag data bit placement
        var bitIdx = 0
        val totalBits = all.size * 8
        var col = n - 1
        var upward = true
        while (col > 0) {
            if (col == 6) col-- // skip vertical timing column
            for (step in 0 until n) {
                val y = if (upward) n - 1 - step else step
                for (dx in 0..1) {
                    val x = col - dx
                    val idx = y * n + x
                    if (!fnMask[idx]) {
                        val dark = if (bitIdx < totalBits) {
                            ((all[bitIdx shr 3].toInt() ushr (7 - (bitIdx and 7))) and 1) != 0
                        } else false
                        base[idx] = dark
                        bitIdx++
                    }
                }
            }
            col -= 2
            upward = !upward
        }

        // 5. Evaluate all 8 masks and keep lowest penalty
        var bestGrid = base
        var bestPenalty = Int.MAX_VALUE
        for (mask in 0..7) {
            val cand = base.copyOf()
            for (y in 0 until n) {
                for (x in 0 until n) {
                    val idx = y * n + x
                    if (!fnMask[idx] && maskInvert(mask, x, y)) {
                        cand[idx] = !cand[idx]
                    }
                }
            }
            writeFormat(cand, n, formatBitsL(mask))
            val pen = penalty(cand, n)
            if (pen < bestPenalty) {
                bestPenalty = pen
                bestGrid = cand
            }
        }
        return Matrix(n, bestGrid)
    }

    /** 15-bit format string for ECC Level L (`01`) and `mask` (0..7). */
    internal fun formatBitsL(mask: Int): Int {
        val data = (0b01 shl 3) or (mask and 7)
        var rem = data shl 10
        for (i in 14 downTo 10) {
            if (((rem ushr i) and 1) != 0) rem = rem xor (0x537 shl (i - 10))
        }
        return ((data shl 10) or rem) xor 0x5412
    }

    private fun writeFormat(grid: BooleanArray, n: Int, fmt: Int) {
        fun bit(k: Int) = ((fmt ushr k) and 1) != 0
        // Copy 1 around top-left finder
        val tl = arrayOf(
            8 to 0, 8 to 1, 8 to 2, 8 to 3, 8 to 4, 8 to 5, 8 to 7, 8 to 8,
            7 to 8, 5 to 8, 4 to 8, 3 to 8, 2 to 8, 1 to 8, 0 to 8,
        )
        for (i in 0..14) {
            val (y, x) = tl[i]
            grid[y * n + x] = bit(14 - i)
        }
        // Copy 2 split along bottom-left (col 8) and top-right (row 8)
        for (i in 0..6) grid[(n - 1 - i) * n + 8] = bit(14 - i)
        for (i in 0..7) grid[8 * n + (n - 8 + i)] = bit(7 - i)
        grid[(n - 8) * n + 8] = true // fixed dark module
    }

    private fun maskInvert(mask: Int, x: Int, y: Int): Boolean = when (mask) {
        0 -> (x + y) % 2 == 0
        1 -> y % 2 == 0
        2 -> x % 3 == 0
        3 -> (x + y) % 3 == 0
        4 -> ((y / 2) + (x / 3)) % 2 == 0
        5 -> ((x * y) % 2) + ((x * y) % 3) == 0
        6 -> (((x * y) % 2) + ((x * y) % 3)) % 2 == 0
        else -> (((x + y) % 2) + ((x * y) % 3)) % 2 == 0
    }

    private fun penalty(g: BooleanArray, n: Int): Int {
        var score = 0
        // Rule 1: adjacent modules in row/column of same color
        for (y in 0 until n) {
            var run = 1
            for (x in 1 until n) {
                if (g[y * n + x] == g[y * n + x - 1]) {
                    run++
                    if (run == 5) score += 3 else if (run > 5) score += 1
                } else run = 1
            }
        }
        for (x in 0 until n) {
            var run = 1
            for (y in 1 until n) {
                if (g[y * n + x] == g[(y - 1) * n + x]) {
                    run++
                    if (run == 5) score += 3 else if (run > 5) score += 1
                } else run = 1
            }
        }
        // Rule 2: 2x2 blocks of same color
        for (y in 0 until n - 1) {
            for (x in 0 until n - 1) {
                val c = g[y * n + x]
                if (c == g[y * n + x + 1] && c == g[(y + 1) * n + x] && c == g[(y + 1) * n + x + 1]) score += 3
            }
        }
        // Rule 4: dark/light balance
        val dark = g.count { it }
        val dev = kotlin.math.abs(dark * 100 / (n * n) - 50) / 5
        score += dev * 10
        return score
    }

    // GF(256) with primitive polynomial 0x11D
    private fun gfMul(a: Int, b: Int): Int {
        var x = a; var y = b; var r = 0
        while (y > 0) {
            if ((y and 1) != 0) r = r xor x
            x = x shl 1
            if ((x and 0x100) != 0) x = x xor 0x11D
            y = y ushr 1
        }
        return r
    }

    internal fun rsCompute(data: ByteArray, ecLen: Int): ByteArray {
        // Generator polynomial product_{i=0..ecLen-1} (x - alpha^i)
        var gen = IntArray(1) { 1 }
        var root = 1
        for (i in 0 until ecLen) {
            val next = IntArray(gen.size + 1)
            for (j in gen.indices) {
                next[j] = next[j] xor gen[j]
                next[j + 1] = next[j + 1] xor gfMul(gen[j], root)
            }
            gen = next
            root = gfMul(root, 2)
        }
        val rem = IntArray(ecLen)
        for (b in data) {
            val factor = (b.toInt() and 0xFF) xor rem[0]
            System.arraycopy(rem, 1, rem, 0, ecLen - 1)
            rem[ecLen - 1] = 0
            for (j in 0 until ecLen) {
                rem[j] = rem[j] xor gfMul(gen[j + 1], factor)
            }
        }
        return ByteArray(ecLen) { rem[it].toByte() }
    }
}
