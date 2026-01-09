package com.lagradost.cloudstream3.movieproviders

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType

import com.lagradost.nicehttp.requestCreator
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.extractors.FaselHDLazyInterceptor
import com.lagradost.cloudstream3.ui.player.source_priority.QualityDataHelper
import org.jsoup.nodes.Element
import okhttp3.Interceptor

import android.util.Log

class FaselHD : MainAPI() {
    companion object {
        const val TAG = "FaselHD_Extract"
        
        // Direct extraction patterns (copied from test file)
        private val DIRECT_LINK_PATTERNS = listOf(
            Regex("""file["']?\s*:\s*["']([^"']+\.m3u8[^"']*)["']"""),     // JWPlayer file:"..."
            Regex("""file["']?\s*:\s*["'](https?://[^"']+)["']"""),        // Generic file:"https://..."
            Regex("""sources\s*:\s*\[\s*\{\s*file\s*:\s*["']([^"']+)["']"""), // sources:[{file:"..."}]
            Regex("""source\s*:\s*["']([^"']+\.m3u8[^"']*)["']"""),         // source:"...m3u8..."
            Regex("""src\s*=\s*["']([^"']+\.m3u8[^"']*)["']"""),            // src="...m3u8..."
            Regex("""player\.setup\(\s*\{\s*.*?file\s*:\s*["']([^"']+)["']""", RegexOption.DOT_MATCHES_ALL), // player.setup({...file:"..."})
        )
    }

