package app.myspoti.host.android

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** The byte range the page asked for: [start]..[end] inclusive; [end] null means "to the end of the file". */
internal data class ByteRange(val start: Long, val end: Long?)

/** The "Content-Range" of a 206 answer: "bytes 0-1048575/3800000" ([total] null for "*"). */
internal data class ContentRange(val start: Long, val end: Long, val total: Long?)

/** A response ready to hand back to the WebView (see [AudioCache.get]). */
internal class CachedAudioResponse(
    val statusCode: Int,
    val reason: String,
    val mimeType: String,
    val headers: Map<String, String>,
    val body: InputStream,
)

/**
 * Keeps whole Spotify audio files for the Web Player page, so a song plays to its end when the
 * connection drops (and the next song, preloaded by the page 2 s into the current one, does too).
 *
 * The page buffers only a few seconds: it asks the CDN (audio-*.scdn.co/audio/{file}) for range
 * requests, two seektable segments at start (about 10 s each) and then one every 10 s, about 10 s
 * ahead of the play position. A lost connection then stops the song at the end of that segment.
 *
 * Here the first range request of a file starts reading the whole file ahead (1 MiB chunks into a
 * file in the app's cache, at full speed, no backpressure from the page). A range request is
 * answered from that copy as soon as the bytes are there; otherwise null (the WebView fetches it
 * as it always did). Offline, the page's further range requests are answered from the copy: the
 * player appends its next segment from disk and the song goes on. The bytes are the encrypted
 * segments Spotify's own Widevine CDM handles; the app never decrypts or changes them.
 *
 * Pure JVM (no Android classes), unit-tested on the JVM (see AudioCacheTest).
 */
