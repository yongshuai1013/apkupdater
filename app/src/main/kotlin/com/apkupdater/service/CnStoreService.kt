package com.apkupdater.service

import okhttp3.ResponseBody
import retrofit2.http.GET
import retrofit2.http.Url


/** Plain GETs for the Chinese stores, whose answers are parsed by hand in their repositories. */
interface CnStoreService {

	@GET
	suspend fun get(@Url url: String): ResponseBody

}