    override var lang = "ar"
    override var mainUrl = "https://www.faselhds.biz"
    private val alternativeUrl = "https://faselhds.biz"
    override var name = "FaselHD"
    override val usesWebView = false
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie, TvType.AsianDrama, TvType.Anime)
    private val cfKiller = CloudflareKiller()

    private fun String.getIntFromText(): Int? {
        return Regex("""\d+""").find(this)?.groupValues?.firstOrNull()?.toIntOrNull()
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

    private fun Element.toSearchResponse(): SearchResponse? {
        val url = select("div.postDiv a").attr("href") ?: return null
        val posterUrl = select("div.postDiv a div img").attr("data-src").ifEmpty {
            select("div.postDiv a div img").attr("src")
        }
        val title = select("div.postDiv a div img").attr("alt")
        val quality = select(".quality").first()?.text()?.replace("1080p |-".toRegex(), "")
        val type = if (title.contains("فيلم")) TvType.Movie else TvType.TvSeries
        val cleanTitle = title.replace("الموسم الأول|برنامج|فيلم|مترجم|اون لاين|مسلسل|مشاهدة|انمي|أنمي".toRegex(), "")

        return if (type == TvType.TvSeries) {
            newTvSeriesSearchResponse(cleanTitle, url, type) {
                this.posterUrl = posterUrl
                this.quality = getQualityFromString(quality)
                this.posterHeaders = cfKiller.getCookieHeaders(alternativeUrl).toMap()
            }
        } else {
            newMovieSearchResponse(cleanTitle, url, type) {
                this.posterUrl = posterUrl
                this.quality = getQualityFromString(quality)
                this.posterHeaders = cfKiller.getCookieHeaders(alternativeUrl).toMap()
            }
        }
    }
    override val mainPage = mainPageOf(
            "$mainUrl/all-movies/page/" to "جميع الافلام",
            // "$mainUrl/movies_top_views/page/" to "الافلام الاعلي مشاهدة",
            // "$mainUrl/dubbed-movies/page/" to "الأفلام المدبلجة",
            // "$mainUrl/movies_top_imdb/page/" to "الافلام الاعلي تقييما IMDB",
            // "$mainUrl/series/page/" to "مسلسلات",
            // "$mainUrl/recent_series/page/" to "المضاف حديثا",
            // "$mainUrl/anime/page/" to "الأنمي",
        )

    override suspend fun getMainPage(page: Int, request : MainPageRequest): HomePageResponse? {
        val systemUA = WebViewResolver.getWebViewUserAgent() ?: USER_AGENT
        val headers = mapOf("User-Agent" to systemUA)
        var doc = app.get(request.data + page, headers = headers).document
        if(doc.select("title").text() == "Just a moment...") {
            doc = app.get(request.data.replace(mainUrl, alternativeUrl) + page, interceptor = cfKiller, headers = headers, timeout = 120).document
        }
        val list = doc.select("div[id=\"postList\"] div[class=\"col-xl-2 col-lg-2 col-md-3 col-sm-3\"]")
            .mapNotNull { element ->
                element.toSearchResponse()
            }
        return newHomePageResponse(request.name, list)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.replace(" ","+")
        val systemUA = WebViewResolver.getWebViewUserAgent() ?: USER_AGENT
        val headers = mapOf("User-Agent" to systemUA)
        var d = app.get("$mainUrl/?s=$q", headers = headers).document
        if(d.select("title").text() == "Just a moment...") {
            d = app.get("$alternativeUrl/?s=$q", interceptor = cfKiller, headers = headers, timeout = 120).document
        }
        return d.select("div[id=\"postList\"] div[class=\"col-xl-2 col-lg-2 col-md-3 col-sm-3\"]")
            .mapNotNull {
                it.toSearchResponse()
            }
    }


    override suspend fun load(url: String): LoadResponse? {
        val systemUA = WebViewResolver.getWebViewUserAgent() ?: USER_AGENT
        val headers = mapOf("User-Agent" to systemUA)
        var doc = app.get(url, headers = headers).document
        if(doc.select("title").text() == "Just a moment...") {
            doc = app.get(url, interceptor = cfKiller, headers = headers, timeout = 120).document
        }
        val isMovie = doc.select("div.epAll").isEmpty()
        val posterUrl = doc.select("div.posterImg img").attr("src")
            .ifEmpty { doc.select("div.seasonDiv.active img").attr("data-src") }

        val year = doc.select("div[id=\"singleList\"] div[class=\"col-xl-6 col-lg-6 col-md-6 col-sm-6\"]").firstOrNull {
            it.text().contains("سنة|موعد".toRegex())
        }?.text()?.getIntFromText()

        val title =
            doc.select("title").text().replace(" - فاصل إعلاني", "")
            .replace("الموسم الأول|برنامج|فيلم|مترجم|اون لاين|مسلسل|مشاهدة|انمي|أنمي|$year".toRegex(),"")
        // A bit iffy to parse twice like this, but it'll do.
        val duration = doc.select("div[id=\"singleList\"] div[class=\"col-xl-6 col-lg-6 col-md-6 col-sm-6\"]").firstOrNull {
            it.text().contains("مدة|توقيت".toRegex())
        }?.text()?.getIntFromText()

        val tags = doc.select("div[id=\"singleList\"] div[class=\"col-xl-6 col-lg-6 col-md-6 col-sm-6\"]:contains(تصنيف الفيلم) a").map {
            it.text()
        }
        val recommendations = doc.select("div#postList div.postDiv").mapNotNull {
            it.toSearchResponse()
        }
        val synopsis = doc.select("div.singleDesc p").text()
        return if (isMovie) {
            newMovieLoadResponse(
                title,
                url,
                TvType.Movie,
                url
            ) {
                this.posterUrl = posterUrl
                this.year = year
                this.plot = synopsis
                this.duration = duration
                this.tags = tags
                this.recommendations = recommendations
                this.posterHeaders = cfKiller.getCookieHeaders(alternativeUrl).toMap()
            }
        } else {
            val episodes = ArrayList<Episode>()
            doc.select("div.epAll a").map {
                episodes.add(
                    newEpisode(it.attr("href")) {
                        this.name = it.text()
                        this.season = doc.select("div.seasonDiv.active div.title").text().getIntFromText() ?: 1
                        this.episode = it.text().getIntFromText()
                    }
                )
            }
            doc.select("div[id=\"seasonList\"] div[class=\"col-xl-2 col-lg-3 col-md-6\"] div.seasonDiv")
                .not(".active").amap { it ->
					val id = it.attr("onclick").replace(".*\\/\\?p=|'".toRegex(), "")
                    var s = app.get("$mainUrl/?p="+id, headers = headers).document
                    if(s.select("title").text() == "Just a moment...") {
                        s = app.get("$alternativeUrl/?p="+id, interceptor = cfKiller, headers = headers).document
                    }
                    s.select("div.epAll a").map {
                        episodes.add(
                            newEpisode(it.attr("href")) {
                                this.name = it.text()
                                this.season = s.select("div.seasonDiv.active div.title").text().getIntFromText()
                                this.episode = it.text().getIntFromText()
                            }
                        )
                    }
                }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes.distinct().sortedBy { it.episode ?: 0 }) {
                this.duration = duration
                this.posterUrl = posterUrl
                this.year = year
                this.plot = synopsis
                this.tags = tags
                this.recommendations = recommendations
                this.posterHeaders = cfKiller.getCookieHeaders(alternativeUrl).toMap()
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val systemUA = WebViewResolver.getWebViewUserAgent() ?: USER_AGENT
        val headers = mapOf("User-Agent" to systemUA)
        
        var doc = app.get(data, headers = headers).document
        if(doc.select("title").text() == "Just a moment...") {
            doc = app.get(data, interceptor = cfKiller, headers = headers).document
        }


        val servers = mutableListOf<Triple<String, String, String>>() // Name, URL, Referer

        // Add download link as a separate option
        val downloadUrl = doc.select(".downloadLinks a").attr("href").ifEmpty {
            doc.select(".download-link a").attr("href")
        }

        // 1. Extract Watch Servers (Tabs) - Following Reference Exactly
        doc.select(".signleWatch li").forEach { tab ->
            val serverName = tab.text().trim()
            val onclick = tab.attr("onclick")
            if (onclick.contains("player_iframe")) {
                val serverUrl = fixUrl(onclick.replace("player_iframe.location.href =", "")
                    .replace("'", "").replace(";", "").trim())
                if (serverUrl.startsWith("http")) {
                    servers.add(Triple(serverName, serverUrl, data))
                }
            }
        }

        // 2. Extract Quality Buttons
        doc.select("div.quality_change button").forEach { btn ->
            val qualityLabel = btn.text().trim()
            val directUrl = fixUrl(btn.attr("data-url").ifEmpty { btn.attr("data-href") })
            if (directUrl.startsWith("http")) {
                servers.add(Triple(qualityLabel, directUrl, data))
            }
        }

        // 3. Main Iframe Fallback
        doc.select("iframe[name=\"player_iframe\"]").attr("src").takeIf { it.isNotBlank() }?.let {
            val finalUrl = fixUrl(it)
            if (!finalUrl.contains("t7meel.site")) {
                servers.add(Triple("Main Server", finalUrl, data))
            }
        }

        val filteredServers = servers.distinctBy { it.second }

        // Force auto-play by setting priority for each discovered server name
        try {
            filteredServers.forEach { (name, _, _) ->
                for (profileId in 1..10) {
                     QualityDataHelper.setSourcePriority(profileId, name, 10)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to force source priority: ${e.message}")
        }
        
        Log.i(TAG, "Returning ${filteredServers.size} lazy servers")

        for (serverData in filteredServers) {
            val (serverName, url, referer) = serverData
            val quality = getQualityFromName(serverName)
            
            // Create a lazy URL that will be resolved JIT in getVideoInterceptor
            val lazyUrl = FaselHDLazyInterceptor.createLazyUrl(serverName, url, referer)
            
            callback.invoke(
                newExtractorLink(
                    source = this@FaselHD.name,
                    name = serverName,
                    url = lazyUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = referer
                    this.quality = quality
                }
            )
        }

        if (downloadUrl.isNotBlank()) {
            // Solve Cloudflare for the download page first
            app.get(downloadUrl, interceptor = cfKiller, referer = data)
            val player = app.post(downloadUrl, interceptor = cfKiller, referer = data, timeout = 120).document
            val finalUrl = player.select("div.dl-link a").attr("href")
            if (finalUrl.isNotBlank()) {
                callback.invoke(
                    newExtractorLink(
                        this.name,
                        "$this.name Download Source",
                        finalUrl,
                    ) {
                        this.referer = data
                        this.quality = Qualities.Unknown.value
                    }
                )
            }
        }
        return true
    }

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor? {
        Log.i(TAG, "getVideoInterceptor: name=${extractorLink.name}, url=${extractorLink.url}")
        return FaselHDLazyInterceptor
    }
}
