package com.apkupdater.data.ui

import com.aurora.gplayapi.model.AppFile


sealed class Link {
    data object Empty: Link()
    data class Url(
        val link: String,
        val size: Long = 0L,
        /** Extra request headers the file host needs (Xiaomi's WebView cookies/UA). */
        val headers: Map<String, String> = emptyMap()
    ): Link()
    data class Xapk(val link: String, val size: Long = 0L): Link()
    data class Play(val getInstallFiles: suspend () -> List<AppFile>): Link()

    /**
     * One app delivered as several APKs installed together: a base and the config splits this
     * device needs (processor, screen density, language). RuStore's delivery since build 189.
     */
    data class Splits(val parts: List<Url>): Link()

    /**
     * No direct file link exists: [pageUrl] is the store's own detail page, opened in an
     * in-app WebView at install time so the store's own verification runs there and the
     * person taps Download themselves (Xiaomi). Resolved to a [Url] before any download.
     */
    data class WebPage(val pageUrl: String, val size: Long = 0L): Link()

    /**
     * No file link and no version check either: the store only serves its own app, so
     * installing means opening that app at [targetPackage]'s page and letting the person
     * tap Install there (OPPO). [storePackages] are tried in order; none installed is
     * reported, never silently dropped.
     */
    data class StoreApp(val storePackages: List<String>, val targetPackage: String): Link()

    /** Returns file size in bytes if known, 0 otherwise. */
    val fileSize: Long get() = when (this) {
        is Url -> size
        is Xapk -> size
        is Splits -> parts.sumOf { it.size }
        is WebPage -> size
        else -> 0L
    }
}
