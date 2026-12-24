package com.stormunblessed

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import org.jsoup.nodes.Element
import org.jsoup.select.Elements
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI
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

    override val mainPage: List<MainPageData>
        get() = SoloLatinoSectionStore.getEnabledMainPage()

    private val blockChallengeIdRegex = Regex(
        """\bid\s*=\s*["'](?:anubis_challenge|challenge-error-text|challenge-running|cf-error-details)["']""",
        RegexOption.IGNORE_CASE
    )
    private val htmlTitleRegex = Regex(
        """<title[^>]*>(.*?)</title>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val xupalacePlayerRegex =
        """(go_to_player|go_to_playerVast)\('(.*?)'""".toRegex()
    
    private val maxDispatchDepth = 2
    private val hlsTypes = setOf(
        "m3u8",
        "hls",
        "application/vnd.apple.mpegurl",
        "application/x-mpegurl",
    )
    private val hlsMimeTypes = setOf(
        "application/vnd.apple.mpegurl",
        "application/x-mpegurl",
        "audio/mpegurl",
        "audio/x-mpegurl",
    )
    private val videoTypes = setOf(
        "mp4",
        "webm",
        "mkv",
        "video/mp4",
        "video/webm",
        "video/x-matroska",
    )

    private enum class SpecialHandler {
        EMBED69,
        PELISSERIESHOY,
        XUPALACE,
    }

    private fun isCfChallenge(cfMitigated: String?): Boolean =
        cfMitigated?.equals("challenge", ignoreCase = true) == true

    private fun isBlockTitle(pageTitle: String): Boolean {
        val title = pageTitle.trim()
        return title.equals("Just a moment...", ignoreCase = true) ||
            title.equals("Un momento...", ignoreCase = true) ||
            title.contains("Attention Required! | Cloudflare", ignoreCase = true) ||
            title.equals("Access denied", ignoreCase = true) ||
            title.equals("Acceso denegado", ignoreCase = true) ||
            title.equals("Making sure you're not a bot!", ignoreCase = true)
    }

    private fun httpFailureMessage(
        context: String,
        url: String,
        code: Int,
        cfMitigated: String?,
    ): String? {
        if (isCfChallenge(cfMitigated)) {
            return "$context: bloqueo anti-bot (cf-mitigated=$cfMitigated, HTTP $code) en $url"
        }
        if (code !in 200..299) {
            return "$context: HTTP $code en $url"
        }
        return null
    }

    private fun detectChallengePage(
        context: String,
        url: String,
        doc: org.jsoup.nodes.Document,
    ): String? {
        val hasChallengeNode = doc.selectFirst(
            "script#anubis_challenge, #challenge-error-text, #challenge-running, #cf-error-details"
        ) != null
        val pageTitle = doc.title().trim()
        return if (hasChallengeNode || isBlockTitle(pageTitle)) {
            "$context: página de bloqueo/desafío ('$pageTitle') en $url"
        } else {
            null
        }
    }

    private fun detectChallengeHtml(
        context: String,
        url: String,
        html: String,
    ): String? {
        val idMatch = blockChallengeIdRegex.find(html)
        if (idMatch != null) {
            return "$context: página de bloqueo/desafío (${idMatch.value}) en $url"
        }
        val rawTitle = htmlTitleRegex.find(html)?.groupValues?.get(1)
            ?.replace("&#39;", "'")
            ?.replace("&#x27;", "'", ignoreCase = true)
            ?.replace("&apos;", "'", ignoreCase = true)
            ?.trim()
            .orEmpty()
        return if (isBlockTitle(rawTitle)) {
            "$context: página de bloqueo/desafío ('$rawTitle') en $url"
        } else {
            null
        }
    }

    private fun validateSubEndpointResponse(
        context: String,
        requestUrl: String,
        finalUrl: String,
        code: Int,
        cfMitigated: String?,
        retryAfter: String?,
        contentType: String?,
        body: String,
        failedHttp: java.util.concurrent.atomic.AtomicInteger,
    ): Boolean {
        val finalPart = if (finalUrl.isNotBlank() && finalUrl != requestUrl) " finalUrl=$finalUrl" else ""
        val retryPart = if (!retryAfter.isNullOrBlank()) " retryAfter=$retryAfter" else ""
        val typePart = if (!contentType.isNullOrBlank()) " contentType=$contentType" else ""

        if (isCfChallenge(cfMitigated)) {
            failedHttp.incrementAndGet()
            Log.w(
                "SoloLatino",
                "$context CF_CHALLENGE | http=$code url=$requestUrl$finalPart " +
                    "cfMitigated=$cfMitigated$retryPart"
            )
            return false
        }
        if (code !in 200..299) {
            failedHttp.incrementAndGet()
            Log.w(
                "SoloLatino",
                "$context HTTP_FAIL | http=$code url=$requestUrl$finalPart" +
                    "$retryPart$typePart body=${body.take(200)}"
            )
            return false
        }
        if (body.isBlank()) {
            Log.w(
                "SoloLatino",
                "$context EMPTY_BODY | http=$code url=$requestUrl$finalPart$typePart"
            )
            return false
        }
        detectChallengeHtml(context, finalUrl.ifBlank { requestUrl }, body)?.let { err ->
            failedHttp.incrementAndGet()
            Log.w("SoloLatino", "$err | http=$code$typePart")
            return false
        }
        return true
    }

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
        httpFailureMessage("MAIN", url, res.code, res.headers["cf-mitigated"])?.let { err ->
            Log.e("SoloLatino", "$err | body=${res.text.take(300)}")
            throw ErrorLoadingException(err)
        }
        val document = res.document
        detectChallengePage("MAIN", url, document)?.let { err ->
            Log.e("SoloLatino", "$err | code=${res.code}")
            throw ErrorLoadingException(err)
        }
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
    /**
     * Permite filtrar rápido desde el buscador usando "/" al inicio, sin afectar búsquedas normales.
     * Ejemplos:
     *   /peliculas año=2025 nota=8 sort=rating
     *   /red/netflix sort=updated
     *   /peliculas orden=nota       -> se traduce a sort=rating
     *   /peliculas sort=az
     */
    private fun parseSearchFilterPath(raw: String): String? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("/")) return null
        val tokens = trimmed.removePrefix("/").split(Regex("\\s+")).filter { it.isNotBlank() }
        if (tokens.isEmpty()) return null

        val path = tokens.first().trim('/')
        if (path.isBlank()) return null

        var genero: String? = null
        var year: Int? = null
        var minNota: Int? = null
        var sort: String? = null

        for (token in tokens.drop(1)) {
            val kv = token.split("=", limit = 2)
            if (kv.size != 2) continue
            val key = kv[0].lowercase()
            val value = kv[1].lowercase()
            when (key) {
                "genero", "g" -> genero = value
                "año", "ano", "year" -> year = value.toIntOrNull()
                "nota", "rating" -> minNota = value.toIntOrNull()
                "sort", "orden" -> sort = normalizeSearchSort(value)
            }
        }

        val hasAnyFilter = genero != null || year != null || minNota != null || sort != null
        if (!hasAnyFilter) return path

        return SoloLatinoSectionStore.applyFilters(
            rawUrl = path,
            filters = SoloLatinoFilters(
                enabled = true,
                genero = genero.orEmpty(),
                year = year ?: 0,
                nota = minNota ?: 0,
                sort = sort ?: "popular",
            ),
        )
    }

    private fun normalizeSearchSort(raw: String): String? = when (raw.trim().lowercase()) {
        "popular", "popularidad" -> "popular"
        "updated", "reciente", "recientes", "actualizado" -> "updated"
        "rating", "nota" -> "rating"
        "az", "a-z" -> "az"
        else -> null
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
        httpFailureMessage("SEARCH", url, res.code, res.headers["cf-mitigated"])?.let { err ->
            Log.e("SoloLatino", "$err | body=${res.text.take(300)}")
            throw ErrorLoadingException(err)
        }
        val document = res.document
        detectChallengePage("SEARCH", url, document)?.let { err ->
            Log.e("SoloLatino", "$err | code=${res.code}")
            throw ErrorLoadingException(err)
        }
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
        val res = app.get(url, headers = browserHeaders)
        httpFailureMessage("LOAD", url, res.code, res.headers["cf-mitigated"])?.let { err ->
            Log.e("SoloLatino", "$err | body=${res.text.take(300)}")
            throw ErrorLoadingException(err)
        }
        val doc = res.document
        detectChallengePage("LOAD", url, doc)?.let { err ->
            Log.e("SoloLatino", "$err | code=${res.code}")
            throw ErrorLoadingException(err)
        }
        android.util.Log.d(
            "SoloLatino",
            "URL=$url | code=${res.code} | title=${doc.title()} | cards=${doc.select("div.card").size}"
        )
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

    private fun detectDirectStreamType(
        url: String,
        resolvedType: String,
        contentType: String? = null,
    ): ExtractorLinkType? {
        val normalizedType = resolvedType
            .substringBefore(';')
            .trim()
            .lowercase()
        val normalizedMime = contentType
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase()
            .orEmpty()
        val path = runCatching { URI(url).path.orEmpty() }
            .getOrDefault(url.substringBefore('#').substringBefore('?'))
            .lowercase()

        return when {
            normalizedType in hlsTypes ||
                normalizedMime in hlsMimeTypes ||
                path.endsWith(".m3u8") -> ExtractorLinkType.M3U8
            normalizedType in videoTypes ||
                normalizedMime.startsWith("video/") ||
                path.endsWith(".mp4") ||
                path.endsWith(".webm") ||
                path.endsWith(".mkv") -> ExtractorLinkType.VIDEO
            else -> null
        }
    }

    private fun resolveSpecialHandler(url: String): SpecialHandler? {
        val uri = runCatching { URI(url) }.getOrNull()
        val host = uri?.host?.lowercase()?.removePrefix("www.")
        val path = uri?.path.orEmpty().lowercase()
        return when {
            host == "embed69.org" -> SpecialHandler.EMBED69
            host == "player.pelisserieshoy.com" -> SpecialHandler.PELISSERIESHOY
            host == "xupalace.org" && path.startsWith("/video") -> SpecialHandler.XUPALACE
            host == null && url.startsWith("https://embed69.org/", ignoreCase = true) ->
                SpecialHandler.EMBED69
            host == null && url.startsWith("https://player.pelisserieshoy.com/", ignoreCase = true) ->
                SpecialHandler.PELISSERIESHOY
            host == null && url.startsWith("https://xupalace.org/video", ignoreCase = true) ->
                SpecialHandler.XUPALACE
            else -> null
        }
    }

    private fun resolveRelativeUrl(baseUrl: String, raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isBlank() ||
            trimmed.equals("about:blank", ignoreCase = true) ||
            trimmed.startsWith("javascript:", ignoreCase = true) ||
            trimmed.startsWith("data:", ignoreCase = true)
        ) {
            return null
        }
        return when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            else -> runCatching { URI(baseUrl).resolve(trimmed).toString() }
                .getOrNull()
                ?.takeIf {
                    it.startsWith("http://", ignoreCase = true) ||
                        it.startsWith("https://", ignoreCase = true)
                }
        }
    }

    private fun extractOrigin(rawUrl: String): String? = runCatching {
        val uri = URI(rawUrl)
        val scheme = uri.scheme?.lowercase()?.takeIf { it == "http" || it == "https" }
            ?: return@runCatching null
        val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return@runCatching null
        val port = uri.port
        val needsPort = port != -1 &&
            !((scheme == "http" && port == 80) || (scheme == "https" && port == 443))
        if (needsPort) "$scheme://$host:$port" else "$scheme://$host"
    }.getOrNull()

    private fun buildDirectStreamHeaders(
        streamUrl: String,
        refererUrl: String,
        type: ExtractorLinkType,
    ): Map<String, String> {
        val isM3u8 = type == ExtractorLinkType.M3U8
        val streamOrigin = extractOrigin(streamUrl)
        val refererOrigin = extractOrigin(refererUrl)
        return linkedMapOf(
            "User-Agent" to browserUserAgent,
            "Accept" to "*/*",
            "Accept-Language" to "es-419,es;q=0.9,en;q=0.8",
            "Referer" to refererUrl,
            "Sec-Ch-Ua" to "\"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"",
            "Sec-Ch-Ua-Mobile" to "?1",
            "Sec-Ch-Ua-Platform" to "\"Android\"",
            "Sec-Fetch-Dest" to if (isM3u8) "empty" else "video",
            "Sec-Fetch-Mode" to if (isM3u8) "cors" else "no-cors",
        ).apply {
            if (streamOrigin != null && refererOrigin != null) {
                put(
                    "Sec-Fetch-Site",
                    if (streamOrigin == refererOrigin) "same-origin" else "cross-site"
                )
            }
        }
    }

    private suspend fun emitDirectLink(
        groupLang: String,
        serverName: String,
        url: String,
        type: ExtractorLinkType,
        refererUrl: String,
        callback: (ExtractorLink) -> Unit,
    ) {
        val effectiveReferer = refererUrl.trim().ifBlank { "$mainUrl/" }
        callback.invoke(
            newExtractorLink(
                normalizeSourceServer(serverName),
                standardSourceName(groupLang, serverName),
                url,
            ) {
                this.type = type
                this.referer = effectiveReferer
                this.headers = buildDirectStreamHeaders(url, effectiveReferer, type)
            }
        )
    }

    private suspend fun dispatchResolvedLink(
        groupLang: String,
        serverName: String,
        resolvedUrl: String,
        resolvedType: String,
        refererUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        failedHttp: java.util.concurrent.atomic.AtomicInteger,
        depth: Int = 0,
        visited: Set<String> = emptySet(),
    ) {
        val targetUrl = resolvedUrl.trim()
        if (targetUrl.isBlank()) return
        if (targetUrl in visited || depth > maxDispatchDepth) {
            Log.w(
                "SoloLatino",
                "LINKS dispatch STOP | depth=$depth url=$targetUrl (ciclo o profundidad máxima)"
            )
            return
        }
        val nextVisited = visited + targetUrl
        val effectiveReferer = refererUrl.trim().ifBlank { "$mainUrl/" }

        // 1) Enlace directo (mp4/webm/mkv o m3u8/hls por tipo o extensión)
        val directStreamType = detectDirectStreamType(targetUrl, resolvedType)
        if (directStreamType != null) {
            Log.d(
                "SoloLatino",
                "LINKS direct type=$directStreamType rawType='$resolvedType' url=$targetUrl referer=$effectiveReferer"
            )
            emitDirectLink(groupLang, serverName, targetUrl, directStreamType, effectiveReferer, callback)
            return
        }

        val embedHeaders = mapOf(
            "User-Agent" to browserUserAgent,
            "Referer" to effectiveReferer,
        )

        // 2) Manejadores propios y fallback inteligente
        when (resolveSpecialHandler(targetUrl)) {
            SpecialHandler.EMBED69 -> {
                Embed69Extractor.load(targetUrl, effectiveReferer, subtitleCallback, callback)
            }
            SpecialHandler.PELISSERIESHOY -> {
                PelisserieshoyExtractor.load(targetUrl, subtitleCallback, callback)
            }
            SpecialHandler.XUPALACE -> {
                val res = app.get(targetUrl, headers = embedHeaders)
                val body = res.text
                val finalUrl = res.url.ifBlank { targetUrl }
                if (!validateSubEndpointResponse(
                        context = "LINKS xupalace",
                        requestUrl = targetUrl,
                        finalUrl = finalUrl,
                        code = res.code,
                        cfMitigated = res.headers["cf-mitigated"],
                        retryAfter = res.headers["retry-after"],
                        contentType = res.headers["content-type"],
                        body = body,
                        failedHttp = failedHttp,
                    )
                ) {
                    return
                }
                val links = xupalacePlayerRegex.findAll(body)
                    .map { it.groupValues[2].trim() }
                    .filter { it.isNotBlank() }
                    .toList()
                Log.d(
                    "SoloLatino",
                    "LINKS xupalace code=${res.code} url=$finalUrl links=${links.size}"
                )
                SoloLatinoConcurrency.forEachLimited(
                    items = links,
                    maxConcurrency = SoloLatinoConcurrency.MAX_CONCURRENT_XUPALACE_LINKS,
                ) { xupalaceTarget ->
                    loadSourceNameExtractor(groupLang, xupalaceTarget, effectiveReferer, subtitleCallback, callback)
                }
            }
            null -> {
                // Primero prueba el extractor nativo de CloudStream sin gastar un app.get previo
                if (loadSourceNameExtractor(groupLang, targetUrl, effectiveReferer, subtitleCallback, callback)) {
                    Log.d("SoloLatino", "LINKS else handled by direct extractor url=$targetUrl")
                    return
                }

                val res = app.get(targetUrl, headers = embedHeaders)
                val finalUrl = res.url.ifBlank { targetUrl }
                val contentType = res.headers["content-type"]
                    ?.substringBefore(';')
                    ?.trim()
                    ?.lowercase()
                val cfMitigated = res.headers["cf-mitigated"]

                // Detecta stream directo por Content-Type (o extensión tras redirección) antes de leer res.text
                val responseStreamType = if (finalUrl != targetUrl) {
                    detectDirectStreamType(finalUrl, "", contentType)
                } else {
                    detectDirectStreamType("", "", contentType)
                }
                if (responseStreamType != null) {
                    if (res.code in 200..299 && !isCfChallenge(cfMitigated)) {
                        Log.d(
                            "SoloLatino",
                            "LINKS else direct stream code=${res.code} contentType=$contentType " +
                                "type=$responseStreamType url=$finalUrl"
                        )
                        emitDirectLink(groupLang, serverName, finalUrl, responseStreamType, effectiveReferer, callback)
                    } else {
                        failedHttp.incrementAndGet()
                        Log.w(
                            "SoloLatino",
                            "LINKS else direct stream HTTP_FAIL | http=${res.code} " +
                                "url=$targetUrl finalUrl=$finalUrl cfMitigated=$cfMitigated contentType=$contentType"
                        )
                    }
                    return
                }

                // Si hubo redirección HTTP hacia un manejador propio o un host compatible, re-enruta antes de parsear HTML
                if (finalUrl != targetUrl && finalUrl !in nextVisited && depth < maxDispatchDepth) {
                    if (resolveSpecialHandler(finalUrl) != null) {
                        Log.d("SoloLatino", "LINKS else redirect to handler from=$targetUrl to=$finalUrl")
                        dispatchResolvedLink(
                            groupLang = groupLang,
                            serverName = serverName,
                            resolvedUrl = finalUrl,
                            resolvedType = "",
                            refererUrl = effectiveReferer,
                            subtitleCallback = subtitleCallback,
                            callback = callback,
                            failedHttp = failedHttp,
                            depth = depth + 1,
                            visited = nextVisited,
                        )
                        return
                    }
                    if (loadSourceNameExtractor(groupLang, finalUrl, effectiveReferer, subtitleCallback, callback)) {
                        Log.d("SoloLatino", "LINKS else redirect handled by extractor from=$targetUrl to=$finalUrl")
                        return
                    }
                }

                val body = res.text
                if (!validateSubEndpointResponse(
                        context = "LINKS else",
                        requestUrl = targetUrl,
                        finalUrl = finalUrl,
                        code = res.code,
                        cfMitigated = cfMitigated,
                        retryAfter = res.headers["retry-after"],
                        contentType = res.headers["content-type"],
                        body = body,
                        failedHttp = failedHttp,
                    )
                ) {
                    return
                }

                // Manifiesto HLS sin extensión .m3u8 ni Content-Type estándar
                if (body.trimStart { it.isWhitespace() || it == '\uFEFF' }
                        .startsWith("#EXTM3U", ignoreCase = true)
                ) {
                    Log.d("SoloLatino", "LINKS else manifest #EXTM3U code=${res.code} url=$finalUrl")
                    emitDirectLink(groupLang, serverName, finalUrl, ExtractorLinkType.M3U8, effectiveReferer, callback)
                    return
                }

                val iframeSrc = res.document.select("iframe[src]")
                    .firstNotNullOfOrNull { resolveRelativeUrl(finalUrl, it.attr("src")) }
                Log.d("SoloLatino", "LINKS else code=${res.code} url=$finalUrl iframe=$iframeSrc")
                if (iframeSrc != null && iframeSrc !in nextVisited && depth < maxDispatchDepth) {
                    dispatchResolvedLink(
                        groupLang = groupLang,
                        serverName = serverName,
                        resolvedUrl = iframeSrc,
                        resolvedType = "iframe",
                        refererUrl = finalUrl,
                        subtitleCallback = subtitleCallback,
                        callback = callback,
                        failedHttp = failedHttp,
                        depth = depth + 1,
                        visited = nextVisited,
                    )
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
        val emitted = java.util.concurrent.atomic.AtomicInteger(0)
        val failedHttp = java.util.concurrent.atomic.AtomicInteger(0)

        val completed = withTimeoutOrNull(SoloLatinoConcurrency.GLOBAL_LINKS_TIMEOUT_MS) {
            loadLinksInternal(data, subtitleCallback, callback, emitted, failedHttp)
            true
        }

        if (completed == null) {
            Log.w(
                "SoloLatino",
                "LINKS TIMEOUT tras ${SoloLatinoConcurrency.GLOBAL_LINKS_TIMEOUT_MS}ms " +
                    "emitted=${emitted.get()} failedHttp=${failedHttp.get()} url=$data"
            )
        }

        Log.d("SoloLatino", "LINKS DONE emitted=${emitted.get()} failedHttp=${failedHttp.get()}")
        if (emitted.get() == 0 && failedHttp.get() > 0) {
            throw ErrorLoadingException(
                "LINKS: ${failedHttp.get()} petición(es) de servidor devolvieron error HTTP o bloqueo anti-bot"
            )
        }
        return emitted.get() > 0
    }

    private suspend fun loadLinksInternal(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        emitted: java.util.concurrent.atomic.AtomicInteger,
        failedHttp: java.util.concurrent.atomic.AtomicInteger,
    ) {
        val docRes = app.get(data, headers = browserHeaders)
        httpFailureMessage("LINKS doc", data, docRes.code, docRes.headers["cf-mitigated"])?.let { err ->
            Log.e("SoloLatino", "$err | body=${docRes.text.take(300)}")
            throw ErrorLoadingException(err)
        }
        val doc = docRes.document
        detectChallengePage("LINKS doc", data, doc)?.let { err ->
            Log.e("SoloLatino", "$err | code=${docRes.code}")
            throw ErrorLoadingException(err)
        }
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
            return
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
            val csrfCookies = try {
                val res = app.get(
                    "$mainUrl/sanctum/csrf-cookie",
                    headers = csrfHeaders,
                    cookies = docRes.cookies
                )
                res.headers["Date"]?.let { clockOffsetMs = parseServerSkewMs(it) }
                if (res.code !in 200..299) {
                    Log.w(
                        "SoloLatino",
                        "LINKS csrf HTTP_FAIL code=${res.code} body=${res.text.take(200)}"
                    )
                    emptyMap()
                } else {
                    Log.d("SoloLatino", "LINKS csrf code=${res.code} keys=${res.cookies.keys} skewMs=$clockOffsetMs")
                    res.cookies
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("SoloLatino", "LINKS csrf err: ${e.javaClass.simpleName}: ${e.message}")
                emptyMap()
            }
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

        val allButtons: List<Pair<String, Element>> = langGroups.flatMap { (groupLang, buttons) ->
            buttons.map { groupLang to it }
        }

        SoloLatinoConcurrency.forEachLimited(
            items = allButtons,
            maxConcurrency = SoloLatinoConcurrency.MAX_CONCURRENT_BUTTONS,
        ) { (groupLang, btn) ->
            SoloLatinoConcurrency.withButtonPermit {
                val finished = withTimeoutOrNull(SoloLatinoConcurrency.BUTTON_TIMEOUT_MS) {
                    val serverName = btn.text().trim()
                    try {
                        val directUrl = btn.attr("data-resolved-url").takeIf { it.isNotBlank() }
                        val directType = btn.attr("data-resolved-type").takeIf { it.isNotBlank() }

                        val resolvedUrl: String
                        val resolvedType: String

                        if (directUrl != null) {
                            resolvedUrl = normalizeUrl(directUrl) ?: return@withTimeoutOrNull true
                            resolvedType = directType ?: "iframe"
                        } else {
                            val token = btn.attr("data-player-token")
                            if (token.isBlank()) {
                                Log.d("SoloLatino", "LINKS skip btn='$serverName': sin url ni token")
                                return@withTimeoutOrNull true
                            }
                            val slRender = computeSlRender(token, currentOffsetMs)
                            val reqHeaders = basePostHeaders + ("X-SL-Render" to slRender)
                            val postRes = app.post(
                                "$mainUrl/api/player-url",
                                headers = reqHeaders,
                                cookies = allCookies,
                                json = mapOf("t" to token)
                            )
                            if (postRes.code !in 200..299) {
                                failedHttp.incrementAndGet()
                                Log.w(
                                    "SoloLatino",
                                    "LINKS post HTTP_FAIL code=${postRes.code} btn='$serverName' body=${postRes.text.take(300)}"
                                )
                                return@withTimeoutOrNull true
                            }
                            val response = postRes.parsedSafe<PlayerResponse>() ?: return@withTimeoutOrNull true
                            resolvedUrl = normalizeUrl(response.url) ?: return@withTimeoutOrNull true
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
                            trackedCallback,
                            failedHttp,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e("SoloLatino", "LINKS err btn='$serverName': ${e.javaClass.simpleName}: ${e.message}")
                    }
                    true
                }
                if (finished == null) {
                    Log.w(
                        "SoloLatino",
                        "LINKS btn TIMEOUT tras ${SoloLatinoConcurrency.BUTTON_TIMEOUT_MS}ms " +
                            "lang=$groupLang btn='${btn.text().trim()}'"
                    )
                }
            }
        }

        if (totalButtons == 0 && lazyEmbedToken != null) {
            SoloLatinoConcurrency.withButtonPermit {
                val finished = withTimeoutOrNull(SoloLatinoConcurrency.BUTTON_TIMEOUT_MS) {
                    try {
                        val slRender = computeSlRender(lazyEmbedToken, currentOffsetMs)
                        val reqHeaders = basePostHeaders + ("X-SL-Render" to slRender)
                        val postRes = app.post(
                            "$mainUrl/api/player-embed",
                            headers = reqHeaders,
                            cookies = allCookies,
                            json = mapOf("t" to lazyEmbedToken)
                        )

                        if (postRes.code !in 200..299) {
                            failedHttp.incrementAndGet()
                            Log.w(
                                "SoloLatino",
                                "LINKS lazyEmbed HTTP_FAIL code=${postRes.code} body=${postRes.text.take(300)}"
                            )
                        } else {
                            val response = postRes.parsedSafe<PlayerResponse>()
                            val resolvedUrl = response?.let { normalizeUrl(it.url) }
                            if (response != null && resolvedUrl != null) {
                                dispatchResolvedLink(
                                    lang,
                                    name,
                                    resolvedUrl,
                                    response.type,
                                    data,
                                    subtitleCallback,
                                    trackedCallback,
                                    failedHttp,
                                )
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e("SoloLatino", "LINKS lazyEmbed err: ${e.javaClass.simpleName}: ${e.message}")
                    }
                    true
                }
                if (finished == null) {
                    Log.w(
                        "SoloLatino",
                        "LINKS lazyEmbed TIMEOUT tras ${SoloLatinoConcurrency.BUTTON_TIMEOUT_MS}ms"
                    )
                }
            }
        }
    }
    
    suspend fun fetchMetadataFromServer(): MetadataSyncResult? {
        return try {
            val url = "$mainUrl/peliculas"
            val res = app.get(url, headers = browserHeaders)
            Log.d("SoloLatino", "METADATA fetch code=${res.code} url=$url")
            if (res.code !in 200..299) return null
            val genres = SoloLatinoSectionStore.parseGenresFromDocument(res.document)
            val platforms = SoloLatinoSectionStore.parsePlatformsFromDocument(res.document)
            Log.d("SoloLatino", "METADATA parsed genres=${genres.size} platforms=${platforms.size}")
            MetadataSyncResult(genres = genres, platforms = platforms)
                .takeIf { it.genres.isNotEmpty() || it.platforms.isNotEmpty() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("SoloLatino", "METADATA fetch err: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }
}

data class PlayerResponse(
    val url: String = "",
    val type: String = "",
)

internal object SoloLatinoConcurrency {
    const val GLOBAL_LINKS_TIMEOUT_MS = 45_000L
    const val BUTTON_TIMEOUT_MS = 30_000L
    const val EMBED69_TIMEOUT_MS = 28_000L
    const val PELISSERIESHOY_TIMEOUT_MS = 28_000L
    const val EXTRACTOR_TIMEOUT_MS = 15_000L
    const val ALTCHA_TIMEOUT_MS = 10_000L
    const val POW_TIMEOUT_MS = 10_000L

    const val MAX_CONCURRENT_BUTTONS = 3
    const val MAX_CONCURRENT_EMBED69_SERVERS = 3
    const val MAX_CONCURRENT_PELISSERIESHOY_IFRAMES = 3
    const val MAX_CONCURRENT_XUPALACE_LINKS = 3
    const val MAX_CONCURRENT_EXTRACTORS = 4
    const val MAX_CONCURRENT_CPU = 2

    private val buttonSemaphore = Semaphore(MAX_CONCURRENT_BUTTONS)
    private val extractorSemaphore = Semaphore(MAX_CONCURRENT_EXTRACTORS)
    private val cpuSemaphore = Semaphore(MAX_CONCURRENT_CPU)

    suspend fun <T> withButtonPermit(block: suspend () -> T): T =
        buttonSemaphore.withPermit { block() }

    suspend fun <T> withExtractorPermit(block: suspend () -> T): T =
        extractorSemaphore.withPermit { block() }

    suspend fun <T> withCpuPermit(block: suspend () -> T): T =
        cpuSemaphore.withPermit { block() }

    suspend fun <T> forEachLimited(
        items: Collection<T>,
        maxConcurrency: Int,
        block: suspend (T) -> Unit,
    ) {
        if (items.isEmpty()) return
        val workers = minOf(items.size, maxConcurrency.coerceAtLeast(1))
        if (workers == 1) {
            items.forEach { block(it) }
            return
        }
        val queue = Channel<T>(Channel.UNLIMITED)
        items.forEach { queue.trySend(it) }
        queue.close()
        coroutineScope {
            repeat(workers) {
                launch {
                    for (item in queue) {
                        block(item)
                    }
                }
            }
        }
    }
}