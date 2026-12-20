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

    private enum class SortOrder(val param: String) {
        POPULARIDAD("popularidad"),
        RECIENTES("recientes"), // Confirma en Brave si el sitio usa "recientes" o "reciente"
        NOTA("nota"),
        ANO_DESC("año-desc"),
        ANO_ASC("año-asc"),
        AZ("az");

        companion object {
            fun fromInput(raw: String): SortOrder? = when (raw.trim().lowercase()) {
                "popular", "popularidad" -> POPULARIDAD
                "reciente", "recientes" -> RECIENTES
                "nota" -> NOTA
                "año-desc", "ano-desc" -> ANO_DESC
                "año-asc", "ano-asc" -> ANO_ASC
                "az" -> AZ
                else -> null
            }
        }
    }

    private companion object {
        private fun enc(value: String): String =
            java.net.URLEncoder.encode(value, "UTF-8")

        /**
         * Construye la ruta relativa después de "$mainUrl/":
         * - Omite orden=popularidad cuando no hay otro filtro previo (evita 404).
         * - Codifica "ñ" en claves y valores (año -> a%C3%B1o).
         */
        private fun buildCatalogPath(
            path: String,
            genero: String? = null,
            year: Int? = null,
            minNota: Int? = null,
            orden: SortOrder? = null,
            includeZeroDefaultsWithSort: Boolean = true,
        ): String {
            val cleanPath = path.trim('/')
            val params = mutableListOf<String>()

            val hasGenero = !genero.isNullOrBlank()
            val hasYear = year != null && year > 0
            val hasNota = minNota != null && minNota in 1..9
            val hasAnyFilter = hasGenero || hasYear || hasNota

            if (!genero.isNullOrBlank()) params += "genero=${enc(genero)}"

            val includeZeros = orden != null && orden != SortOrder.POPULARIDAD && includeZeroDefaultsWithSort
            if (hasYear) {
                params += "${enc("año")}=$year"
            } else if (includeZeros) {
                params += "${enc("año")}=0"
            }

            if (hasNota) {
                params += "nota=$minNota"
            } else if (includeZeros) {
                params += "nota=0"
            }

            if (orden != null) {
                if (orden != SortOrder.POPULARIDAD || hasAnyFilter) {
                    params += "orden=${enc(orden.param)}"
                }
            }

            return if (params.isEmpty()) cleanPath else "$cleanPath?${params.joinToString("&")}"
        }
    }

    override val mainPage: List<MainPageData>
        get() = SoloLatinoSectionStore.getEnabledMainPage()

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val rawTarget = when {
            request.data.startsWith("http://", ignoreCase = true) ||
                request.data.startsWith("https://", ignoreCase = true) -> request.data
            else -> "$mainUrl/${request.data.trimStart('/')}"
        }
        val baseTarget = SoloLatinoSectionStore.applyFilters(rawTarget)
        val separator = if (baseTarget.contains("?")) "&" else "?"
        val url = "$baseTarget${separator}page=$page"
        val res = app.get(url, headers = browserHeaders)
        val document = res.document
        if (page == 1) {
            if (!SoloLatinoSectionStore.isInitialGenresSynced()) {
                SoloLatinoSectionStore.trySaveGenresFromDocument(document)
            }
            if (!SoloLatinoSectionStore.isInitialPlatformsSynced()) {
                SoloLatinoSectionStore.trySavePlatformsFromDocument(document)
            }
        }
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

    /**
     * Permite filtrar rápido desde el buscador usando "/" al inicio, sin afectar búsquedas normales.
     * Ejemplos:
     *   /peliculas año=2025 nota=8 orden=nota
     *   /red/netflix orden=recientes
     *   /genero/accion nota=7
     *   /peliculas orden=popularidad   -> omite orden=popularidad para no lanzar 404
     */
    private fun parseSearchFilterPath(raw: String): String? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("/")) return null
        val tokens = trimmed.removePrefix("/").split(Regex("\\s+")).filter { it.isNotBlank() }
        if (tokens.isEmpty()) return null

        val path = tokens.first()
        var genero: String? = null
        var year: Int? = null
        var minNota: Int? = null
        var orden: SortOrder? = null

        for (token in tokens.drop(1)) {
            val kv = token.split("=", limit = 2)
            if (kv.size != 2) continue
            val key = kv[0].lowercase()
            val value = kv[1].lowercase()
            when (key) {
                "genero", "g" -> genero = value
                "año", "ano", "year" -> year = value.toIntOrNull()
                "nota", "rating" -> minNota = value.toIntOrNull()
                "orden", "sort" -> orden = SortOrder.fromInput(value)
            }
        }
        return buildCatalogPath(path, genero = genero, year = year, minNota = minNota, orden = orden)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val filterPath = parseSearchFilterPath(query)
        val url = if (filterPath != null) {
            val separator = if (filterPath.contains("?")) "&" else "?"
            "$mainUrl/$filterPath${separator}page=1"
        } else {
            val encoded = java.net.URLEncoder.encode(query, "UTF-8")
            "$mainUrl/buscar?q=$encoded"
        }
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

    private fun parseServerSkewMs(dateHeader: String?): Long {
        if (dateHeader.isNullOrBlank()) return 0L
        return runCatching {
            val sdf = java.text.SimpleDateFormat(
                "EEE, dd MMM yyyy HH:mm:ss zzz",
                java.util.Locale.US
            ).apply {
                timeZone = java.util.TimeZone.getTimeZone("GMT")
            }
            val serverMs = sdf.parse(dateHeader)?.time ?: return@runCatching 0L
            serverMs - System.currentTimeMillis()
        }.getOrDefault(0L)
    }

    private fun computeSlRender(token: String, clockOffsetMs: Long): String {
        val minuteBucket = (System.currentTimeMillis() + clockOffsetMs) / 60_000L
        val payload = "$token:$minuteBucket:sololatino_render_shield_2026"
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(payload.toByteArray(Charsets.UTF_8))
        val hex = StringBuilder(16)
        for (i in 0 until 8) {
            val b = digest[i].toInt() and 0xff
            if (b < 16) hex.append('0')
            hex.append(b.toString(16))
        }
        return hex.toString()
    }

    private suspend fun dispatchResolvedLink(
        groupLang: String,
        serverName: String,
        resolvedUrl: String,
        resolvedType: String,
        refererUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val embedHeaders = mapOf(
            "User-Agent" to browserUserAgent,
            "Referer" to "$mainUrl/",
        )
        when {
            resolvedType == "mp4" -> callback.invoke(
                newExtractorLink(
                    normalizeSourceServer(serverName),
                    standardSourceName(groupLang, serverName),
                    resolvedUrl
                )
            )
            resolvedUrl.startsWith("https://embed69.org/") -> {
                Embed69Extractor.load(resolvedUrl, refererUrl, subtitleCallback, callback)
            }
            resolvedUrl.startsWith("https://player.pelisserieshoy.com/") -> {
                PelisserieshoyExtractor.load(resolvedUrl, subtitleCallback, callback)
            }
            resolvedUrl.startsWith("https://xupalace.org/video") -> {
                val html = app.get(resolvedUrl, headers = embedHeaders).document.html()
                val regex = """(go_to_player|go_to_playerVast)\('(.*?)'""".toRegex()
                regex.findAll(html).map { it.groupValues[2] }.toList().amap {
                    loadSourceNameExtractor(groupLang, it, refererUrl, subtitleCallback, callback)
                }
            }
            else -> {
                val iframeSrc = app.get(resolvedUrl, headers = embedHeaders)
                    .document.selectFirst("iframe")?.attr("src")
                Log.d("SoloLatino", "LINKS else iframe=$iframeSrc")
                iframeSrc?.let {
                    loadSourceNameExtractor(groupLang, it, refererUrl, subtitleCallback, callback)
                }
            }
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
        var clockOffsetMs = parseServerSkewMs(docRes.headers["Date"])

        val langGroups: List<Pair<String, Elements>> = doc.select("div[data-lang-group]")
            .mapNotNull { group ->
                val buttons = group.select("button.server-btn")
                if (buttons.isEmpty()) null else group.attr("data-lang-group") to buttons
            }
            .takeIf { it.isNotEmpty() }
            ?: listOf(lang to doc.select("button.server-btn"))

        val totalButtons = langGroups.sumOf { it.second.size }
        val lazyEmbedToken = doc.selectFirst("#player-frame[data-lazy-embed]")
            ?.attr("data-lazy-embed")
            ?.takeIf { it.isNotBlank() }

        Log.d(
            "SoloLatino",
            "LINKS doc code=${docRes.code} url=$data | langGroups=${langGroups.size} | serverBtns=$totalButtons | lazyEmbed=${lazyEmbedToken != null} | skewMs=$clockOffsetMs"
        )

        if (totalButtons == 0 && lazyEmbedToken == null) {
            Log.d(
                "SoloLatino",
                "LINKS NO BUTTONS | iframes=${doc.select("iframe").map { it.attr("src") }}"
            )
            return false
        }

        val csrfMeta = doc.selectFirst("meta[name=csrf-token]")?.attr("content")?.takeIf { it.isNotBlank() }
        val hasDocSession = docRes.cookies.containsKey("XSRF-TOKEN") &&
            docRes.cookies.containsKey("sololatinonet-session")

        val allCookies = if (hasDocSession) {
            docRes.cookies
        } else {
            val csrfHeaders = browserHeaders.toMutableMap().apply {
                remove("Upgrade-Insecure-Requests")
                remove("Sec-Fetch-User")
                put("Accept", "application/json, text/plain, */*")
                put("Referer", data)
                put("Sec-Fetch-Dest", "empty")
                put("Sec-Fetch-Mode", "cors")
                put("Sec-Fetch-Site", "same-origin")
            }
            val csrfCookies = runCatching {
                val res = app.get(
                    "$mainUrl/sanctum/csrf-cookie",
                    headers = csrfHeaders,
                    cookies = docRes.cookies
                )
                res.headers["Date"]?.let { clockOffsetMs = parseServerSkewMs(it) }
                Log.d("SoloLatino", "LINKS csrf code=${res.code} keys=${res.cookies.keys} skewMs=$clockOffsetMs")
                res.cookies
            }.onFailure {
                Log.e("SoloLatino", "LINKS csrf err: ${it.javaClass.simpleName}: ${it.message}")
            }.getOrDefault(emptyMap())
            docRes.cookies + csrfCookies
        }

        val xsrfToken = allCookies["XSRF-TOKEN"]?.let { raw ->
            try {
                URLDecoder.decode(raw, "UTF-8")
            } catch (_: Exception) {
                raw
            }
        }.orEmpty()

        val basePostHeaders = browserHeaders.toMutableMap().apply {
            remove("Upgrade-Insecure-Requests")
            remove("Sec-Fetch-User")
            put("Content-Type", "application/json")
            put("Accept", "application/json")
            put("Origin", mainUrl)
            put("Referer", data)
            put("Sec-Fetch-Dest", "empty")
            put("Sec-Fetch-Mode", "cors")
            put("Sec-Fetch-Site", "same-origin")
            if (xsrfToken.isNotBlank()) {
                put("X-XSRF-TOKEN", xsrfToken)
            } else if (!csrfMeta.isNullOrBlank()) {
                put("X-CSRF-TOKEN", csrfMeta)
            }
        }.toMap()

        val emitted = java.util.concurrent.atomic.AtomicInteger(0)
        val trackedCallback: (ExtractorLink) -> Unit = { link ->
            emitted.incrementAndGet()
            Log.d("SoloLatino", "LINKS FOUND src=${link.source} name=${link.name} url=${link.url}")
            callback.invoke(link)
        }

        val currentOffsetMs = clockOffsetMs
        fun normalizeUrl(raw: String): String? = when {
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("/") -> "$mainUrl$raw"
            raw.startsWith("http") -> raw
            else -> null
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
                        resolvedUrl = normalizeUrl(directUrl) ?: return@runCatching
                        resolvedType = directType ?: "iframe"
                    } else {
                        val token = btn.attr("data-player-token")
                        if (token.isBlank()) {
                            Log.d("SoloLatino", "LINKS skip btn='$serverName': sin url ni token")
                            return@runCatching
                        }
                        val slRender = computeSlRender(token, currentOffsetMs)
                        val reqHeaders = basePostHeaders + ("X-SL-Render" to slRender)
                        val postRes = app.post(
                            "$mainUrl/api/player-url",
                            headers = reqHeaders,
                            cookies = allCookies,
                            json = mapOf("t" to token)
                        )
                        Log.d(
                            "SoloLatino",
                            "LINKS post code=${postRes.code} btn='$serverName' sl=$slRender body=${postRes.text.take(400)}"
                        )
                        val response = postRes.parsedSafe<PlayerResponse>() ?: return@runCatching
                        resolvedUrl = normalizeUrl(response.url) ?: return@runCatching
                        resolvedType = response.type
                    }

                    Log.d("SoloLatino", "LINKS resolved lang=$groupLang btn='$serverName' type=$resolvedType url=$resolvedUrl")
                    dispatchResolvedLink(
                        groupLang,
                        serverName,
                        resolvedUrl,
                        resolvedType,
                        data,
                        subtitleCallback,
                        trackedCallback
                    )
                }.onFailure {
                    Log.e("SoloLatino", "LINKS err btn='${btn.text()}': ${it.javaClass.simpleName}: ${it.message}")
                }
            }
        }

        if (totalButtons == 0 && lazyEmbedToken != null) {
            runCatching {
                val slRender = computeSlRender(lazyEmbedToken, currentOffsetMs)
                val reqHeaders = basePostHeaders + ("X-SL-Render" to slRender)
                val postRes = app.post(
                    "$mainUrl/api/player-embed",
                    headers = reqHeaders,
                    cookies = allCookies,
                    json = mapOf("t" to lazyEmbedToken)
                )
                Log.d("SoloLatino", "LINKS lazyEmbed code=${postRes.code} body=${postRes.text.take(400)}")
                val response = postRes.parsedSafe<PlayerResponse>() ?: return@runCatching
                val resolvedUrl = normalizeUrl(response.url) ?: return@runCatching
                dispatchResolvedLink(
                    lang,
                    name,
                    resolvedUrl,
                    response.type,
                    data,
                    subtitleCallback,
                    trackedCallback
                )
            }.onFailure {
                Log.e("SoloLatino", "LINKS lazyEmbed err: ${it.javaClass.simpleName}: ${it.message}")
            }
        }

        Log.d("SoloLatino", "LINKS DONE emitted=${emitted.get()}")
        return emitted.get() > 0
    }

    suspend fun fetchMetadataFromServer(): MetadataSyncResult? {
        return runCatching {
            val url = "$mainUrl/peliculas"
            val res = app.get(url, headers = browserHeaders)
            Log.d("SoloLatino", "METADATA fetch code=${res.code} url=$url")
            if (res.code !in 200..299) return@runCatching null
            val genres = SoloLatinoSectionStore.parseGenresFromDocument(res.document)
            val platforms = SoloLatinoSectionStore.parsePlatformsFromDocument(res.document)
            Log.d("SoloLatino", "METADATA parsed genres=${genres.size} platforms=${platforms.size}")
            MetadataSyncResult(genres = genres, platforms = platforms)
                .takeIf { it.genres.isNotEmpty() || it.platforms.isNotEmpty() }
        }.onFailure {
            Log.e("SoloLatino", "METADATA fetch err: ${it.javaClass.simpleName}: ${it.message}")
        }.getOrNull()
    }
}

data class PlayerResponse(
    val url: String = "",
    val type: String = "",
)