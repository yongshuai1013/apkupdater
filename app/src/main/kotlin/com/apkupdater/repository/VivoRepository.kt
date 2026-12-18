package com.apkupdater.repository

import android.net.Uri
import android.util.Log
import androidx.core.net.toUri
import com.apkupdater.data.ui.AppInstalled
import com.apkupdater.data.ui.AppUpdate
import com.apkupdater.data.ui.Link
import com.apkupdater.data.ui.VivoSource
import com.apkupdater.data.ui.isPackageName
import com.apkupdater.prefs.Prefs
import com.apkupdater.service.CnStoreService
import com.google.gson.JsonObject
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
 * vivo App Store (CN), measured 2026-12-18. Endpoints as Obtainium's vivo source uses them
 * (GPL-3.0, same licence as this app); the H5 APIs need no authentication.
 *
 * The store keys everything by its own numeric id, and its search does not resolve a package
 * name — searching "com.tencent.mm" returns lookalikes. Searching the installed app's NAME
 * does find it, and every result carries package_name, so an update check is a name search
 * per app kept only on an exact package match. Results already carry version_name,
 * version_code, size and icon; the download is downloadApkFile?id=<id>, which redirects to
 * the APK on vivo's CDN (verified by probe).
 *
 * Off by default, six requests at a time, one app failing does not fail the source.
 */
class VivoRepository(
	private val service: CnStoreService,
	private val prefs: Prefs
) {

	suspend fun updates(apps: List<AppInstalled>) = flow {
		val valid = apps.filter { isPackageName(it.packageName) && it.name.isNotBlank() }
		val semaphore = Semaphore(6)
		val found = coroutineScope {
			valid.map { app ->
				async {
					semaphore.withPermit {
						runCatching {
							searchStore(app.name)
								.firstOrNull { it.get("package_name")?.asString == app.packageName }
								?.let { toAppUpdate(it, app) }
								?.takeIf { it.versionCode > app.versionCode }
						}.onFailure {
							Log.w(TAG, "Lookup failed for ${app.packageName}", it)
						}.getOrNull()
					}
				}
			}.awaitAll().filterNotNull()
		}
		Log.i(TAG, "vivo: ${found.size} updates of ${valid.size} installed.")
		emit(found)
	}.catch {
		Log.e(TAG, "Error looking for updates.", it)
		throw it
	}

	suspend fun search(text: String) = flow {
		val found = searchStore(text.trim())
			.mapNotNull { item ->
				val pkg = item.get("package_name")?.asString.orEmpty()
				if (isPackageName(pkg)) toAppUpdate(item, null) else null
			}
			.distinctBy { it.packageName }
			.take(SEARCH_LIMIT)
		emit(Result.success(found))
	}.catch {
		Log.e(TAG, "Error searching.", it)
		emit(Result.failure(it))
	}

	private suspend fun searchStore(query: String): List<JsonObject> {
		if (query.isEmpty()) return emptyList()
		val url = SEARCH_URL + URLEncoder.encode(query, "UTF-8")
		val json = JsonParser.parseString(service.get(url).string()).asJsonObject
		if (json.get("code")?.asInt != 0) return emptyList()
		val response = json.getAsJsonObject("data")?.getAsJsonObject("appSearchResponse")
			?: return emptyList()
		if (response.get("result")?.asBoolean != true) return emptyList()
		return response.getAsJsonArray("value")?.map { it.asJsonObject } ?: emptyList()
	}

	private fun toAppUpdate(item: JsonObject, app: AppInstalled?): AppUpdate? {
		val id = item.get("id")?.asString?.takeIf { it.isNotEmpty() } ?: return null
		val packageName = item.get("package_name")?.asString.orEmpty()
		val version = item.get("version_name")?.asString?.takeIf { it.isNotEmpty() } ?: return null
		if (!filterAlpha(version) || !filterBeta(version)) return null
		val icon = item.get("icon_url")?.asString.orEmpty()
		// The store reports size in kilobytes here (289765 for WeChat's 296 MB APK).
		val sizeKb = item.get("size")?.asLong ?: 0L
		return AppUpdate(
			name = item.get("title_zh")?.asString?.ifEmpty { packageName } ?: packageName,
			packageName = packageName,
			version = version,
			oldVersion = app?.version ?: "?",
			versionCode = item.get("version_code")?.asLong ?: 0L,
			oldVersionCode = app?.versionCode ?: 0L,
			source = VivoSource,
			iconUri = if (icon.startsWith("http")) icon.toUri() else Uri.EMPTY,
			link = Link.Url(
				"https://appstore.vivo.com.cn/appinfo/downloadApkFile?id=$id",
				sizeKb * 1024
			),
			whatsNew = item.get("remark")?.asString.orEmpty(),
			sourceUrl = "https://h5.appstore.vivo.com.cn/#/detail?id=$id"
		)
	}

	private fun filterAlpha(version: String) =
		!(prefs.ignoreAlpha.get() && version.contains("alpha", true))

	private fun filterBeta(version: String) =
		!(prefs.ignoreBeta.get() && version.contains("beta", true))

	companion object {
		private const val TAG = "VivoRepository"
		private const val SEARCH_LIMIT = 10
		private const val SEARCH_URL =
			"https://h5-api.appstore.vivo.com.cn/h5appstore/search/result-list" +
				"?app_version=2100&page_index=1&apps_per_page=20&target=local&cfrom=2&key="
	}

}
