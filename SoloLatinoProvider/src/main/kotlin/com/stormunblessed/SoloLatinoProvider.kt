package com.stormunblessed

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Element
import org.jsoup.select.Elements
import java.net.URLDecoder
import android.util.Log


class SoloLatinoProvider : MainAPI() {
    override var mainUrl = "https://sololatino.net"
    override var name = "SoloLatino"
    override var lang = "mx"
    override val hasMainPage = true
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.Cartoon,
    )

    private val browserUserAgent =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val browserHeaders = mapOf(
        "User-Agent" to browserUserAgent,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "es-419,es;q=0.9,en;q=0.8",
        "Referer" to "$mainUrl/",
        "Upgrade-Insecure-Requests" to "1",
        "Sec-Ch-Ua" to "\"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"",
        "Sec-Ch-Ua-Mobile" to "?1",
        "Sec-Ch-Ua-Platform" to "\"Android\"",
        "Sec-Fetch-Dest" to "document",
        "Sec-Fetch-Mode" to "navigate",
        "Sec-Fetch-Site" to "same-origin",
        "Sec-Fetch-User" to "?1",
    )

    override val mainPage = mainPageOf(
        "peliculas" to "Peliculas",
        "series" to "Series",
        "animes" to "Animes",
        "peliculas?genero=animacion&sort=popular" to "Cartoons",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val separator = if (request.data.contains("?")) "&" else "?"
        val url = "$mainUrl/${request.data}${separator}page=$page"
        val res = app.get(url, headers = browserHeaders)
        val document = res.document
        val rawCards = document.select("div.card")
        Log.d("SoloLatino", "MAIN code=${res.code} url=$url | title=${document.title()} | rawCards=${rawCards.size}")

        val home = rawCards.mapNotNull { it.toSearchResult() }
        Log.d(
            "SoloLatino",
            "MAIN mapped=${home.size} | sample=${home.firstOrNull()?.name} -> ${home.firstOrNull()?.url}"
        )
        val hasNext = document.selectFirst("a[href*='page=']:contains(›)") != null
        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = home,
                isHorizontalImages = false
            ),
            hasNext = hasNext
        )
    }

    /** Clean whitespace and malformed characters from href attributes the site emits. */
    private fun String?.cleanHref(): String? =
        this?.trim()?.replace(" ", "%20")?.takeIf { it.isNotBlank() }

    private fun Element.toSearchResult(): SearchResponse? {
        val rawHref = this.selectFirst("a[href]")?.attr("href")?.cleanHref() ?: return null
        val link = fixUrlNull(rawHref) ?: return null
        if (link == mainUrl || link == "$mainUrl/" || rawHref == "#") return null

        val imgEl = this.selectFirst("img.card__poster") ?: this.selectFirst("img")
        val title = this.selectFirst("div.card__info p.card__title")?.text()?.takeIf { it.isNotBlank() }
            ?: this.selectFirst(".card__title")?.text()?.takeIf { it.isNotBlank() }
            ?: imgEl?.attr("alt")?.takeIf { it.isNotBlank() }
            ?: return null

        val img = fixUrlNull(
            imgEl?.attr("src")?.takeIf { it.isNotBlank() }
                ?: imgEl?.attr("data-src")?.takeIf { it.isNotBlank() }
        )
        val type = if (link.contains("/pelicula/")) TvType.Movie else TvType.TvSeries
        return newMovieSearchResponse(title, link, type) {
            this.posterUrl = img
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = java.net.URLEncoder.encode(query, "UTF-8")
        val url = "$mainUrl/buscar?q=$encoded"
        val res = app.get(url, headers = browserHeaders)
        val document = res.document
        val rawCards = document.select("div.card")
        Log.d("SoloLatino", "SEARCH code=${res.code} url=$url | title=${document.title()} | rawCards=${rawCards.size}")

        val results = rawCards.mapNotNull { it.toSearchResult() }
        Log.d(
            "SoloLatino",
            "SEARCH mapped=${results.size} | sample=${results.firstOrNull()?.name} -> ${results.firstOrNull()?.url}"
        )
        return results
    }

    class MainTemporada(elements: Map<String, List<MainTemporadaElement>>) :
        HashMap<String, List<MainTemporadaElement>>(elements)

    data class MainTemporadaElement(
        val title: String? = null,
        val image: String? = null,
        val season: Int? = null,
        val episode: Int? = null
    )

    override suspend fun load(url: String): LoadResponse? {
        val doc = app.get(url, headers = browserHeaders).document
        android.util.Log.d("SoloLatino", "URL=$url | title=${doc.title()} | cards=${doc.select("div.card").size}")
        val tvType = if (url.contains("/pelicula/")) TvType.Movie else TvType.TvSeries

        val posterEl = doc.selectFirst(".w-44")
        val title = posterEl?.attr("alt")?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
        if (title == null) {
            Log.e("SoloLatino", "load: sin título. url=$url title=${doc.title()} html=${doc.html().take(800)}")
            return null
        }

        val poster = posterEl?.attr("src")?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")
        val backimage = doc.selectFirst(".detail-hero__bg")?.attr("style")
            ?.substringAfter("url('", "")
            ?.substringBefore("')")
            ?.takeIf { it.isNotBlank() }
        val description = doc.selectFirst("p.text-sm.leading-relaxed.max-w-2xl")?.text()
            ?: doc.selectFirst("meta[property=og:description]")?.attr("content")
        val year = doc.selectFirst("div.flex.flex-wrap.items-center.text-sm span")?.text()?.toIntOrNull()
        val tags = doc.select("div.flex-1.min-w-0 a[href*=/genero/]").map { it.text() }
        val recommendations = doc.select("div[id*=scroll-related] div.card").mapNotNull { it.toSearchResult() }
        val episodes = doc.select("div[data-season-panel]").flatMap { panel ->
            val season = panel.attr("data-season-panel").toIntOrNull()
            panel.select("a.ep-item").mapIndexed { idx, ep ->
                val epUrl = ep.attr("href").cleanHref() ?: ""
                val epTitle = ep.selectFirst("p.text-sm.font-semibold.text-white.leading-tight")?.text()
                val img = ep.selectFirst("img.ep-thumb")?.attr("src")
                newEpisode(epUrl) {
                    this.name = epTitle
                    this.season = season
                    this.episode = idx + 1
                    this.posterUrl = img
                }
            }
        }

        return when (tvType) {
            TvType.TvSeries -> newTvSeriesLoadResponse(title, url, tvType, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backimage ?: poster
                this.plot = description
                this.tags = tags
                this.year = year
                this.recommendations = recommendations
            }

            TvType.Movie -> newMovieLoadResponse(title, url, tvType, url) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backimage ?: poster
                this.plot = description
                this.tags = tags
                this.year = year
                this.recommendations = recommendations
            }

            else -> null
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val docRes = app.get(data, headers = browserHeaders)
        val doc = docRes.document
        Log.d(
            "SoloLatino",
            "LINKS doc code=${docRes.code} url=$data | title=${doc.title()} | langGroups=${doc.select("div[data-lang-group]").size} | serverBtns=${doc.select("button.server-btn").size}"
        )

        val langGroups: List<Pair<String, Elements>> = doc.select("div[data-lang-group]")
            .mapNotNull { group ->
                val buttons = group.select("button.server-btn")
                if (buttons.isEmpty()) null else group.attr("data-lang-group") to buttons
            }
            .takeIf { it.isNotEmpty() }
            ?: listOf(lang to doc.select("button.server-btn"))

        val totalButtons = langGroups.sumOf { it.second.size }
        if (totalButtons == 0) {
            Log.d(
                "SoloLatino",
                "LINKS NO BUTTONS | iframes=${doc.select("iframe").map { it.attr("src") }} | dataAttrs=${doc.select("[data-player-token],[data-resolved-url],[data-url],[data-embed]").size}"
            )
            return false
        }

        val firstBtn = langGroups.firstOrNull()?.second?.firstOrNull()
        Log.d("SoloLatino", "LINKS sampleBtn=${firstBtn?.outerHtml()?.take(400)}")

        val csrfMeta = doc.selectFirst("meta[name=csrf-token]")?.attr("content")?.takeIf { it.isNotBlank() }
        val csrfCookies = runCatching {
            val res = app.get(
                "$mainUrl/sanctum/csrf-cookie",
                headers = browserHeaders,
                cookies = docRes.cookies
            )
            Log.d("SoloLatino", "LINKS csrf code=${res.code} keys=${res.cookies.keys}")
            res.cookies
        }.onFailure {
            Log.e("SoloLatino", "LINKS csrf err: ${it.javaClass.simpleName}: ${it.message}")
        }.getOrDefault(emptyMap())

        val allCookies = docRes.cookies + csrfCookies
        val xsrfToken = allCookies["XSRF-TOKEN"]?.let { raw ->
            try {
                URLDecoder.decode(raw, "UTF-8")
            } catch (_: Exception) {
                raw
            }
        }.orEmpty()

        val postHeaders = browserHeaders.toMutableMap().apply {
            remove("Upgrade-Insecure-Requests")
            remove("Sec-Fetch-User")
            put("Content-Type", "application/json")
            put("Accept", "application/json")
            put("X-Requested-With", "XMLHttpRequest")
            put("Origin", mainUrl)
            put("Referer", data)
            put("Sec-Fetch-Dest", "empty")
            put("Sec-Fetch-Mode", "cors")
            put("Sec-Fetch-Site", "same-origin")
            if (xsrfToken.isNotBlank()) put("X-XSRF-TOKEN", xsrfToken)
            if (!csrfMeta.isNullOrBlank()) put("X-CSRF-TOKEN", csrfMeta)
        }

        val emitted = java.util.concurrent.atomic.AtomicInteger(0)
        val trackedCallback: (ExtractorLink) -> Unit = { link ->
            emitted.incrementAndGet()
            Log.d("SoloLatino", "LINKS FOUND src=${link.source} name=${link.name} url=${link.url}")
            callback.invoke(link)
        }

        langGroups.forEach { (groupLang, buttons) ->
            buttons.amap { btn ->
                runCatching {
                    val serverName = btn.text().trim()
                    val directUrl = btn.attr("data-resolved-url").takeIf { it.isNotBlank() }
                    val directType = btn.attr("data-resolved-type").takeIf { it.isNotBlank() }

                    val resolvedUrl: String
                    val resolvedType: String

                    if (directUrl != null) {
                        resolvedUrl = when {
                            directUrl.startsWith("//") -> "https:$directUrl"
                            directUrl.startsWith("/") -> "$mainUrl$directUrl"
                            else -> directUrl
                        }
                        resolvedType = directType ?: "iframe"
                    } else {
                        val token = btn.attr("data-player-token")
                        if (token.isBlank()) {
                            Log.d("SoloLatino", "LINKS skip btn='$serverName': sin url ni token")
                            return@runCatching
                        }
                        val postRes = app.post(
                            "$mainUrl/api/player-url",
                            headers = postHeaders,
                            cookies = allCookies,
                            json = mapOf("t" to token)
                        )
                        Log.d(
                            "SoloLatino",
                            "LINKS post code=${postRes.code} btn='$serverName' body=${postRes.text.take(400)}"
                        )
                        val response = postRes.parsedSafe<PlayerResponse>() ?: return@runCatching
                        resolvedUrl = when {
                            response.url.startsWith("//") -> "https:${response.url}"
                            response.url.startsWith("/") -> "$mainUrl${response.url}"
                            response.url.startsWith("http") -> response.url
                            else -> return@runCatching
                        }
                        resolvedType = response.type
                    }

                    Log.d("SoloLatino", "LINKS resolved lang=$groupLang btn='$serverName' type=$resolvedType url=$resolvedUrl")

                    val embedHeaders = mapOf(
                        "User-Agent" to browserUserAgent,
                        "Referer" to "$mainUrl/",
                    )

                    when {
                        resolvedType == "mp4" -> trackedCallback.invoke(
                            newExtractorLink(
                                normalizeSourceServer(serverName),
                                standardSourceName(groupLang, serverName),
                                resolvedUrl
                            )
                        )
                        resolvedUrl.startsWith("https://embed69.org/") -> {
                            Embed69Extractor.load(resolvedUrl, data, subtitleCallback, trackedCallback)
                        }
                        resolvedUrl.startsWith("https://player.pelisserieshoy.com/") -> {
                            PelisserieshoyExtractor.load(resolvedUrl, subtitleCallback, trackedCallback)
                        }
                        resolvedUrl.startsWith("https://xupalace.org/video") -> {
                            val html = app.get(resolvedUrl, headers = embedHeaders).document.html()
                            val regex = """(go_to_player|go_to_playerVast)\('(.*?)'""".toRegex()
                            regex.findAll(html).map { it.groupValues[2] }.toList().amap {
                                loadSourceNameExtractor(groupLang, it, data, subtitleCallback, trackedCallback)
                            }
                        }
                        else -> {
                            val iframeSrc = app.get(resolvedUrl, headers = embedHeaders)
                                .document.selectFirst("iframe")?.attr("src")
                            Log.d("SoloLatino", "LINKS else iframe=$iframeSrc")
                            iframeSrc?.let {
                                loadSourceNameExtractor(groupLang, it, data, subtitleCallback, trackedCallback)
                            }
                        }
                    }
                }.onFailure {
                    Log.e("SoloLatino", "LINKS err btn='${btn.text()}': ${it.javaClass.simpleName}: ${it.message}")
                }
            }
        }

        Log.d("SoloLatino", "LINKS DONE emitted=${emitted.get()}")
        return emitted.get() > 0
    }
}

data class PlayerResponse(
    val url: String = "",
    val type: String = "",
)