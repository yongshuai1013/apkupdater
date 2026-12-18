package com.apkupdater.repository

import android.content.Context
import android.os.Build
import android.util.Log
import com.apkupdater.R
import com.apkupdater.data.ui.AppInstalled
import com.apkupdater.data.ui.AppUpdate
import com.apkupdater.data.ui.Link
import com.apkupdater.data.ui.OppoSource
import com.apkupdater.data.ui.isPackageName
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow


/**
 * OPPO App Store (HeyTap 軟件商店), measured 2026-12-18.
 *
 * There is no web catalogue to read and no public API: store.oppomobile.com only offers
 * the store client itself. The client protocol is a private binary one whose requests
 * are signed with fixed keys; the one public implementation carries no usable licence
 * for those keys, so this fork does not speak that protocol and does not ship the keys.
 *
 * What remains is delegation, the shape the user picked: this source cannot check
 * versions, so [updates] honestly finds nothing, and a search by exact package name
 * gives one card whose Install opens that app's page in the official OPPO store app
 * (com.oppo.market, falling back to com.heytap.market) via market://details, where the
 * person checks the version and taps Install themselves, no account needed. If neither
 * store app is installed, Install says so instead of failing silently.
 *
 * Off by default like the other Chinese stores.
 */
class OppoRepository(
	private val context: Context
) {

	/** No version check exists for this store; never invent update cards. */
	suspend fun updates(apps: List<AppInstalled>) = flow {
		Log.i(TAG, "OPPO: no version check; ${apps.size} installed not checked.")
		emit(emptyList<AppUpdate>())
	}.catch {
		Log.e(TAG, "Error looking for updates.", it)
		throw it
	}

	/** Search resolves a package name exactly, like Tencent, Lenovo and Xiaomi. */
	suspend fun search(text: String) = flow {
		val query = text.trim()
		val found = if (isPackageName(query)) listOf(card(query)) else emptyList()
		emit(Result.success(found))
	}.catch {
		Log.e(TAG, "Error searching.", it)
		emit(Result.failure(it))
	}

	private fun card(packageName: String): AppUpdate {
		val pm = context.packageManager
		val info = runCatching { pm.getPackageInfo(packageName, 0) }.getOrNull()
		val label = info?.applicationInfo?.let { pm.getApplicationLabel(it).toString() }
			?.takeIf { it.isNotEmpty() } ?: packageName
		val installedCode = info?.let {
			if (Build.VERSION.SDK_INT >= 28) it.longVersionCode
			else @Suppress("DEPRECATION") it.versionCode.toLong()
		} ?: 0L
		return AppUpdate(
			name = label,
			packageName = packageName,
			version = context.getString(R.string.oppo_card_version),
			oldVersion = info?.versionName ?: "?",
			versionCode = 0L,
			oldVersionCode = installedCode,
			source = OppoSource,
			link = Link.StoreApp(STORE_PACKAGES, packageName),
			whatsNew = context.getString(R.string.oppo_card_note),
			sourceUrl = "market://details?id=$packageName"
		)
	}

	companion object {
		private const val TAG = "OppoRepository"

		/** CN store first, then the HeyTap package name. */
		val STORE_PACKAGES = listOf("com.oppo.market", "com.heytap.market")
	}

}
