package com.apkupdater.repository

import android.net.Uri
import android.util.Log
import androidx.core.net.toUri
import com.apkupdater.data.ui.AppInstalled
import com.apkupdater.data.ui.AppUpdate
import com.apkupdater.data.ui.Link
import com.apkupdater.data.ui.XiaomiSource
import com.apkupdater.data.ui.isPackageName
import com.apkupdater.prefs.Prefs
import com.apkupdater.service.CnStoreService
import com.google.gson.JsonParser
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.URLEncoder


/**
 * Xiaomi App Store (小米应用商店), measured 2026-12-18.
 *
 * Version checks use the same public JSON the store's own mobile web detail page calls,
 * app.market.xiaomi.com/apm/app/package/<package> with the web page's ajaxData fields as
 * query parameters (without them it answers 400 "参数不能为空"). It gives the real
 * versionCode, version name, size and icon, no account. A package the store does not
 * carry answers a shell with no "app" object, which is "not here", not a failure.
 * Measured: WeChat 8.0.81/3240 and Alipay 12.12.66.8000/212610 with the web defaults
 * (sdk=19); a higher sdk value was served an older WeChat, so the web shape is kept as is.
 *
 * Downloading is different: r.app.xiaomi.com/download/<appId> needs a token minted by
 * Xiaomi's own verification SDK on the detail page. We do not mint or forge that token.
 * The card therefore carries [Link.WebPage] to the official detail page; at install time
 * it opens in an in-app WebView, the person taps Download there, Xiaomi's verification
 * runs on Xiaomi's page, and the resulting file link is handed back to the normal
 * download/install path. See util/XiaomiWebViewResolver.kt.
 *
 * One request per installed package, six at a time, off by default like the other
 * Chinese stores. Newer-or-not is judged by versionCode.
 */
class XiaomiRepository(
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
		Log.i(TAG, "Xiaomi: ${found.size} updates of ${valid.size} installed.")
		emit(found)
	}.catch {
		Log.e(TAG, "Error looking for updates.", it)
		throw it
	}

	/** Search resolves a package name exactly, like Tencent and Lenovo. */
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
		val body = try {
			service.get(detailApiUrl(packageName)).string()
		} catch (e: retrofit2.HttpException) {
			if (e.code() == 404) return null
			throw e
		}
		val root = JsonParser.parseString(body).asJsonObject
		val obj = root.getAsJsonObject("app") ?: return null
		if (obj.get("packageName")?.asString != packageName) return null
		val versionCode = obj.get("versionCode")?.asLong ?: return null
		val version = obj.get("versionName")?.asString?.takeIf { it.isNotEmpty() } ?: return null
		if (app != null && versionCode <= app.versionCode) return null
		if (!filterAlpha(version) || !filterBeta(version)) return null
		val size = obj.get("apkSize")?.asLong ?: 0L
		val iconPath = obj.get("icon")?.asString.orEmpty()
		val thumbnail = root.get("thumbnail")?.asString.orEmpty()
		val icon = when {
			iconPath.startsWith("http") -> iconPath
			iconPath.isNotEmpty() && thumbnail.isNotEmpty() -> thumbnail + iconPath
			else -> ""
		}
		val pageUrl = "https://app.mi.com/details?id=$packageName"
		return AppUpdate(
			name = obj.get("displayName")?.asString?.ifEmpty { packageName } ?: packageName,
			packageName = packageName,
			version = version,
			oldVersion = app?.version ?: "?",
			versionCode = versionCode,
			oldVersionCode = app?.versionCode ?: 0L,
			source = XiaomiSource,
			iconUri = if (icon.startsWith("http")) icon.toUri() else Uri.EMPTY,
			link = Link.WebPage(pageUrl, size),
			whatsNew = obj.get("changeLog")?.asString.orEmpty(),
			sourceUrl = pageUrl
		)
	}

	private fun filterAlpha(version: String) =
		!(prefs.ignoreAlpha.get() && version.contains("alpha", true))

	private fun filterBeta(version: String) =
		!(prefs.ignoreBeta.get() && version.contains("beta", true))

	companion object {
		private const val TAG = "XiaomiRepository"

		// The mobile web page's own ajaxData defaults, as query parameters. The fixed
		// clientId/imei/session are the web page's published placeholders, not a device's.
		private val AJAX_DATA = linkedMapOf(
			"os" to "1.1.1", "model" to "unknown", "ro" to "unknown",
			"marketVersion" to "1914102",
			"imei" to "cfcd208495d565ef66e7dff9f98764da",
			"miuiBigVersionName" to "unknown", "resolution" to "1080*1920",
			"webResVersion" to "0",
			"clientId" to "cfcd208495d565ef66e7dff9f98764da",
			"densityScaleFactor" to "3", "co" to "CN", "pageConfigVersion" to "0",
			"session" to "cfcd208495d565ef66e7dff9f98764da",
			"deviceType" to "0", "la" to "zh", "sdk" to "19", "mobileWeb" to "1",
			"page" to "0", "combine" to "1", "h5" to "1"
		)

		private fun detailApiUrl(packageName: String): String {
			val query = AJAX_DATA.entries.joinToString("&") { (k, v) ->
				"$k=${URLEncoder.encode(v, "UTF-8")}"
			}
			return "https://app.market.xiaomi.com/apm/app/package/$packageName?$query"
		}
	}

}
