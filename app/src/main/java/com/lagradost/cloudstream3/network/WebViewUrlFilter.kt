package com.lagradost.cloudstream3.network

import android.net.Uri
import android.util.Log

/**
 * URL filtering for WebView requests.
 * 
 * This filter prevents crashes from non-HTTP URLs (intent://, data://, javascript://, blob://)
 * and can be extended for domain-based filtering in the future.
 * 
 * Install via [install] at app startup.
 */
object WebViewUrlFilter {
    private const val TAG = "WebViewUrlFilter"
    
    /** URL schemes that are allowed to be processed */
    private val ALLOWED_SCHEMES = setOf("http", "https", "data", "blob")
    
    /**
     * Filters URLs for the WebView.
     * 
     * @param interceptedUrl The URL being intercepted/requested
     * @param pageUrl The original page URL (provider domain context for future use)
     * @return true if URL should be processed, false to skip
     */
    fun filterUrl(interceptedUrl: String, pageUrl: String): Boolean {
        val scheme = try {
            Uri.parse(interceptedUrl).scheme?.lowercase()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse URL: $interceptedUrl", e)
            return false
        }
        
        if (scheme !in ALLOWED_SCHEMES) {
            Log.d(TAG, "Blocked non-HTTP URL ($scheme): $interceptedUrl")
            return false
        }
        
        // Future: Add domain-based filtering here
        // Example: Check if interceptedUrl domain is related to pageUrl domain
        // val pageDomain = Uri.parse(pageUrl).host
        // val interceptedDomain = Uri.parse(interceptedUrl).host
        // if (!isAllowedDomain(interceptedDomain, pageDomain)) return false
        
        return true
    }
    
    /**
     * Installs the URL filter into WebViewResolver.
     * Call this during app initialization.
     */
    fun install() {
        WebViewResolver.urlFilter = ::filterUrl
        Log.i(TAG, "WebView URL filter installed")
    }
}
