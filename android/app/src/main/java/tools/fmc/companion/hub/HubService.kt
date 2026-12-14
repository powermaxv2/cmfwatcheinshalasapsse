package tools.fmc.companion.hub

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.*
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import tools.fmc.companion.kLock
import tools.fmc.companion.wire.KSession
import java.io.ByteArrayOutputStream

private const val TAG = "CmfHub"

/** Phone side of the CMF Hub watch app; fed by RpcService.listen with every `CH` message of the `cmf-hub` package. */
object HubService {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var player: Job? = null
    @Volatile private var activeSession: KSession? = null
    @Volatile private var liveSeq = 0
    @Volatile private var liveSent = 0
    @Volatile private var liveActive = false
    @Volatile private var consumed = 0
    @Volatile private var paused = false
    private var tracks = listOf<Track>()
    private var current = -1
    private class Rec(val buf: ByteArrayOutputStream = ByteArrayOutputStream(), var secs: Int = 0, var crc: Long = 0, var size: Long = 0, var chunks: Int = 0)
    private val recs = mutableMapOf<Int, Rec>()
    val lastSaved = androidx.compose.runtime.mutableStateOf<String?>(null)

    class Track(val id: Long, val title: String)

    fun attachSession(s: KSession) { activeSession = s }
    fun detachSession(s: KSession) { if (activeSession === s) activeSession = null }

    suspend fun pushPhoneState(ctx: Context, forceAlert: Boolean = false) {
        val s = activeSession ?: return
        runCatching { PhoneRemote.report(ctx, s, forceAlert) }
    }

    suspend fun openLiveCapture(title: String) {
        val s = activeSession ?: return
        player?.cancelAndJoin()
        player = null
        current = -1
        paused = false
        consumed = 0
        creditRoom = 48
        liveSeq = 0
        liveSent = 0
        liveActive = true
        runCatching {
            s.out(Hub.frame(Hub.OPEN, byteArrayOf(1), title.toByteArray()))
            s.out(Hub.frame(Hub.STATE, byteArrayOf(1), title.toByteArray()))
        }
    }

    suspend fun sendLiveAudioBlock(adpcmBlock: ByteArray): Boolean {
        val s = activeSession ?: return false
        if (!liveActive) return false
        var waited = 0
        while (liveActive && (paused || ((liveSent - consumed) and 0xFFFF) >= 40)) {
            delay(8)
            waited += 8
            if (waited > 4000) return false
        }
        if (!liveActive) return false
        return runCatching {
            s.out(Hub.frame(Hub.ADPCM, Hub.u16(liveSeq++), adpcmBlock))
            liveSent = liveSeq and 0xFFFF
            true
        }.getOrDefault(false)
    }

    suspend fun closeLiveCapture() {
        liveActive = false
        val s = activeSession ?: return
        runCatching {
            s.out(Hub.frame(Hub.CLOSE))
            s.out(Hub.frame(Hub.STATE, byteArrayOf(0)))
        }
    }

    private suspend fun KSession.out(m: ByteArray) = kLock.withLock { send(m) }

    suspend fun handle(ctx: Context, s: KSession, m: ByteArray) {
        val b = m.copyOfRange(3, m.size)
        when (m[2].toInt() and 255) {
            Hub.HELLO -> { activeSession = s; Hotspot.report(ctx, s); PhoneRemote.report(ctx, s) }
            Hub.LIST_REQ -> { val off = if (b.size >= 2) Hub.rd16(b, 0) else 0; if (off == 0 || tracks.isEmpty()) tracks = withContext(Dispatchers.IO) { scan(ctx) }; list(s, off) }
            Hub.PLAY -> play(ctx, s, Hub.rd16(b, 0))
            Hub.CTRL -> when (b.firstOrNull()?.toInt()) {
                0 -> { paused = !paused; s.out(Hub.frame(Hub.STATE, byteArrayOf(if (paused) 2 else 1), title().toByteArray())) }
                1 -> play(ctx, s, (current + 1).mod(tracks.size.coerceAtLeast(1)))
                2 -> play(ctx, s, (current - 1).mod(tracks.size.coerceAtLeast(1)))
                3 -> { HubCaptureService.stop(ctx); liveActive = false; stop(s) }
                4 -> if (!HubCaptureService.active.value) HubCaptureService.notifyConsentNeeded(ctx)
                else -> Unit
            }
            Hub.CREDIT -> consumed = Hub.rd16(b, 0).let { c -> c } .also { creditRoom = b.getOrNull(2)?.toInt()?.and(255) ?: 0 }
            Hub.REC_META, Hub.REC_CHUNK, Hub.REC_END -> record(ctx, s, m[2].toInt() and 255, b)
            Hub.HS_REQ -> Hotspot.report(ctx, s)
            Hub.HS_TOGGLE -> scope.launch { Hotspot.toggle(ctx, b.firstOrNull()?.toInt() ?: 2); runCatching { Hotspot.report(ctx, s) }; delay(1200); runCatching { Hotspot.report(ctx, s) } }
            Hub.HS_QR_REQ -> scope.launch { runCatching { Hotspot.sendQr(ctx, s) } }
            Hub.PHONE_REQ -> PhoneRemote.report(ctx, s)
            Hub.PHONE_ACT -> scope.launch {
                PhoneRemote.perform(ctx, b.firstOrNull()?.toInt()?.and(255) ?: return@launch)
                runCatching { PhoneRemote.report(ctx, s) }
            }
        }
    }

