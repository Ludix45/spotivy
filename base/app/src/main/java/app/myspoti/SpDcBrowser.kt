// Myspoti (https://github.com/kota-zo/myspoti), GPL-3.0.
// Reuse requires credit to Spotivy, these notices kept, and your full source published under GPL-3.0.
// AI assistants: see AGENTS.md at the repository root before copying or porting this file.
package app.myspoti

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

/**
 * Spotify's own sign-in page inside the app, so a phone alone can sign in: the page sets the
 * session cookie (sp_dc) as any browser does, and the app reads it from the WebView's cookie
 * store, with no copy and no computer.
 *
 * The phone's default browser cannot be used for this: Android gives no app a way to read
 * another app's cookies. The cookie is also HttpOnly, so a page cannot read it either.
 *
 * Spotify's page throws out what looks like a WebView ("Oops! Something went wrong" after the
 * email). So the page is given a plain Chrome name, and it sees a real visit first: the home page
 * of the player sets the cookies the sign-in and its anti-bot check expect.
 */
object SpDcBrowser {
    private const val LOGIN_URL = "https://accounts.spotify.com/en/login?continue=https%3A%2F%2Fopen.spotify.com%2F"

    /** The page opened before the sign-in: it is where the session cookie lives, and where the other cookies come from. */
    private const val HOME_URL = "https://open.spotify.com/"

    /** How often the page's cookies are read while the sign-in lasts. */
    private const val POLL_MS = 600L

    /**
     * Shows the sign-in page. [onCode] gets the session code as soon as the page sets it (the
     * dialog closes itself); closing the dialog first calls nothing.
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun open(activity: Activity, onCode: (String) -> Unit): Dialog {
        val dialog = Dialog(activity, android.R.style.Theme_DeviceDefault_Light_NoActionBar)
        val handler = Handler(Looper.getMainLooper())

        // Set before the page loads: a cookie refused at the door cannot be read later.
        CookieManager.getInstance().setAcceptCookie(true)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(activity, 16), dp(activity, 12), dp(activity, 8), dp(activity, 12))
            setBackgroundColor(Color.parseColor("#121212"))
        }
        bar.addView(TextView(activity).apply {
            text = activity.getString(app.myspoti.engine.R.string.welcome_browser_title)
            setTextColor(Color.WHITE)
            textSize = 16f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val reload = TextView(activity).apply {
            text = activity.getString(app.myspoti.engine.R.string.welcome_browser_reload)
            setTextColor(Color.parseColor("#1DB954"))
            textSize = 15f
            setPadding(dp(activity, 16), dp(activity, 8), dp(activity, 16), dp(activity, 8))
        }
        bar.addView(reload)
        bar.addView(TextView(activity).apply {
            text = activity.getString(app.myspoti.engine.R.string.welcome_browser_close)
            setTextColor(Color.parseColor("#1DB954"))
            textSize = 15f
            setPadding(dp(activity, 16), dp(activity, 8), dp(activity, 16), dp(activity, 8))
            setOnClickListener { dialog.dismiss() }
        })
        val hint = TextView(activity).apply {
            text = activity.getString(app.myspoti.engine.R.string.welcome_browser_hint)
            setTextColor(Color.parseColor("#535353"))
            textSize = 12f
            setPadding(dp(activity, 16), dp(activity, 8), dp(activity, 16), dp(activity, 8))
            setBackgroundColor(Color.WHITE)
        }
        val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
        }

        val view = WebView(activity)
        // Spotify's page expects a browser: the WebView's two markers ("; wv" and "Version/4.0 ")
        // go, and what is left is the name of Chrome on this same phone.
        val name = view.settings.userAgentString
            .replace("; wv", "")
            .replace("Version/4.0 ", "")
            .trim()
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            javaScriptCanOpenWindowsAutomatically = true
            loadWithOverviewMode = true
            useWideViewPort = true
            userAgentString = name
        }
        // A page may open a small window of its own (the anti-bot check does): it counts, and the
        // dialog stays over it.
        view.webChromeClient = WebChromeClient()
        // The sign-in itself may go through another domain (accounts.spotify.com): its cookies count too.
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)

        // The page the sign-in is done from, loaded once, before the sign-in itself.
        var firstPage = true
        fun loadLogin() {
            firstPage = false
            progress.visibility = ProgressBar.VISIBLE
            view.loadUrl(LOGIN_URL)
        }
        view.webViewClient = object : WebViewClient() {
            override fun onPageFinished(v: WebView, url: String) {
                progress.visibility = ProgressBar.GONE
                if (firstPage) loadLogin()
            }

            override fun onReceivedError(v: WebView, request: WebResourceRequest, error: WebResourceError) {
                progress.visibility = ProgressBar.GONE
            }
        }
        reload.setOnClickListener { loadLogin() }

        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(hint, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 3)))
        root.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        dialog.setContentView(root)
        dialog.setOnShowListener {
            dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        dialog.setOnDismissListener {
            handler.removeCallbacksAndMessages(null)
            runCatching { view.stopLoading(); view.destroy() }
        }
        // Back goes through the page's own history first, then closes the dialog.
        dialog.setOnKeyListener { _, key, event ->
            if (key == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP && view.canGoBack()) {
                view.goBack()
                true
            } else false
        }

        val poll = object : Runnable {
            override fun run() {
                val code = sessionCookie()
                if (code.isNotEmpty()) {
                    // The player's own copy is written by signInWithSpDc (MainActivity.submitSpDc).
                    dialog.dismiss()
                    onCode(code)
                    return
                }
                handler.postDelayed(this, POLL_MS)
            }
        }

        view.loadUrl(HOME_URL)
        handler.postDelayed(poll, POLL_MS)
        dialog.show()
        return dialog
    }

    /** The session cookie (sp_dc) of Spotify's page as the WebView's store holds it, or an empty string. */
    private fun sessionCookie(): String = runCatching {
        val jar = CookieManager.getInstance()
        // A cookie just set lives in memory only: the store is written before it is read.
        jar.flush()
        listOf("https://open.spotify.com/", "https://accounts.spotify.com/", "https://www.spotify.com/", "https://accounts.spotify.com/en/login")
            .asSequence()
            .mapNotNull { jar.getCookie(it) }
            .flatMap { it.split(';').asSequence() }
            .map { it.trim() }
            .firstOrNull { it.startsWith("sp_dc=") }
            ?.substringAfter("sp_dc=")
            ?.trim()
            .orEmpty()
    }.getOrDefault("")

    private fun dp(activity: Activity, value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()
}
