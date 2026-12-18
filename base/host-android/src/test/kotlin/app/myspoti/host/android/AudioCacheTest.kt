package app.myspoti.host.android

import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

class AudioCacheTest {

    @Test fun `range headers are read as the page sends them`() {
        assertEquals(ByteRange(1292, 164684), AudioCache.parseRange("bytes=1292-164684"))
        assertEquals(ByteRange(1292, null), AudioCache.parseRange("bytes=1292-"))
        assertNull(AudioCache.parseRange(null))
        assertNull(AudioCache.parseRange("bytes=-500"))
        assertNull(AudioCache.parseRange("bytes=10-5"))
        assertEquals(ContentRange(0, 1048575, 3800000), AudioCache.parseContentRange("bytes 0-1048575/3800000"))
        assertEquals(ContentRange(0, 10, null), AudioCache.parseContentRange("bytes 0-10/*"))
        assertNull(AudioCache.parseContentRange("bytes 0-10"))
    }

    @Test fun `audio and seektable urls are recognized`() {
        val a = AudioCache.audioKeyOf("https://audio-fa.scdn.co/audio/abc?1794_sig")
        val b = AudioCache.audioKeyOf("https://audio-ak.spotifycdn.com/audio/abc?__token__=exp")
        assertEquals("audio/abc", a)
        assertEquals("one key for the same file across CDN hosts", a, b)
        assertNull(AudioCache.audioKeyOf("https://open.spotify.com/audio/abc"))
        assertNull(AudioCache.audioKeyOf("https://audio-fa.scdn.co/notaudio/abc"))
        assertEquals("seektables.spotifycdn.com/v1/seektable/abc", AudioCache.seektableKeyOf("https://seektables.spotifycdn.com/v1/seektable/abc"))
        assertNull(AudioCache.seektableKeyOf("https://seektables.spotifycdn.com/v1/other/abc"))
    }

    @Test fun `the whole song is read ahead and served after the network drops`() {
        val data = ByteArray(400_000) { ((it * 31 + 7) and 0xff).toByte() }
        val cdn = FakeCdn(mapOf("/audio/song1" to data))
        var online = true
        val dir = tmp()
        val cache = cache(dir) { online }
        try {
            val base = "http://127.0.0.1:${cdn.port}/audio/song1?1794_abc"
            val page = mapOf(
                "Range" to "bytes=1292-164684",
                "Origin" to "https://open.spotify.com",
                "Accept" to "*/*",
                "User-Agent" to "WebView UA",
                "X-Requested-With" to "app.myspoti",
            )
            val first = cache.get(base, "GET", page)
            assertNotNull("the page's first range must come from the read-ahead", first)
            val r1 = first!!
            assertEquals(206, r1.statusCode)
            assertEquals("video/mp4", r1.headers["Content-Type"])
            assertEquals("bytes 1292-164684/400000", r1.headers["Content-Range"])
            assertEquals("165393", r1.headers["Content-Length"])
            assertEquals("https://open.spotify.com", r1.headers["Access-Control-Allow-Origin"])
            // Android WebView checks the range against available() and skips its first byte again
            // on an intercepted stream (crbug.com/571186732): the wrapper makes that skip land on
            // the slice's first byte, and a WebView that stops skipping still gets the right bytes.
            assertTrue("available() must cover the requested range", r1.body.available() >= 164685)
            assertEquals(1292L, r1.body.skip(1292L))
            assertArrayEquals(data.copyOfRange(1292, 164685), r1.body.readBytes())
            val plain = cache.get(base, "GET", mapOf("Range" to "bytes=1292-164684"))
            assertNotNull(plain)
            assertArrayEquals(data.copyOfRange(1292, 164685), plain!!.body.readBytes())

            // The app's own request: the page's identity headers, never the WebView's package stamp.
            assertEquals("Mozilla/5.0 Test", cdn.lastHeaders["user-agent"])
            assertFalse(cdn.lastHeaders.containsKey("x-requested-with"))
            assertEquals("https://open.spotify.com", cdn.lastHeaders["origin"])

            // The read-ahead finishes the whole file quickly (one 1 MiB chunk holds the 400 kB file).
            val last = cache.get(base, "GET", mapOf("Range" to "bytes=399000-399999"))
            assertNotNull(last)
            val r2 = last!!
            assertEquals(206, r2.statusCode)
            assertEquals("bytes 399000-399999/400000", r2.headers["Content-Range"])
            assertEquals(399000L, r2.body.skip(399000L))
            assertArrayEquals(data.copyOfRange(399000, 400000), r2.body.readBytes())

            // Offline: the page's further ranges are answered from the copy.
            online = false
            cdn.close()
            val next = cache.get(base, "GET", mapOf("Range" to "bytes=200000-299999"))
            assertNotNull("a range must be served with no network", next)
            val r3 = next!!
            assertEquals("bytes 200000-299999/400000", r3.headers["Content-Range"])
            assertArrayEquals(data.copyOfRange(200000, 300000), r3.body.readBytes())
            // The whole file, for a request without a Range header.
            val whole = cache.get(base, "GET", emptyMap())
            assertNotNull(whole)
            val r4 = whole!!
            assertEquals(200, r4.statusCode)
            assertArrayEquals(data, r4.body.readBytes())

            // A file never read ahead is left to the WebView while offline: no network attempt, no wait.
            val t0 = System.nanoTime()
            assertNull(cache.get("http://127.0.0.1:${cdn.port}/audio/other?sig", "GET", mapOf("Range" to "bytes=0-100")))
            val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            assertTrue("an offline miss must not wait ($ms ms)", ms < 500)
        } finally {
            cdn.close()
            dir.deleteRecursively()
        }
    }

