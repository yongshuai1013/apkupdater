package com.apkupdater.repository

import android.net.Uri
import android.util.Log
import com.apkupdater.data.ui.AppInstalled
import com.apkupdater.data.ui.AppUpdate
import com.apkupdater.data.ui.Link
import com.apkupdater.data.ui.SamsungSource
import com.apkupdater.data.ui.isPackageName
import com.apkupdater.prefs.Prefs
import com.apkupdater.service.CnStoreService
import java.net.URLEncoder
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Samsung Galaxy Store, measured 2026-12-18.
 *
 * The store's stub endpoint, vas.samsungapps.com/stub/stubDownload.as, answers
 * anonymously — no account, no key — when the request carries a device profile
 * (model, CSC, MCC/MNC) and an extuk identity value; without extuk it answers
 * resultCode 1000 "Mandatory parameter is missing". A hit returns resultCode 1
 * with the real versionCode, versionName, contentSize and a signed https
 * downloadURI on a Samsung CDN (ranged probe: 206, PK header, exact size).
 *
 * Coverage is profile-shaped, so both profiles are asked and the higher
 * versionCode wins: the China profile (SM-S9480/CHC/460/00) serves the China
 * catalogue (WeChat 8.0.81 vc3240, Alipay, JD, QQ, NetEase Music, Amap and
 * Baidu Map all answered), the global profile (SM-S948B/DBT/425/01) serves
 * Samsung's own apps (SmartThings, Galaxy Store itself, Messages) and some
 * third-party ones (CamScanner). Apps in neither catalogue answer resultCode 0
 * ("not approved as stub" / no match for the conditions) — that is "not here",
 * not a failure, and no card is invented for them. Some apps may still require
 * a Samsung account in the official store; those simply never answer here.
 *
 * Two requests per installed package, so requests run six at a time and the
 * source is off by default, like the other store sources. Newer-or-not is
 * judged by versionCode, which this store does give.
 */
class SamsungRepository(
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
		Log.i(TAG, "Samsung: ${found.size} updates of ${valid.size} installed.")
		emit(found)
	}.catch {
		Log.e(TAG, "Error looking for updates.", it)
		throw it
	}

	/** Search resolves a package name exactly; there is no public keyword search. */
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
		val extuk = UUID.randomUUID().toString().replace("-", "")
		val hits = PROFILES.mapNotNull { profile ->
			runCatching { query(packageName, profile, extuk) }
				.onFailure { Log.w(TAG, "Profile ${profile.csc} failed for $packageName", it) }
				.getOrNull()
		}
		val best = hits.maxByOrNull { it.versionCode } ?: return null
		if (app != null && best.versionCode <= app.versionCode) return null
		if (!filterAlpha(best.version) || !filterBeta(best.version)) return null
		return AppUpdate(
			name = best.name.ifEmpty { packageName },
			packageName = packageName,
			version = best.version,
			oldVersion = app?.version ?: "?",
			versionCode = best.versionCode,
			oldVersionCode = app?.versionCode ?: 0L,
			source = SamsungSource,
			iconUri = Uri.EMPTY,
			link = Link.Url(best.downloadUri, best.size),
			sourceUrl = "https://galaxystore.samsung.com/detail/$packageName"
		)
	}

	private suspend fun query(packageName: String, profile: Profile, extuk: String): Hit? {
		val params = listOf(
			"appId" to packageName,
			"callerId" to "com.sec.android.app.samsungapps",
			"deviceId" to profile.model,
			"mcc" to profile.mcc,
			"mnc" to profile.mnc,
			"csc" to profile.csc,
			"sdkVer" to "35",
			"pd" to "0",
			"extuk" to extuk
		).joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
		val xml = service.get("https://vas.samsungapps.com/stub/stubDownload.as?$params").string()
		// The answer must be about the package asked for, and a hit is resultCode 1;
		// anything else is this profile not carrying it.
		if (field(xml, "appId") != packageName) return null
		if (field(xml, "resultCode") != "1") return null
		val downloadUri = field(xml, "downloadURI")?.takeIf { it.startsWith("https://") }
			?: return null
		val host = Uri.parse(downloadUri).host ?: return null
		if (!host.endsWith("samsungapps.com") && !host.endsWith("galaxyappstore.com")) return null
		val versionCode = field(xml, "versionCode")?.toLongOrNull() ?: return null
		val version = field(xml, "versionName")?.takeIf { it.isNotEmpty() } ?: return null
		return Hit(
			name = field(xml, "productName") ?: "",
			version = version,
			versionCode = versionCode,
			size = field(xml, "contentSize")?.toLongOrNull() ?: 0L,
			downloadUri = downloadUri
		)
	}

	private fun field(xml: String, name: String): String? {
		val match = Regex("""<$name>(?:<!\[CDATA\[)?(.*?)(?:\]\]>)?</$name>""", RegexOption.DOT_MATCHES_ALL)
			.find(xml) ?: return null
		return match.groupValues[1].trim()
	}

	private fun filterAlpha(version: String) =
		!(prefs.ignoreAlpha.get() && version.contains("alpha", true))

	private fun filterBeta(version: String) =
		!(prefs.ignoreBeta.get() && version.contains("beta", true))

	private data class Profile(val model: String, val csc: String, val mcc: String, val mnc: String)

	private data class Hit(
		val name: String,
		val version: String,
		val versionCode: Long,
		val size: Long,
		val downloadUri: String
	)

	companion object {
		private const val TAG = "SamsungRepository"
		private val PROFILES = listOf(
			Profile("SM-S9480", "CHC", "460", "00"),
			Profile("SM-S948B", "DBT", "425", "01")
		)
	}

}
