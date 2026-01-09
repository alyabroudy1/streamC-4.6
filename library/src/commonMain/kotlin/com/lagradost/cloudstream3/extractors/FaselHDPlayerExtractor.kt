package com.lagradost.cloudstream3.extractors

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.requestCreator
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.mvvm.logError

/**
 * Extractor for FaselHD's internal video player pages.
 * Handles URLs like: faselhds.biz/video_player?player_token=...
 */
open class FaselHDPlayerExtractor : ExtractorApi() {
    override val name = "FaselHD Player"
    override val mainUrl = "https://www.faselhds.biz/video_player"
    override val requiresReferer = true

    companion object {
        // Regex patterns for direct extraction
        private val DIRECT_LINK_PATTERNS = listOf(
            Regex("""file["']?\s*:\s*["']([^"']+\.m3u8[^"']*)["']"""),     // JWPlayer file:"..."
            Regex("""file["']?\s*:\s*["'](https?://[^"']+)["']"""),        // Generic file:"https://..."
            Regex("""sources\s*:\s*\[\s*\{\s*file\s*:\s*["']([^"']+)["']"""), // sources:[{file:"..."}]
            Regex("""source\s*:\s*["']([^"']+\.m3u8[^"']*)["']"""),         // source:"...m3u8..."
            Regex("""src\s*=\s*["']([^"']+\.m3u8[^"']*)["']"""),            // src="...m3u8..."
            Regex("""player\.setup\(\s*\{\s*.*?file\s*:\s*["']([^"']+)["']""", RegexOption.DOT_MATCHES_ALL), // player.setup({...file:"..."})
        )
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val systemUA = WebViewResolver.getWebViewUserAgent() ?: USER_AGENT
        val headers = mapOf(
            "User-Agent" to systemUA,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9",
        )

        // 1. Try direct HTML extraction first (Fastest)
        try {
            val response = app.get(url, headers = headers, referer = referer)
            val html = response.text
            
            if (!response.document.select("title").text().contains("Just a moment", ignoreCase = true)) {
                val directUrl = tryDirectExtraction(html)
                if (directUrl != null) {
                    if (directUrl.contains(".m3u8")) {
                        for (link in M3u8Helper.generateM3u8(name, directUrl, referer = url)) {
                            if (link.url.contains("master.m3u8")) {
                                callback.invoke(newExtractorLink(link.source, "Auto", link.url, link.type) {
                                    this.referer = link.referer
                                    this.headers = link.headers
                                    this.quality = link.quality
                                    this.extractorData = link.extractorData
                                })
                            } else {
                                callback.invoke(link)
                            }
                        }
                    } else {
                        callback.invoke(newExtractorLink(name, name, directUrl, ExtractorLinkType.VIDEO) { this.referer = url })
                    }
                    return
                }
            }
        } catch (_: Exception) { }

        // 2. Headless Video Sniffing (Fallback)
        // This handles obfuscated players, Cloudflare challenges, and auto-starts the video to trigger network requests
        val broadRegex = Regex("""(?i)^(?!.*(jwpltx|ping\.gif))(?=.{50,}).*(\.m3u8|\.mp4|\.mpd|/hls/|/dash/|vidhide|filelions|doodstream|dood\.|streamwish|wishstream|fviplions|vidguard)""")
        
        val webView = WebViewResolver(
            interceptUrl = broadRegex,
            userAgent = null, // Use system UA for CF consistency
            useOkhttp = false,
            script = """
                javascript:(function() {
                    function checkVideo(src) {
                        if (!src || src.length < 50) return; 
                        if (src.includes("jwpltx") || src.includes("ping.gif")) return;
                        if (src.match(/\.(m3u8|mp4|mkv|webm|mpd)(\?|${'$'})/i)) {
                            window.android.returnStringResult(src);
                        }
                    }

                    function autoPlay() {
                        try {
                            if (typeof jwplayer !== 'undefined') {
                                var p = jwplayer();
                                if (p && p.play) { p.setMute(true); p.play(); }
                            }
                            var videos = document.getElementsByTagName('video');
                            for (var i = 0; i < videos.length; i++) {
                                videos[i].muted = true;
                                videos[i].play();
                                checkVideo(videos[i].src);
                            }
                        } catch(e) {}
                    }

                    function skipAds() {
                        try {
                            var btn = document.querySelector('.jw-skip, .skip-button, .skip-ad, [class*="skip"]');
                            if (btn) btn.click();
                        } catch(e) {}
                    }

                    autoPlay();
                    setInterval(function() { autoPlay(); skipAds(); }, 1000);
                })();
            """.trimIndent()
        ).resolveUsingWebView(
            requestCreator("GET", url, headers = headers, referer = referer)
        )

        webView.first?.url?.toString()?.let { resolvedUrl ->
            if (resolvedUrl.contains(".m3u8") || resolvedUrl.contains(".mp4")) {
                for (link in M3u8Helper.generateM3u8(name, resolvedUrl, referer = url)) {
                    if (link.url.contains("master.m3u8")) {
                        callback.invoke(newExtractorLink(link.source, "Auto", link.url, link.type) {
                            this.referer = link.referer
                            this.headers = link.headers
                            this.quality = link.quality
                            this.extractorData = link.extractorData
                        })
                    } else {
                        callback.invoke(link)
                    }
                }
            } else {
                callback.invoke(newExtractorLink(name, name, resolvedUrl, ExtractorLinkType.VIDEO) { this.referer = url })
            }
        }
    }

    private fun tryDirectExtraction(html: String): String? {
        for (pattern in DIRECT_LINK_PATTERNS) {
            val match = pattern.find(html)
            if (match != null) {
                val url = match.groupValues[1]
                if (url.isNotBlank() && (url.contains(".m3u8") || url.contains(".mp4") || url.startsWith("http"))) {
                    return url
                }
            }
        }
        return null
    }
    override fun canExtract(url: String): Boolean {
        return url.contains("video_player") && (url.contains("fasel") || url.contains("fsl"))
    }
}