    @Test fun `a file the server refuses is left to the WebView without waiting`() {
        val cdn = FakeCdn(emptyMap(), status = 503)
        val dir = tmp()
        val cache = cache(dir) { true }
        try {
            val t0 = System.nanoTime()
            val answer = cache.get("http://127.0.0.1:${cdn.port}/audio/bad", "GET", mapOf("Range" to "bytes=0-100"))
            val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            assertNull(answer)
            assertTrue("a refused file must fail at once ($ms ms)", ms < 1_500)
        } finally {
            cdn.close()
            dir.deleteRecursively()
        }
    }

    @Test fun `the seektable is kept for when the network is gone`() {
        val table = """{"seektableVersion":2,"offset":1292,"timescale":44100,"segments":[]}""".toByteArray()
        val cdn = FakeCdn(mapOf("/v1/seektable/abc" to table))
        var online = true
        val dir = tmp()
        val cache = cache(dir) { online }
        try {
            val url = "http://127.0.0.1:${cdn.port}/v1/seektable/abc"
            val first = cache.get(url, "GET", mapOf("Origin" to "https://open.spotify.com"))
            assertNotNull(first)
            val t1 = first!!
            assertEquals(200, t1.statusCode)
            assertArrayEquals(table, t1.body.readBytes())
            online = false
            cdn.close()
            val again = cache.get(url, "GET", emptyMap())
            assertNotNull("the seektable must be served offline", again)
            val t2 = again!!
            assertEquals(200, t2.statusCode)
            assertArrayEquals(table, t2.body.readBytes())
        } finally {
            cdn.close()
            dir.deleteRecursively()
        }
    }

    private fun tmp(): File = File(System.getProperty("java.io.tmpdir"), "audio-cache-test-${System.nanoTime()}").also { it.mkdirs() }

    private fun cache(dir: File, online: () -> Boolean): AudioCache {
        val client = OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS).readTimeout(2, TimeUnit.SECONDS).build()
        return AudioCache(
            dir, client, identity = { "Mozilla/5.0 Test" to "en-US" }, online = online,
            keyOf = { url -> if (url.contains("/audio/")) url.substringBefore('?').substringAfter("://").substringAfter('/') else null },
            seektableKeyOf = { url -> if (url.contains("/v1/seektable/")) url.substringBefore('?').substringAfter("://") else null },
        )
    }

    /** A tiny CDN on localhost: range requests on /audio/, plain answers elsewhere. */
    private class FakeCdn(private val files: Map<String, ByteArray>, private val status: Int = 0) : Closeable {
        private val socket = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val port: Int get() = socket.localPort
        @Volatile var lastHeaders: Map<String, String> = emptyMap()

        private val thread = Thread {
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (e: Exception) { break }
                client.use { c ->
                    try {
                        val reader = c.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val requestLine = reader.readLine() ?: return@use
                        val headers = HashMap<String, String>()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            val i = line.indexOf(':')
                            if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
                        }
                        val path = requestLine.split(' ').getOrNull(1).orEmpty().substringBefore('?')
                        val out = c.getOutputStream()
                        if (status != 0) {
                            out.write("HTTP/1.1 $status Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            out.flush()
                            return@use
                        }
                        val data = files[path]
                        if (data == null) {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            out.flush()
                            return@use
                        }
                        lastHeaders = headers
                        val range = headers["range"]
                        val partial = range != null && path.startsWith("/audio/")
                        var start = 0L
                        var end = data.size - 1L
                        if (partial) {
                            val spec = range!!.substringAfter("bytes=").substringBefore(',')
                            start = spec.substringBefore('-').toLong()
                            end = (spec.substringAfter('-').toLongOrNull() ?: end).coerceAtMost(data.size - 1L)
                        }
                        val body = data.copyOfRange(start.toInt(), (end + 1).toInt())
                        val head = buildString {
                            append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                            append("Content-Type: ").append(if (path.contains("seektable")) "application/json" else "video/mp4").append("\r\n")
                            append("Content-Length: ").append(body.size).append("\r\n")
                            if (partial) append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(data.size).append("\r\n")
                            append("Accept-Ranges: bytes\r\n")
                            append("Access-Control-Allow-Origin: https://open.spotify.com\r\n")
                            append("Connection: close\r\n\r\n")
                        }
                        out.write(head.toByteArray())
                        out.write(body)
                        out.flush()
                    } catch (e: Exception) {
                        // The client went away: the next accept() takes the next request.
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        override fun close() {
            runCatching { socket.close() }
        }
    }
}
