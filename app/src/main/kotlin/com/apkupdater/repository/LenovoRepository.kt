package com.apkupdater.repository

import android.util.Log
import androidx.core.net.toUri
import com.apkupdater.data.ui.AppInstalled
import com.apkupdater.data.ui.AppUpdate
import com.apkupdater.data.ui.LenovoSource
import com.apkupdater.data.ui.Link
import com.apkupdater.data.ui.isPackageName
import com.apkupdater.prefs.Prefs
import com.apkupdater.service.CnStoreService
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit


/**
 * Lenovo App Store (联想应用商店 / 乐商店), measured 2026-12-18.
 *
 * The mobile web detail page at 3g.lenovomm.com/redsea/<package> is server-rendered and
 * carries everything in plain HTML: the current version name, and in its download schema
 * dlvc (the real versionCode), dlsize and dlicon. The ordinary-download link,
 * 3g.lenovomm.com/w3g/yydownload/<package>/17071 (17071 is the web channel the page itself
 * uses), redirects to a signed CDN APK; a ranged probe answered 206 with the exact size.
 * No account, no token. A package the store does not carry answers 500 on the detail page,
 * which is "not here", not a failure.
 *
 * One page per installed package, so requests run six at a time and the source is off by
 * default, like Tencent and vivo. Newer-or-not is judged by versionCode, which this store
 * does give, so an equal or older code is never reported.
 */
class LenovoRepository(
	private val service: CnStoreService,
	private val prefs: Prefs
) {

	suspend fun updates(apps: List<AppInstalled>) = flow {
		val valid = apps.filter { isPackageName(it.packageName) }
		val semaphore = Semaphore(6)
		val found = coroutineScope {
			valid.map { app ->
				async {
					semaphore.withPermit {
						runCatching { lookup(app.packageName, app) }
							.onFailure { Log.w(TAG, "Lookup failed for ${app.packageName}", it) }
							.getOrNull()
					}
				}
			}.awaitAll().filterNotNull()
		}
		Log.i(TAG, "Lenovo: ${found.size} updates of ${valid.size} installed.")
		emit(found)
	}.catch {
		Log.e(TAG, "Error looking for updates.", it)
		throw it
	}

	/** Search resolves a package name exactly; the web search page is a script we do not call. */
	suspend fun search(text: String) = flow {
		val query = text.trim()
		val found = if (isPackageName(query)) {
			listOfNotNull(runCatching { lookup(query, null) }.getOrNull())
		} else {
			emptyList()
		}
		emit(Result.success(found))
	}.catch {
		Log.e(TAG, "Error searching.", it)
		emit(Result.failure(it))
	}

	private suspend fun lookup(packageName: String, app: AppInstalled?): AppUpdate? {
		val html = try {
			service.get("https://3g.lenovomm.com/redsea/$packageName").string()
		} catch (e: retrofit2.HttpException) {
			if (e.code() == 404 || e.code() == 500) return null
			throw e
		}
		// The page's own download schema names this package; without it the page is not this app.
		val schema = SCHEMA.findAll(html).firstOrNull {
			it.groupValues[1] == packageName
		} ?: return null
		val versionCode = schema.groupValues[2].toLongOrNull() ?: return null
		val size = schema.groupValues[4].toLongOrNull() ?: 0L
		val icon = schema.groupValues[5]
		val version = VERSION.find(html)?.groupValues?.get(1)?.trim()
			?.takeIf { it.isNotEmpty() } ?: return null
		if (app != null && versionCode <= app.versionCode) return null
		if (!filterAlpha(version) || !filterBeta(version)) return null
		return AppUpdate(
			name = schema.groupValues[3].ifEmpty { packageName },
			packageName = packageName,
			version = version,
			oldVersion = app?.version ?: "?",
			versionCode = versionCode,
			oldVersionCode = app?.versionCode ?: 0L,
			source = LenovoSource,
			iconUri = if (icon.startsWith("http")) icon.toUri() else android.net.Uri.EMPTY,
			link = Link.Url(
				"https://3g.lenovomm.com/w3g/yydownload/$packageName/17071", size
			),
			sourceUrl = "https://3g.lenovomm.com/redsea/$packageName"
		)
	}

	private fun filterAlpha(version: String) =
		!(prefs.ignoreAlpha.get() && version.contains("alpha", true))

	private fun filterBeta(version: String) =
		!(prefs.ignoreBeta.get() && version.contains("beta", true))

	companion object {
		private const val TAG = "LenovoRepository"
		// dlpn=<package>&dlvc=<versionCode>&dlname=<name>&dlsize=<bytes>&dlicon=<url>
		private val SCHEMA = Regex(
			"""dlpn=([^&"]+)&dlvc=(\d+)&dlname=([^&"]*)&dlsize=(\d+)&dlicon=([^&"]+)"""
		)
		private val VERSION = Regex(
			"""当前版本：</span>\s*<span class="text">\s*([^<]+)"""
		)
	}

}