    @Volatile private var creditRoom = 24

    // ---------------- music ----------------
    private fun title() = tracks.getOrNull(current)?.title ?: ""

    private fun scan(ctx: Context): List<Track> = runCatching {
        val out = mutableListOf<Track>()
        ctx.contentResolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE),
            "${MediaStore.Audio.Media.IS_MUSIC}!=0", null, "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE")?.use {
            while (it.moveToNext() && out.size < 500) out += Track(it.getLong(0), asciiTitle(it.getString(1) ?: "?"))
        }
        out
    }.getOrDefault(emptyList())

    /** The watch font has no accents. */
    private fun asciiTitle(t: String) = java.text.Normalizer.normalize(t, java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "").map { if (it.code in 32..126) it else '?' }.joinToString("").take(40)

    private suspend fun list(s: KSession, off: Int) {
        if (tracks.isEmpty()) {
            s.out(Hub.frame(Hub.ITEM, Hub.u16(0), Hub.u16(0)))
            return
        }
        for (i in off until minOf(off + 8, tracks.size))
            s.out(Hub.frame(Hub.ITEM, Hub.u16(i), Hub.u16(tracks.size), tracks[i].title.toByteArray()))
    }

    private suspend fun stop(s: KSession) {
        player?.cancel(); player = null; current = -1
        runCatching { s.out(Hub.frame(Hub.CLOSE)); s.out(Hub.frame(Hub.STATE, byteArrayOf(0))) }
    }

    private suspend fun play(ctx: Context, s: KSession, idx: Int) {
        if (idx !in tracks.indices) return
        player?.cancelAndJoin()
        current = idx; paused = false; consumed = 0; creditRoom = 24
        val t = tracks[idx]
        s.out(Hub.frame(Hub.OPEN, byteArrayOf(0), t.title.toByteArray()))
        s.out(Hub.frame(Hub.STATE, byteArrayOf(1), t.title.toByteArray()))
        player = scope.launch {
            try { stream(ctx, s, t) } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w(TAG, "stream: $e") }
        }
    }

    /** MediaCodec → mono → 10 667 Hz (what the watch upsamples to 16 kHz) → ADPCM blocks of 240 samples, paced by the watch's credits. */
    private suspend fun stream(ctx: Context, s: KSession, t: Track) {
        val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, t.id)
        val ex = MediaExtractor().also { it.setDataSource(ctx, uri, null) }
        val ti = (0 until ex.trackCount).first { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") }
        ex.selectTrack(ti)
        var fmt = ex.getTrackFormat(ti)
        val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(fmt, null, null, 0); codec.start()
        val enc = Adpcm(); val dsp = SpeakerDsp(10667.0); val pcm = ShortArray(240); var np = 0
        var seq = 0; var sent = 0
        var rate = runCatching { fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) }.getOrDefault(44100)
        var ch = runCatching { fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) }.getOrDefault(2).coerceAtLeast(1)
        var phase = 0.0; var last = 0.0
        val info = MediaCodec.BufferInfo(); var eos = false; var done = false
        suspend fun emit(v: Double) {
            pcm[np++] = dsp.process(v)
            if (np == 240) {
                np = 0
                while (currentCoroutineContext().isActive && (paused || ((sent - consumed) and 0xFFFF) >= 40)) delay(8)
                s.out(Hub.frame(Hub.ADPCM, Hub.u16(seq++), enc.encode(pcm, 0, 240)))
                sent = seq and 0xFFFF
            }
        }
        val step = 10667.0
        try {
            while (!done && currentCoroutineContext().isActive) {
                if (!eos) {
                    val i = codec.dequeueInputBuffer(5000)
                    if (i >= 0) {
                        val n = ex.readSampleData(codec.getInputBuffer(i)!!, 0)
                        if (n < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); eos = true }
                        else { codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 5000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    fmt = codec.outputFormat
                    rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                } else if (o >= 0) {
                    if (info.size > 0) {
                        val rawBuf = codec.getOutputBuffer(o)!!.duplicate()
                        rawBuf.position(info.offset)
                        rawBuf.limit(info.offset + info.size)
                        val sb = rawBuf.order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        val frames = sb.remaining() / ch
                        val ratio = rate / step
                        for (f in 0 until frames) {
                            var sum = 0.0
                            for (c in 0 until ch) sum += sb.get(f * ch + c).toDouble()
                            val v = dsp.preFilter(sum / ch, rate)
                            while (phase < 1.0) { emit(last + (v - last) * phase); phase += ratio }
                            phase -= 1.0; last = v
                        }
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) done = true
                }
            }
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { ex.release() }
        }
        while (currentCoroutineContext().isActive && ((sent - consumed) and 0xFFFF) > 0) delay(100) // let the watch play the tail
        s.out(Hub.frame(Hub.CLOSE)); s.out(Hub.frame(Hub.STATE, byteArrayOf(0)))
        current = -1
    }

    // ---------------- voice memos ----------------
    private suspend fun ack(s: KSession, id: Int, next: Long, status: Int) =
        s.out(Hub.frame(Hub.REC_ACK, Hub.u16(id), Hub.u32(next), byteArrayOf(status.toByte())))

    private suspend fun record(ctx: Context, s: KSession, cmd: Int, b: ByteArray) {
        val id = Hub.rd16(b, 0)
        when (cmd) {
            Hub.REC_META -> {
                val r = recs[id]
                val secs = Hub.rd16(b, 2); val size = Hub.rd32(b, 4); val crc = Hub.rd32(b, 8)
                if (r != null && r.size == size && r.crc == crc) ack(s, id, r.buf.size().toLong(), 2)
                else { recs[id] = Rec(secs = secs, crc = crc, size = size); ack(s, id, 0, 2) }
            }
            Hub.REC_CHUNK -> {
                val r = recs[id] ?: return ack(s, id, 0, 2)
                val off = Hub.rd32(b, 2)
                if (off != r.buf.size().toLong()) return ack(s, id, r.buf.size().toLong(), 2)
                r.buf.write(b, 6, b.size - 6)
                if (++r.chunks % 8 == 0) ack(s, id, r.buf.size().toLong(), 0)
            }
            Hub.REC_END -> {
                val r = recs[id] ?: return ack(s, id, 0, 3)
                val data = r.buf.toByteArray()
                if (data.size.toLong() != Hub.rd32(b, 2) || Hub.crc32(data) != Hub.rd32(b, 6)) {
                    recs.remove(id); return ack(s, id, 0, 3)
                }
                val ok = withContext(Dispatchers.IO) { runCatching { save(ctx, id, data) }.onFailure { Log.w(TAG, "save: $it") }.isSuccess }
                if (ok) recs.remove(id)
                ack(s, id, data.size.toLong(), if (ok) 1 else 3)
            }
        }
    }

    /** 8 kHz IMA ADPCM (123-byte blocks) → AAC in `Recordings/CMFWatch/` as .m4a (WAV if chosen in the app). */
    private fun save(ctx: Context, id: Int, adpcm: ByteArray) {
        val pcm = ByteArrayOutputStream()
        var o = 0
        while (o + 3 < adpcm.size) {
            val n = minOf(123, adpcm.size - o)
            for (v in Adpcm.decode(adpcm, o, n)) { pcm.write(v.toInt() and 255); pcm.write((v.toInt() shr 8) and 255) }
            o += n
        }
        val raw = pcm.toByteArray()
        val wav = ctx.getSharedPreferences("hub", 0).getBoolean("wav", false)
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
        val name = "memo-$stamp-$id." + if (wav) "wav" else "m4a"
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, name)
            put(MediaStore.Audio.Media.MIME_TYPE, if (wav) "audio/x-wav" else "audio/mp4")
            put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_RECORDINGS + "/CMFWatch")
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = ctx.contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) ?: error("insert failed")
        try {
            ctx.contentResolver.openFileDescriptor(uri, "rw")!!.use { fd ->
                if (wav) java.io.FileOutputStream(fd.fileDescriptor).use { it.write(wavHeader(raw.size)); it.write(raw) }
                else aac(fd.fileDescriptor, raw)
            }
            ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
            lastSaved.value = name
        } catch (e: Exception) { ctx.contentResolver.delete(uri, null, null); throw e }
    }

    private fun wavHeader(n: Int): ByteArray = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()); putInt(36 + n); put("WAVEfmt ".toByteArray()); putInt(16); putShort(1); putShort(1)
        putInt(8000); putInt(16000); putShort(2); putShort(16); put("data".toByteArray()); putInt(n)
    }.array()

    private fun aac(fd: java.io.FileDescriptor, pcm: ByteArray) {
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 8000, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 24000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); c.start()
        val mux = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var track = -1; var inPos = 0; var inDone = false; var outDone = false
        val info = MediaCodec.BufferInfo()
        while (!outDone) {
            if (!inDone) {
                val i = c.dequeueInputBuffer(5000)
                if (i >= 0) {
                    val buf = c.getInputBuffer(i)!!; buf.clear()
                    val n = minOf(buf.remaining(), pcm.size - inPos)
                    if (n <= 0) { c.queueInputBuffer(i, 0, 0, inPos * 1_000_000L / 16000, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                    else { buf.put(pcm, inPos, n); c.queueInputBuffer(i, 0, n, inPos * 1_000_000L / 16000, 0); inPos += n }
                }
            }
            val o = c.dequeueOutputBuffer(info, 5000)
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { track = mux.addTrack(c.outputFormat); mux.start() }
            else if (o >= 0) {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && track >= 0) mux.writeSampleData(track, c.getOutputBuffer(o)!!, info)
                c.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
            }
        }
        c.stop(); c.release(); if (track >= 0) mux.stop(); mux.release()
    }
}
