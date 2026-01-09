package com.lagradost.cloudstream3.extractors

import android.util.Log
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrl

object FaselHDLazyInterceptor : Interceptor {
    private const val TAG = "FaselHDLazy"
    const val LAZY_SCHEME = "lazy"
    const val LAZY_HOST = "faselhd"

    // Helper to create a lazy URL
    fun createLazyUrl(serverName: String, url: String, referer: String): String {
        // Encode keys to avoid issues
        return "https://$LAZY_HOST?source=${java.net.URLEncoder.encode(url, "UTF-8")}&ref=${java.net.URLEncoder.encode(referer, "UTF-8")}&name=${java.net.URLEncoder.encode(serverName, "UTF-8")}"
            .replace("https://", "$LAZY_SCHEME://")
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url

        if (url.scheme == LAZY_SCHEME && url.host == LAZY_HOST) {
            Log.i(TAG, "Intercepted lazy link: $url")
            
            val sourceUrl = url.queryParameter("source")
            val referer = url.queryParameter("ref")
            val name = url.queryParameter("name") ?: "FaselHD"

            if (sourceUrl == null) {
                return chain.proceed(request) // Should fail but safe
            }

            // Perform extraction synchronously (OkHttp is already background for ExoPlayer)
            val realUrl = runBlocking {
                extractRealUrl(sourceUrl, referer)
            }

            if (realUrl != null) {
                Log.i(TAG, "Resolved to: $realUrl")
                // Redirect to the real URL
                val newUrl = realUrl.toHttpUrl()
                val newRequest = request.newBuilder()
                    .url(newUrl)
                    .build()
                return chain.proceed(newRequest)
            } else {
                Log.e(TAG, "Failed to resolve lazy link")
            }
        }

        return chain.proceed(request)
    }

    private suspend fun extractRealUrl(url: String, referer: String?): String? {
        // Reuse the logic from FaselHDPlayerExtractor (or instantiate it)
        // Since we are in the app module (or library if this file is there), we can use the extractor.
        // Assuming this is in library module where FaselHDPlayerExtractor is.
        
        val extractor = FaselHDPlayerExtractor()
        var resultUrl: String? = null
        
        extractor.getUrl(url, referer, {}, { link ->
            // Prioritize master.m3u8 (the adaptive playlist)
            if (link.url.contains("master.m3u8")) {
                resultUrl = link.url
            } else if (resultUrl == null) {
                resultUrl = link.url
            }
        })
        
        return resultUrl
    }
}
