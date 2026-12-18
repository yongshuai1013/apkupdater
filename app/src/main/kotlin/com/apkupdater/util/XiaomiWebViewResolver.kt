package com.apkupdater.util

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException


/**
 * Xiaomi's download token is minted by Xiaomi's own verification SDK on its detail page,
 * so the page itself is shown in an in-app WebView and the person taps Download there.
 * Nothing is clicked for them and no token is forged: this only watches for the file
 * navigation Xiaomi's page starts once its verification has passed, then hands that link
 * (with the WebView's cookies and user agent) to the normal download path.
 *
 * The dialog shape mirrors ApkMirrorWebViewResolver's session: rendered in the main
 * window by MainScreen, cancellable, with an open-in-browser escape.
 */
class XiaomiWebViewResolver {

	class Resolved(val url: String, val headers: Map<String, String>)

	class Stopped : IOException("Xiaomi page closed before a download started")

	class Session(
		val pageUrl: String,
		internal val attachWebView: (Context) -> View,
		internal val detachWebView: (View) -> Unit,
		private val onDismiss: (openInBrowser: Boolean) -> Unit
	) {
		fun createWebView(activityContext: Context): View = attachWebView(activityContext)

		fun releaseWebView(view: View) = detachWebView(view)

		fun cancel(openInBrowser: Boolean = false) {
			onDismiss(openInBrowser)
		}
	}

	private val _session = MutableStateFlow<Session?>(null)
	val session: StateFlow<Session?> = _session

	@SuppressLint("SetJavaScriptEnabled")
	suspend fun resolve(pageUrl: String, shouldStop: () -> Boolean): Resolved =
		withContext(Dispatchers.Main) {
			if (!AppVisibility.foreground) {
				throw IOException("Xiaomi page needs a foreground window for $pageUrl")
			}
			val outcome = CompletableDeferred<Resolved>()
			var activeWebView: WebView? = null
			val startedAt = SystemClock.elapsedRealtime()

			fun completeWithFile(fileUrl: String) {
				if (outcome.isCompleted) return
				val headers = mutableMapOf<String, String>()
				runCatching { CookieManager.getInstance().getCookie(fileUrl) }
					.getOrNull()?.takeIf { it.isNotEmpty() }
					?.let { headers["Cookie"] = it }
				activeWebView?.settings?.userAgentString?.takeIf { it.isNotEmpty() }
					?.let { headers["User-Agent"] = it }
				headers["Referer"] = pageUrl
				Log.i(TAG, "Xiaomi page handed over a download link")
				_session.value = null
				outcome.complete(Resolved(fileUrl, headers))
			}

			val session = Session(
				pageUrl = pageUrl,
				attachWebView = { activityContext ->
					activeWebView?.let { existing ->
						(existing.parent as? ViewGroup)?.removeView(existing)
						return@Session existing
					}
					try {
						WebView(activityContext).apply {
							layoutParams = ViewGroup.LayoutParams(
								ViewGroup.LayoutParams.MATCH_PARENT,
								ViewGroup.LayoutParams.MATCH_PARENT
							)
							isFocusable = true
							isFocusableInTouchMode = true
							CookieManager.getInstance().let { cm ->
								cm.setAcceptCookie(true)
								cm.setAcceptThirdPartyCookies(this, true)
							}
							settings.apply {
								javaScriptEnabled = true
								domStorageEnabled = true
								useWideViewPort = true
								loadWithOverviewMode = true
								javaScriptCanOpenWindowsAutomatically = false
								setSupportMultipleWindows(false)
							}
							webChromeClient = WebChromeClient()
							webViewClient = object : WebViewClient() {
								override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
									super.onPageStarted(view, url, favicon)
									if (url != null && isFileLink(url)) completeWithFile(url)
								}

								override fun shouldOverrideUrlLoading(
									view: WebView,
									request: WebResourceRequest
								): Boolean {
									val uri = request.url ?: return false
									val scheme = uri.scheme?.lowercase().orEmpty()
									// App-store deep links (mimarket:// etc.) go nowhere here.
									if (scheme != "http" && scheme != "https") return true
									val url = uri.toString()
									if (isFileLink(url)) {
										completeWithFile(url)
										return true
									}
									return false
								}
							}
							setDownloadListener { url, _, _, _, _ ->
								if (isFileLink(url)) completeWithFile(url)
							}
							activeWebView = this
							post {
								requestFocus()
								loadUrl(pageUrl)
							}
						}
					} catch (t: Throwable) {
						activeWebView = null
						Log.e(TAG, "Failed to initialize system WebView", t)
						_session.value = null
						if (!outcome.isCompleted) outcome.completeExceptionally(t)
						View(activityContext)
					}
				},
				detachWebView = { view ->
					(view.parent as? ViewGroup)?.removeView(view)
				},
				onDismiss = {
					_session.value = null
					if (!outcome.isCompleted) outcome.completeExceptionally(Stopped())
				}
			)

			_session.value = session

			val watcher = launch {
				while (isActive && !outcome.isCompleted) {
					if (shouldStop()) {
						outcome.completeExceptionally(Stopped())
						break
					}
					if (SystemClock.elapsedRealtime() - startedAt > INTERACTIVE_TIMEOUT_MS) {
						outcome.completeExceptionally(
							IOException("Xiaomi page timed out before a download started")
						)
						break
					}
					if (!outcome.isCompleted) delay(POLL_INTERVAL_MS)
				}
			}

			try {
				outcome.await()
			} finally {
				watcher.cancel()
				_session.value = null
				runCatching { CookieManager.getInstance().flush() }
				activeWebView?.let { wv ->
					runCatching {
						(wv.parent as? ViewGroup)?.removeView(wv)
						wv.stopLoading()
						wv.loadUrl("about:blank")
						wv.onPause()
						wv.destroy()
					}
				}
				activeWebView = null
			}
		}

	companion object {
		private const val TAG = "XiaomiWebView"
		private const val POLL_INTERVAL_MS = 450L
		// A person has to read the page and tap Download; three minutes, not ninety seconds.
		private const val INTERACTIVE_TIMEOUT_MS = 180_000L

		/** The file navigation Xiaomi's page starts: its download gateway or a CDN APK. */
		internal fun isFileLink(url: String): Boolean {
			val parsed = url.toHttpUrlOrNull() ?: return false
			val host = parsed.host.lowercase()
			val path = parsed.encodedPath.lowercase()
			if (host == "r.app.xiaomi.com" && path.startsWith("/download/")) return true
			if (host.endsWith("market.xiaomi.com") && path.contains("/download/")) return true
			return path.endsWith(".apk")
		}
	}
}
