package com.faselhd

import android.util.Log
import android.net.Uri
import android.webkit.CookieManager
import com.lagradost.cloudstream3.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.Coroutines
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

import com.faselhd.utils.GlobalHeaderStore
import com.faselhd.utils.VideoSniffer
import com.faselhd.utils.PluginContext
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.extractorApis
import com.lagradost.cloudstream3.utils.loadExtractor

class FaselHD : MainAPI() {
    override var lang = "ar"
    override var requiresVideoSniffing = false // Use extractor only
    override var mainUrl = "https://faselhds.biz"
    override var name = "FaselHD"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie, TvType.AsianDrama, TvType.Anime)
    override var usesWebView = true

    companion object {
        private const val TAG = "FaselHD"
        private const val VERSION = "7.1" // Diagnostic for pattern discovery
        
        // Direct extraction patterns (EgyDead-style)
        private val DIRECT_LINK_PATTERNS = listOf(
            Regex("""file["']?\s*:\s*["']([^"']+\.m3u8[^"']*)["']"""),     // JWPlayer file:"..."
            Regex("""file["']?\s*:\s*["'](https?://[^"']+)["']"""),        // Generic file:"https://..."
            Regex("""sources\s*:\s*\[\s*\{\s*file\s*:\s*["']([^"']+)["']"""), // sources:[{file:"..."}]
            Regex("""source\s*:\s*["']([^"']+\.m3u8[^"']*)["']"""),         // source:"...m3u8..."
            Regex("""src\s*=\s*["']([^"']+\.m3u8[^"']*)["']"""),            // src="...m3u8..."
            Regex("""player\.setup\(\s*\{\s*.*?file\s*:\s*["']([^"']+)["']""", RegexOption.DOT_MATCHES_ALL), // player.setup({...file:"..."})
        )
    }

    init {
        Log.e(TAG, "!!!!!!!! FaselHD Provider Initialized - Version: $VERSION !!!!!!!!")
        try {
            PluginContext.context?.let { GlobalHeaderStore.initUserAgent(it) }
        } catch(e: Exception) {}
    }

    val posterHeaders: Map<String, String>
        get() {
            val manager = CookieManager.getInstance()
            val ua = GlobalHeaderStore.unifiedUserAgent ?: "Mozilla/5.0"
            val cookies = manager.getCookie(mainUrl) ?: ""
            return mapOf("Cookie" to cookies, "User-Agent" to ua, "Referer" to "$mainUrl/")
        }
    
    private fun String.getIntFromText(): Int? {
        return Regex("""\d+""").find(this)?.groupValues?.firstOrNull()?.toIntOrNull()
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val url = select("div.postDiv a").attr("href").ifEmpty { return null }
        var posterUrl = select("div.postDiv a div img").attr("data-src")
        if (posterUrl.isEmpty()) posterUrl = select("div.postDiv a div img").attr("src")
        val title = select("div.postDiv a div img").attr("alt")
        return newMovieSearchResponse(
            title.replace("الموسم الأول|برنامج|فيلم|مترجم|اون لاين|مسلسل|مشاهدة|انمي|أنمي".toRegex(), "").trim(),
            url,
            if (title.contains("فيلم")) TvType.Movie else TvType.TvSeries
        ) {
            this.posterUrl = fixUrl(posterUrl)
            this.posterHeaders = this@FaselHD.posterHeaders
        }
    }

    override val mainPage = mainPageOf(
        "$mainUrl/all-movies/page/" to "جميع الافلام",
        "$mainUrl/movies_top_views/page/" to "الافلام الاعلي مشاهدة",
        "$mainUrl/dubbed-movies/page/" to "الأفلام المدبلجة",
        "$mainUrl/movies_top_imdb/page/" to "الافلام الاعلي تقييما IMDB",
        "$mainUrl/series/page/" to "مسلسلات",
        "$mainUrl/recent_series/page/" to "المضاف حديثا",
        "$mainUrl/anime/page/" to "الأنمي",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = app.get(request.data + page).document
        val list = doc.select("div[id=\"postList\"] div[class=\"col-xl-2 col-lg-2 col-md-3 col-sm-3\"]")
            .mapNotNull { it.toSearchResponse() }
        return newHomePageResponse(request.name, list)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val doc = app.get("$mainUrl/?s=${query.replace(" ", "+")}").document
        return doc.select("div[id=\"postList\"] div[class=\"col-xl-2 col-lg-2 col-md-3 col-sm-3\"]")
            .mapNotNull { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url).document
        val isMovie = doc.select("div.epAll").isEmpty()
        val title = doc.select("title").text().replace(" - فاصل إعلاني", "").trim()
        var posterUrl = doc.select("div.posterImg img").attr("data-src")
        if (posterUrl.isEmpty()) posterUrl = doc.select("div.posterImg img").attr("src")

        return if (isMovie) {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = fixUrl(posterUrl)
                this.posterHeaders = this@FaselHD.posterHeaders
            }
        } else {
            val episodes = doc.select("div.epAll a").map {
                newEpisode(it.attr("href")) {
                    this.name = it.text()
                    this.episode = it.text().getIntFromText()
                }
            }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = fixUrl(posterUrl)
                this.posterHeaders = this@FaselHD.posterHeaders
            }
        }
    }

    /**
     * EgyDead-Style Direct Extraction: Try to extract video URL directly from HTML
     * Returns the stream URL if found, null otherwise
     */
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

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        Log.d(TAG, "!!!!!!!! loadLinks Started (Version: $VERSION) - Data: $data !!!!!!!!")
        val doc = app.get(data).document
        var foundAny = false
        
        // 1. Extract Watch Servers (Tabs) - EgyDead uses similar: ul.serversList > li
        val servers = doc.select(".signleWatch li")
        Log.d(TAG, "Found ${servers.size} servers via .signleWatch li")
        
        for (tab in servers) {
            val serverName = tab.text().trim()
            val onclick = tab.attr("onclick")
            if (onclick.contains("player_iframe")) {
                val serverUrl = fixUrl(onclick.replace("player_iframe.location.href =", "")
                    .replace("'", "").replace(";", "").trim())
                
                if (serverUrl.startsWith("http")) {
                    Log.d(TAG, "Processing Server: $serverName -> $serverUrl")
                    
                    // EgyDead-Style: Fetch HTML and try DIRECT extraction first
                    try {
                        val playerHtml = app.get(serverUrl, referer = data).text
                        Log.d(TAG, "Fetched ${playerHtml.length} bytes for $serverName")
                        
                        // DEBUG: Log relevant snippets to find the pattern
                        val fileMatches = Regex("""file["']?\s*[:=]""").findAll(playerHtml).take(3).toList()
                        fileMatches.forEach { Log.d(TAG, "📋 Found 'file' at: ${playerHtml.substring(maxOf(0, it.range.first - 10), minOf(playerHtml.length, it.range.last + 100))}") }
                        
                        val sourceMatches = Regex("""source["']?\s*[:=]""").findAll(playerHtml).take(3).toList()
                        sourceMatches.forEach { Log.d(TAG, "📋 Found 'source' at: ${playerHtml.substring(maxOf(0, it.range.first - 10), minOf(playerHtml.length, it.range.last + 100))}") }
                        
                        val setupMatches = Regex("""setup\s*\(""").findAll(playerHtml).take(2).toList()
                        setupMatches.forEach { Log.d(TAG, "📋 Found 'setup' at: ${playerHtml.substring(maxOf(0, it.range.first - 10), minOf(playerHtml.length, it.range.last + 150))}") }
                        
                        val directUrl = tryDirectExtraction(playerHtml)
                        if (directUrl != null) {
                            Log.d(TAG, "✅ DIRECT extraction SUCCESS for $serverName: $directUrl")
                            val linkType = if (directUrl.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                            callback.invoke(
                                ExtractorLink(
                                    source = serverName,
                                    name = serverName,
                                    url = directUrl,
                                    referer = serverUrl,
                                    quality = Qualities.Unknown.value,
                                    type = linkType
                                )
                            )
                            foundAny = true
                            continue // Direct link found, skip loadExtractor
                        } else {
                            Log.d(TAG, "⚠️ Direct extraction failed for $serverName, trying loadExtractor...")
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error fetching player HTML for $serverName: ${e.message}")
                    }

                    // Fallback to loadExtractor (EgyDead also does this)
                    loadExtractor(serverUrl, data, subtitleCallback) { link ->
                        Log.d(TAG, "✅ loadExtractor SUCCESS for $serverName: ${link.url}")
                        callback.invoke(
                            ExtractorLink(
                                source = serverName,
                                name = link.name,
                                url = link.url,
                                referer = link.referer,
                                quality = link.quality,
                                type = link.type,
                                headers = link.headers
                            )
                        )
                        foundAny = true
                    }
                }
            }
        }

        // 2. Extract Quality Buttons (EgyDead uses: .donwload-servers-list > li)
        val qualities = doc.select("div.quality_change button")
        Log.d(TAG, "Found ${qualities.size} quality buttons")
        
        for (btn in qualities) {
            val qualityLabel = btn.text().trim()
            val directUrl = fixUrl(btn.attr("data-url").ifEmpty { btn.attr("data-href") })

            if (directUrl.startsWith("http")) {
                Log.d(TAG, "Processing Quality: $qualityLabel -> $directUrl")
                
                // Try direct extraction on quality URLs too
                try {
                    val playerHtml = app.get(directUrl, referer = data).text
                    val extractedUrl = tryDirectExtraction(playerHtml)
                    if (extractedUrl != null) {
                        Log.d(TAG, "✅ DIRECT extraction for quality $qualityLabel: $extractedUrl")
                        val linkType = if (extractedUrl.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                        callback.invoke(
                            ExtractorLink(
                                source = qualityLabel,
                                name = qualityLabel,
                                url = extractedUrl,
                                referer = directUrl,
                                quality = Qualities.Unknown.value,
                                type = linkType
                            )
                        )
                        foundAny = true
                        continue
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error direct extraction for quality $qualityLabel: ${e.message}")
                }

                loadExtractor(directUrl, data, subtitleCallback) { link ->
                    callback.invoke(
                        ExtractorLink(
                            source = qualityLabel,
                            name = link.name,
                            url = link.url,
                            referer = link.referer,
                            quality = link.quality,
                            type = link.type,
                            headers = link.headers
                        )
                    )
                    foundAny = true
                }
            }
        }

        // 3. Fallback to main iframe (if nothing else found)
        if (!foundAny) {
            val iframeSrc = fixUrl(doc.select("iframe[name=\"player_iframe\"]").attr("src"))
            if (iframeSrc.isNotEmpty()) {
                Log.d(TAG, "Fallback to main player_iframe: $iframeSrc")
                
                try {
                    val iframeHtml = app.get(iframeSrc, referer = data).text
                    val directUrl = tryDirectExtraction(iframeHtml)
                    if (directUrl != null) {
                        Log.d(TAG, "✅ DIRECT extraction from iframe: $directUrl")
                        val linkType = if (directUrl.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                        callback.invoke(
                            ExtractorLink(
                                source = "Main Server",
                                name = "Main Server",
                                url = directUrl,
                                referer = iframeSrc,
                                quality = Qualities.Unknown.value,
                                type = linkType
                            )
                        )
                        foundAny = true
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error with iframe direct extraction: ${e.message}")
                }
                
                if (!foundAny) {
                    loadExtractor(iframeSrc, data, subtitleCallback) { link ->
                        callback.invoke(
                            ExtractorLink(
                                source = "Main Server",
                                name = link.name,
                                url = link.url,
                                referer = link.referer,
                                quality = link.quality,
                                type = link.type,
                                headers = link.headers
                            )
                        )
                    }
                }
            }
        }

        Log.d(TAG, "!!!!!!!! loadLinks Finished - Found: $foundAny !!!!!!!!")
        return true
    }
}

open class FaselHDPlayer : ExtractorApi() {
    override var name = "FaselHDPlayer"
    override var mainUrl = "https://faselhds.biz"
    override val requiresReferer = true

    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink> {
        Log.d("FaselHD", "FaselHDPlayer.getUrl: $url")
        val unifiedUA = GlobalHeaderStore.unifiedUserAgent ?: "Mozilla/5.0"
        
        val result = WebViewResolver(
            Regex("""master\.m3u8|\.mp4|\.mpd|/hls/|/dash/|vidhide|filelions|doodstream|dood\.|streamwish|wishstream|fviplions|vidguard"""),
            userAgent = unifiedUA,
            useOkhttp = false
        ).resolveUsingWebView(
            com.lagradost.nicehttp.requestCreator("GET", url, headers = mapOf("User-Agent" to unifiedUA), referer = referer)
        ).first

        val resolvedUrl = result?.url.toString()
        if (resolvedUrl.isBlank() || resolvedUrl == "null" || resolvedUrl == url) return emptyList()

        if (resolvedUrl.contains(".m3u8") || resolvedUrl.contains(".mp4")) {
            val headersMap = result?.headers?.toMultimap()?.mapValues { it.value.first() } ?: emptyMap()
            return M3u8Helper.generateM3u8(source = name, streamUrl = resolvedUrl, referer = url, headers = headersMap)
        }

        return listOf(newExtractorLink(name, name, resolvedUrl, ExtractorLinkType.VIDEO) { this.referer = url })
    }
}

fun registerFaselHDPlayer() {
    synchronized(extractorApis) {
        if (extractorApis.none { it is FaselHDPlayer }) {
            extractorApis.add(0, FaselHDPlayer())
        }
    }
}
