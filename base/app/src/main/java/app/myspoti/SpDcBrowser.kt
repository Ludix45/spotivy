// Myspoti (https://github.com/kota-zo/myspoti), GPL-3.0.
// Reuse requires credit to Myspoti, these notices kept, and your full source published under GPL-3.0.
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
 * another app's cookies, so the sign-in page is shown here, in the app.
 */
object SpDcBrowser {
    private const val LOGIN_URL = "https://accounts.spotify.com/en/login?continue=https%3A%2F%2Fopen.spotify.com%2F"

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
        bar.addView(TextView(activity).apply {
            text = activity.getString(app.myspoti.engine.R.string.welcome_browser_close)
            setTextColor(Color.parseColor("#1DB954"))
            textSize = 15f
            setPadding(dp(activity, 16), dp(activity, 8), dp(activity, 16), dp(activity, 8))
            setOnClickListener { dialog.dismiss() }
        })
        val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
        }

        val view = WebView(activity).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            // Spotify's page expects a browser: the WebView marker in the name ("; wv") goes.
            settings.userAgentString = settings.userAgentString.replace("; wv", "")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(v: WebView, url: String) { progress.visibility = ProgressBar.GONE }
            }
        }
        // The sign-in itself may go through another domain (accounts.spotify.com): its cookies count too.
        CookieManager.getInstance().apply { setAcceptCookie(true); setAcceptThirdPartyCookies(view, true) }

        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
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

        view.loadUrl(LOGIN_URL)
        handler.postDelayed(poll, POLL_MS)
        dialog.show()
        return dialog
    }

    /** The session cookie (sp_dc) of Spotify's page as the WebView's store holds it, or an empty string. */
    private fun sessionCookie(): String = runCatching {
        val jar = CookieManager.getInstance()
        listOf("https://open.spotify.com/", "https://accounts.spotify.com/", "https://www.spotify.com/")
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
