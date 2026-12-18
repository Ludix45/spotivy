package app.myspoti.host.android

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Gives the Web Player's audio requests a local answer when the app has the bytes ([AudioCache]).
 *
 * The page buffers only a few seconds ahead (two range segments at start, about 10 s each, then
 * one every 10 s): a lost connection stopped the song before its end. Now the first request of a
 * file starts reading the whole file ahead into the app's cache, and the page's range requests
 * are answered from it — online or offline. Anything the cache cannot answer is left to the
 * WebView as it always was (null): the player's normal requests are never changed.
 */
internal class MediaProxy(
    client: OkHttpClient,
    cacheDir: File?,
    identity: () -> Pair<String, String>?,
    online: () -> Boolean = { true },
) {
    private val cache: AudioCache? = cacheDir?.let { dir ->
        AudioCache(File(dir, "spotify-audio"), client, identity, online, log = { Logbook.log(it) })
    }

    /** Whether [url] is an audio file (or its seektable) the cache handles. */
    fun handles(url: String): Boolean = cache?.handles(url) ?: false

    /** A response from the local copy; null: the WebView fetches the request itself, as before. */
    fun fetch(request: WebResourceRequest): WebResourceResponse? {
        val cache = cache ?: return null
        val method = request.method?.uppercase() ?: "GET"
        val answer = runCatching { cache.get(request.url.toString(), method, request.requestHeaders.orEmpty()) }.getOrNull() ?: return null
        return WebResourceResponse(answer.mimeType, null, answer.statusCode, answer.reason, answer.headers, answer.body)
    }

    companion object {
        /** A connection of its own: audio streams are long, and one kept alive per track is enough. */
        fun client(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
