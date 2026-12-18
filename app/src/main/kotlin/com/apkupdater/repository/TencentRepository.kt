package com.apkupdater.repository

import android.util.Log
import androidx.core.net.toUri
import com.apkupdater.data.ui.AppInstalled
import com.apkupdater.data.ui.AppUpdate
import com.apkupdater.data.ui.Link
import com.apkupdater.data.ui.TencentSource
import com.apkupdater.data.ui.isPackageName
import com.apkupdater.prefs.Prefs
import com.apkupdater.service.CnStoreService
import com.apkupdater.util.isVersionDowngrade
import com.google.gson.JsonParser
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.IOException


/**
 * Tencent App Store (应用宝), measured 2026-12-18.
 *
 * The detail page at sj.qq.com/appdetail/<package> carries a __NEXT_DATA__ JSON blob; the
 * yybn_game_basic_info card inside it is the app itself, with version_name, apk_size and a
 * direct download_url. There is no versionCode anywhere in it, so newer-or-not is judged by
 * version name alone, and an equal name is not an update. The older a.app.qq.com endpoint
 * Obtainium uses timed out from our probe; the page answered.
 *
 * One page per installed package is heavy (about 270 KB), so requests run six at a time and
 * the source is off by default. A package the store does not carry answers 404, which is
 * "not here", not a failure; anything else failing for one app does not fail the source.
 */
class TencentRepository(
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
		Log.i(TAG, "Tencent: ${found.size} updates of ${valid.size} installed.")
		emit(found)
	}.catch {
		Log.e(TAG, "Error looking for updates.", it)
		throw it
	}

	/** Search resolves a package name exactly; the store has no name search we can call. */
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
			service.get("https://sj.qq.com/appdetail/$packageName").string()
		} catch (e: retrofit2.HttpException) {
			if (e.code() == 404) return null
			throw e
		}
		val blob = NEXT_DATA.find(html)?.groupValues?.get(1)
			?: throw IOException("Tencent page for $packageName carries no __NEXT_DATA__")
		val components = JsonParser.parseString(blob).asJsonObject
			.getAsJsonObject("props")?.getAsJsonObject("pageProps")
			?.getAsJsonObject("dynamicCardResponse")?.getAsJsonObject("data")
			?.getAsJsonArray("components") ?: return null
		val record = components.firstNotNullOfOrNull { component ->
			val obj = component.asJsonObject
			if (obj.get("cardId")?.asString != "yybn_game_basic_info") return@firstNotNullOfOrNull null
			obj.getAsJsonObject("data")?.getAsJsonArray("itemData")
				?.firstOrNull { it.asJsonObject.get("pkg_name")?.asString == packageName }
				?.asJsonObject
		} ?: return null
		val version = record.get("version_name")?.asString?.takeIf { it.isNotEmpty() } ?: return null
		val url = record.get("download_url")?.asString?.takeIf { it.isNotEmpty() } ?: return null
		if (app != null && (version == app.version || isVersionDowngrade(app.version, version))) {
			return null
		}
		if (!filterAlpha(version) || !filterBeta(version)) return null
		val icon = record.get("icon")?.asString.orEmpty()
		return AppUpdate(
			name = record.get("name")?.asString?.ifEmpty { packageName } ?: packageName,
			packageName = packageName,
			version = version,
			oldVersion = app?.version ?: "?",
			versionCode = 0L,
			oldVersionCode = app?.versionCode ?: 0L,
			source = TencentSource,
			iconUri = if (icon.startsWith("http")) icon.toUri() else android.net.Uri.EMPTY,
			link = Link.Url(url, record.get("apk_size")?.asString?.toLongOrNull() ?: 0L),
			whatsNew = record.get("description")?.asString.orEmpty(),
			sourceUrl = "https://sj.qq.com/appdetail/$packageName"
		)
	}

	private fun filterAlpha(version: String) =
		!(prefs.ignoreAlpha.get() && version.contains("alpha", true))

	private fun filterBeta(version: String) =
		!(prefs.ignoreBeta.get() && version.contains("beta", true))

	companion object {
		private const val TAG = "TencentRepository"
		private val NEXT_DATA = Regex(
			"""<script id="__NEXT_DATA__"[^>]*>(.*?)</script>""",
			RegexOption.DOT_MATCHES_ALL
		)
	}

}