internal class AudioCache(
    private val dir: File,
    private val client: OkHttpClient,
    private val identity: () -> Pair<String, String>?,
    private val online: () -> Boolean = { true },
    private val log: (String) -> Unit = {},
    private val keyOf: (String) -> String? = ::audioKeyOf,
    private val seektableKeyOf: (String) -> String? = ::seektableKeyOf,
) {
    private val entries = ConcurrentHashMap<String, Entry>()
    private val seektables = ConcurrentHashMap<String, SmallCached>()
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "audio-buffer").apply { isDaemon = true } }
    private val shortClient: OkHttpClient by lazy { client.newBuilder().callTimeout(3, TimeUnit.SECONDS).build() }

    init {
        // A copy from the last run is stale (its signed addresses died): start clean, off the caller.
        worker.execute { runCatching { dir.mkdirs(); dir.listFiles()?.forEach { it.delete() } } }
    }

    /** Whether [url] is an audio file or a seektable this cache may answer. */
    fun handles(url: String): Boolean = seektableKeyOf(url) != null || keyOf(url) != null

    /**
     * The response for [url] when it can be answered from the local copy (null: the WebView fetches
     * it itself, as without this cache). Waits at most [WAIT_MS] for a range being read ahead.
     */
    fun get(url: String, method: String, requestHeaders: Map<String, String>): CachedAudioResponse? {
        if (!method.equals("GET", true)) return null
        seektableKeyOf(url)?.let { key -> return seektable(url, key, requestHeaders) }
        val key = keyOf(url) ?: return null
        val range = parseRange(headerValue(requestHeaders, "range"))
        val entry = entries.computeIfAbsent(key) { Entry(it, fileFor(it)) }
        val canReadAhead = online()
        var startJob = false
        entry.lock.withLock {
            entry.lastUsed = System.currentTimeMillis()
            val retry = entry.state == State.FAILED && !entry.overCap && System.currentTimeMillis() >= entry.retryAt
            if (canReadAhead && (entry.state == State.NEW || retry)) {
                entry.state = State.RUNNING
                entry.url = url
                entry.pageHeaders = requestHeaders
                startJob = true
            }
        }
        if (startJob) worker.execute { download(entry) }
        evict(keep = key)
        val snapshot = await(entry, range, if (canReadAhead) WAIT_MS else 0L) ?: return null
        return build(snapshot, range)
    }

    // ── reading the whole file ahead ─────────────────────────────────────────

    private enum class State { NEW, RUNNING, COMPLETE, FAILED }

    private class Entry(val key: String, val file: File) {
        val lock = ReentrantLock()
        val changed: Condition = lock.newCondition()
        var state = State.NEW
        var downloaded = 0L
        var total = -1L
        var headers: Map<String, String> = emptyMap()
        var mime: String = "video/mp4"
        var lastUsed = 0L
        var retryAt = 0L
        var overCap = false
        var url: String? = null
        var pageHeaders: Map<String, String> = emptyMap()
    }

    private class OverCap : Exception()

    private fun download(entry: Entry) {
        val job = entry.lock.withLock { entry.url?.let { Triple(it, entry.pageHeaders, entry.downloaded) } }
        if (job == null) {
            entry.lock.withLock { entry.state = State.FAILED }
            return
        }
        val (url, page, from) = job
        try {
            var pos = from
            while (true) {
                val total = entry.lock.withLock { entry.total }
                if (total >= 0 && pos >= total) { complete(entry); return }
                val end = if (total >= 0) minOf(pos + CHUNK_BYTES - 1, total - 1) else pos + CHUNK_BYTES - 1
                val builder = Request.Builder().url(url).header("Range", "bytes=$pos-$end")
                for ((k, v) in upstreamHeaders(page)) builder.header(k, v)
                client.newCall(builder.build()).execute().use { response ->
                    val code = response.code
                    if (code == 416) {
                        // Asked past the end: a file without a length in its Content-Range is done.
                        val known = response.header("Content-Range")?.substringAfter('/', "")?.toLongOrNull()
                        if (known != null && pos >= known) { complete(entry, known); return }
                        throw IOException("HTTP 416")
                    }
                    if (code == 200) {
                        // The server ignored the Range and sent the whole file: restart from byte 0.
                        val length = response.body.contentLength().takeIf { it >= 0 }
                        if (length != null && length > MAX_FILE_BYTES) throw OverCap()
                        keepHeaders(entry, response)
                        entry.lock.withLock {
                            entry.downloaded = 0
                            entry.total = length ?: -1
                            entry.changed.signalAll()
                        }
                        write(entry, response.body.byteStream(), 0, length?.minus(1))
                        complete(entry, length ?: entry.lock.withLock { entry.downloaded })
                        return
                    }
                    if (code != 206) throw IOException("HTTP $code")
                    val cr = parseContentRange(response.header("Content-Range")) ?: throw IOException("no Content-Range")
                    if (cr.start != pos) throw IOException("Content-Range starts at ${cr.start}, asked $pos")
                    if (cr.total != null && cr.total > MAX_FILE_BYTES) throw OverCap()
                    keepHeaders(entry, response)
                    entry.lock.withLock {
                        if (cr.total != null && entry.total < 0) entry.total = cr.total
                        entry.changed.signalAll()
                    }
                    write(entry, response.body.byteStream(), pos, cr.end)
                    val have = entry.lock.withLock { entry.downloaded }
                    if (have <= pos) throw IOException("no bytes written")
                    pos = have
                    val nowTotal = entry.lock.withLock { entry.total }
                    if (nowTotal >= 0 && pos >= nowTotal) { complete(entry); return }
                }
            }
        } catch (e: OverCap) {
            entry.lock.withLock { entry.overCap = true; entry.state = State.FAILED; entry.changed.signalAll() }
            log("audio buffer: ${entry.key.takeLast(12)} is over ${MAX_FILE_BYTES / (1024 * 1024)} MB, left to the WebView")
        } catch (e: Exception) {
            val retry = System.currentTimeMillis() + RETRY_AFTER_MS
            entry.lock.withLock { entry.state = State.FAILED; entry.retryAt = retry; entry.changed.signalAll() }
            log("audio buffer: ${entry.key.takeLast(12)} not read ahead (${e.message ?: e.javaClass.simpleName}), the WebView fetches it")
        }
    }

    /** Copies the body into the cache file at [from]..[last] (inclusive; null: until the body ends). */
    private fun write(entry: Entry, input: InputStream, from: Long, last: Long?) {
        val buf = ByteArray(16 * 1024)
        RandomAccessFile(entry.file, "rw").use { raf ->
            raf.seek(from)
            var pos = from
            while (true) {
                val cap = if (last != null) minOf(buf.size.toLong(), last + 1 - pos) else buf.size.toLong()
                if (cap <= 0) break
                val n = input.read(buf, 0, cap.toInt())
                if (n < 0) break
                if (n == 0) continue
                if (pos + n > MAX_FILE_BYTES) throw OverCap()
                raf.write(buf, 0, n)
                pos += n
                entry.lock.withLock { entry.downloaded = pos; entry.changed.signalAll() }
            }
        }
    }

    private fun complete(entry: Entry, knownTotal: Long? = null) {
        val total = entry.lock.withLock {
            if (knownTotal != null && entry.total < 0) entry.total = knownTotal
            if (entry.total >= 0 && entry.downloaded > entry.total) entry.downloaded = entry.total
            entry.state = State.COMPLETE
            entry.url = null
            entry.changed.signalAll()
            entry.total
        }
        log("audio buffer: ${entry.key.takeLast(12)} ready ($total bytes)")
    }

    private fun keepHeaders(entry: Entry, response: Response) {
        entry.lock.withLock {
            if (entry.headers.isNotEmpty()) return@withLock
            val h = LinkedHashMap<String, String>()
            for ((k, values) in response.headers.toMultimap()) {
                val name = k.lowercase()
                if (name in STORED_DROP || name in REPLACED) continue
                h[httpName(k)] = values.joinToString(", ")
            }
            entry.headers = h
            entry.mime = response.header("Content-Type")?.substringBefore(';')?.trim()?.takeIf { it.isNotEmpty() } ?: "video/mp4"
        }
    }

    // ── answering the page from the copy ─────────────────────────────────────

    private class Snapshot(val file: File, val total: Long, val headers: Map<String, String>, val mime: String)

    private fun await(entry: Entry, range: ByteRange?, waitMs: Long): Snapshot? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs.coerceAtLeast(0))
        entry.lock.withLock {
            while (true) {
                val total = entry.total
                val have = entry.downloaded
                val state = entry.state
                val ready = if (range == null) {
                    total > 0 && have >= total && (state == State.COMPLETE || state == State.FAILED)
                } else {
                    val end = when {
                        total <= 0 -> null
                        range.end != null -> minOf(range.end, total - 1)
                        else -> total - 1
                    }
                    end != null && end >= range.start && range.start < total && have > end
                }
                if (ready && total > 0) return Snapshot(entry.file, total, entry.headers, entry.mime)
                if (state == State.FAILED || state == State.NEW || state == State.COMPLETE) return null
                val left = deadline - System.nanoTime()
                if (left <= 0) return null
                try {
                    entry.changed.awaitNanos(left)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
        }
        return null
    }

    private fun build(s: Snapshot, range: ByteRange?): CachedAudioResponse? {
        val total = s.total
        if (range == null) {
            val headers = responseHeaders(s)
            headers["Content-Length"] = total.toString()
            return CachedAudioResponse(200, "OK", s.mime, headers, openRange(s.file, 0, total))
        }
        val end = if (range.end != null) minOf(range.end, total - 1) else total - 1
        if (range.start < 0 || end < range.start || end >= total) return null
        val headers = responseHeaders(s)
        headers["Content-Length"] = (end - range.start + 1).toString()
        headers["Content-Range"] = "bytes ${range.start}-$end/$total"
        return CachedAudioResponse(206, "Partial Content", s.mime, headers, openRange(s.file, range.start, end + 1, skipPrefix = range.start))
    }

    private fun responseHeaders(s: Snapshot): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((k, v) in s.headers) {
            val name = k.lowercase()
            if (name in STORED_DROP || name in REPLACED) continue
            out[k] = v
        }
        out["Content-Type"] = s.mime
        out["Accept-Ranges"] = "bytes"
        if (out.keys.none { it.equals("Access-Control-Allow-Origin", true) }) out["Access-Control-Allow-Origin"] = PLAYER_ORIGIN
        return out
    }

    private fun openRange(file: File, start: Long, endExclusive: Long, skipPrefix: Long = 0L): InputStream {
        val input = FileInputStream(file)
        input.channel.position(start)
        val body = BoundedInputStream(input, endExclusive - start)
        return if (skipPrefix > 0) SkippedPrefixInputStream(skipPrefix, body) else body
    }

    private class BoundedInputStream(private val input: InputStream, private var left: Long) : InputStream() {
        override fun available(): Int = minOf(left, Int.MAX_VALUE.toLong()).toInt()

        override fun read(): Int {
            if (left <= 0) return -1
            val b = input.read()
            if (b >= 0) left--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (left <= 0) return -1
            val n = input.read(b, off, minOf(len.toLong(), left).toInt())
            if (n > 0) left -= n
            return n
        }

        override fun close() = input.close()
    }

    /**
     * Android WebView applies the request's Range a second time to the stream returned by
     * shouldInterceptRequest: it checks the range against available() and skips its first byte
     * (`InputStreamReader::Seek` -> `SkipToRequestedRange`), whatever the answer's status
     * (crbug.com/571186732, wry #1864). That is why the old audio proxy broke playback: a 206
     * body is already the requested slice, and the WebView skipped into it again.
     *
     * This stream carries [prefixLength] bytes (the slice's start) before [body]: skip() consumes
     * them without reading them, so the WebView's skip ends on the slice's first byte, while
     * read() returns only [body], so the bytes stay right if a newer WebView stops skipping. A
     * 200 answer is not wrapped (the WebView skipping is then right).
     */
    private class SkippedPrefixInputStream(prefixLength: Long, private val body: InputStream) : InputStream() {
        private var prefixRemaining = prefixLength

        override fun available(): Int {
            val total = prefixRemaining + body.available().toLong()
            return if (total > Int.MAX_VALUE) 0 else total.toInt()
        }

        override fun skip(n: Long): Long {
            if (n <= 0) return 0
            if (prefixRemaining > 0) {
                val skipped = minOf(n, prefixRemaining, Int.MAX_VALUE.toLong())
                prefixRemaining -= skipped
                return skipped
            }
            return body.skip(n)
        }

        override fun read(): Int = body.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int = body.read(b, off, len)
        override fun close() = body.close()
    }

    // ── seektables (small JSON, one per audio file) ──────────────────────────

    private class SmallCached(val bytes: ByteArray, val headers: Map<String, String>, val mime: String) {
        fun toResponse(): CachedAudioResponse {
            val h = LinkedHashMap(headers)
            h["Content-Type"] = mime
            h["Content-Length"] = bytes.size.toString()
            if (h.keys.none { it.equals("Access-Control-Allow-Origin", true) }) h["Access-Control-Allow-Origin"] = PLAYER_ORIGIN
            return CachedAudioResponse(200, "OK", mime, h, ByteArrayInputStream(bytes))
        }
    }

    /**
     * The seektable of a file never changes (its byte ranges and key id): kept and served from memory.
     * The page also asks for it when the next song starts; offline, a second ask is answered here.
     */
    private fun seektable(url: String, key: String, requestHeaders: Map<String, String>): CachedAudioResponse? {
        seektables[key]?.let { return it.toResponse() }
        if (!online()) return null
        return try {
            val builder = Request.Builder().url(url)
            for ((k, v) in upstreamHeaders(requestHeaders)) builder.header(k, v)
            shortClient.newCall(builder.build()).execute().use { response ->
                if (response.code != 200) return null
                val bytes = response.body.bytes()
                if (bytes.size > MAX_SEEKTABLE_BYTES) return null
                val headers = LinkedHashMap<String, String>()
                for ((k, values) in response.headers.toMultimap()) {
                    val name = k.lowercase()
                    if (name in STORED_DROP || name in REPLACED) continue
                    headers[httpName(k)] = values.joinToString(", ")
                }
                val mime = response.header("Content-Type")?.substringBefore(';')?.trim()?.takeIf { it.isNotEmpty() } ?: "application/json"
                val cached = SmallCached(bytes, headers, mime)
                if (seektables.size >= MAX_SEEKTABLES) seektables.clear()
                seektables[key] = cached
                cached.toResponse()
            }
        } catch (e: Exception) {
            null
        }
    }

    // ── bookkeeping ──────────────────────────────────────────────────────────

    /** At most [MAX_ENTRIES] files: the current song, the next one, and the last two played. */
    private fun evict(keep: String) {
        while (true) {
            val victim = synchronized(entries) {
                if (entries.size <= MAX_ENTRIES) return
                val old = entries.values
                    .filter { it.key != keep }
                    .mapNotNull { e -> e.lock.withLock { if (e.state == State.RUNNING || e.overCap) null else e to e.lastUsed } }
                    .minByOrNull { it.second }?.first
                if (old != null) entries.remove(old.key, old)
                old
            } ?: return
            victim.file.delete()
        }
    }

    private fun fileFor(key: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        val name = digest.take(16).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        return File(dir, "$name.bin")
    }

    private fun upstreamHeaders(page: Map<String, String>): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((k, v) in page) {
            if (k.lowercase() in REQUEST_SKIP) continue
            out[k] = v
        }
        identity()?.let { (userAgent, language) ->
            out["User-Agent"] = userAgent
            if (language.isNotEmpty()) out["Accept-Language"] = language
        }
        out["Accept-Encoding"] = "identity"
        return out
    }

    private fun headerValue(headers: Map<String, String>, name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, true) }?.value

    companion object {
        /** How many files the cache keeps (the current song, the next one, the two before). */
        const val MAX_ENTRIES = 4
        /** The largest file read ahead (a lossless long track is well under it). */
        const val MAX_FILE_BYTES = 64L * 1024 * 1024
        private const val CHUNK_BYTES = 1024L * 1024
        /** How long a page request waits for its range to be read ahead before the WebView fetches it. */
        const val WAIT_MS = 2_000L
        private const val RETRY_AFTER_MS = 4_000L
        private const val MAX_SEEKTABLE_BYTES = 512 * 1024
        private const val MAX_SEEKTABLES = 32
        private const val PLAYER_ORIGIN = "https://open.spotify.com"

        /** Spotify's audio CDNs: audio-fa.scdn.co, audio-ak.spotifycdn.com, audio-fa-quic0.spotifycdn.com… */
        private val AUDIO = Regex("^https://[a-z0-9-]+\\.(scdn\\.co|spotifycdn\\.com)/audio/")
        private val SEEKTABLE = Regex("^https://seektables\\.spotifycdn\\.com/v1/seektable/")

        /**
         * The cache key of an audio URL: host and path without the signed query (the same file keeps
         * one key whatever token its address holds, and across the CDN hosts that serve it).
         */
        internal fun audioKeyOf(url: String): String? =
            if (AUDIO.containsMatchIn(url)) url.substringBefore('?').substringAfter("://").substringAfter('/') else null

        internal fun seektableKeyOf(url: String): String? =
            if (SEEKTABLE.containsMatchIn(url)) url.substringBefore('?').substringAfter("://") else null

        /**
         * "bytes=1292-164684" -> ByteRange(1292, 164684); "bytes=1292-" -> ByteRange(1292, null).
         * Null for no header or a form the page has not used (suffix or multiple ranges).
         */
        internal fun parseRange(value: String?): ByteRange? {
            val v = value?.trim()?.lowercase().orEmpty()
            if (!v.startsWith("bytes=")) return null
            val spec = v.substringAfter("bytes=").substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash <= 0) return null
            val start = spec.substring(0, dash).toLongOrNull() ?: return null
            val end = spec.substring(dash + 1).toLongOrNull()
            if (start < 0 || (end != null && end < start)) return null
            return ByteRange(start, end)
        }

        /** "bytes 0-1048575/3800000" -> ContentRange(0, 1048575, 3800000). */
        internal fun parseContentRange(value: String?): ContentRange? {
            val m = Regex("^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$").find(value?.trim().orEmpty()) ?: return null
            return ContentRange(m.groupValues[1].toLong(), m.groupValues[2].toLong(), m.groupValues[3].toLongOrNull())
        }

        /** A canonical header name: OkHttp 5 lowercases header names in toMultimap(); WebView wants "Access-Control-Allow-Origin". */
        internal fun httpName(name: String): String =
            name.split('-').filter { it.isNotEmpty() }.joinToString("-") { it.lowercase().replaceFirstChar(Char::uppercaseChar) }

        /** Headers never copied to the app's own request: transport ones, the WebView's stamp, and conditions. */
        private val REQUEST_SKIP = setOf(
            "host", "connection", "accept-encoding", "content-length", "x-requested-with", "user-agent", "accept-language",
            "range", "if-none-match", "if-modified-since", "if-range", "cache-control", "pragma",
        )

        /** Response headers never kept: the hop's own, and the ones each answer sets again. */
        private val STORED_DROP = setOf("content-encoding", "transfer-encoding", "connection", "keep-alive", "set-cookie")
        private val REPLACED = setOf("content-length", "content-range", "content-type", "accept-ranges")
    }
}
