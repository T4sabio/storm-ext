package com.stormunblessed

import android.util.Log
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLEncoder

/**
 * Custom player for https://player.pelisserieshoy.com (SoloLatino's "Principal" server).
 *
 * Flow:
 *  1. GET /f/{id} with Referer https://sololatino.net/ and iframe headers -> player page (+ cookies).
 *  2. Extract token `_t`, scrambled `rt` parts `_qk`, and content id `_qc`.
 *  3. rt = _qk[1]+_qk[3]+_qk[0]+_qk[2]; tk = FNV-1a(rt+"|clk|"+qc); ao = https://sololatino.net.
 *  4. POST /s.php a=click (+ ts=1, tk)       -> unlock scan.
 *  5. POST /s.php a=1     (+ tk)             -> server list (grouped by language in langs_s).
 *  6. For each server `v` (sequentially against /s.php):
 *       a) POST /s.php a=click (+ v, ts=1, tk) -> unlock server.
 *       b) POST /s.php a=2     (+ v, tk)       -> {type,u|url}, emitted immediately
 *          (iframe extractions launched in parallel within coroutineScope).
 *
 * NOTE: app.post(data = ...) already URL-encodes the form, so values are sent RAW.
 */
object PelisserieshoyExtractor {
    private const val TAG = "SoloLatino"
    private const val MAIN_URL = "https://player.pelisserieshoy.com"
    private const val REFERER = "https://sololatino.net/"
    private const val AO = "https://sololatino.net"
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36"
    private const val SEC_CH_UA =
        "\"Brave\";v=\"159\", \"Not/A)Brand\";v=\"8\", \"Chromium\";v=\"159\""

    private val ABORT_HTTP_CODES = setOf(401, 403, 429, 503)
    private val BLOCK_CHALLENGE_ID = Regex(
        """\bid\s*=\s*["'](?:anubis_challenge|challenge-error-text|challenge-running|cf-error-details)["']""",
        RegexOption.IGNORE_CASE
    )
    private val HTML_TITLE = Regex(
        """<title[^>]*>(.*?)</title>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )

    private enum class HttpStatusOutcome {
        OK,
        SKIP_SERVER,
        ABORT_ALL,
    }

    private data class PendingIframe(
        val lang: String,
        val serverName: String,
        val iframeUrl: String,
    )

    /** FNV-1a 32-bit, unsigned, hex without zero-padding — matches the player's _qh(). */
    private fun fnv1a(s: String): String {
        var h = 2166136261u
        for (c in s) {
            h = h xor c.code.toUInt()
            h = h * 16777619u
        }
        return h.toString(16)
    }

    private fun String.absolute(): String = when {
        startsWith("//") -> "https:$this"
        startsWith("/") -> "$MAIN_URL$this"
        else -> this
    }

    /** Wraps a stream url in /p.php?url=..&sig=.. — the CDN only serves the proxied playlist. */
    private fun proxyUrl(stream: String, sig: String?): String {
        if (sig.isNullOrBlank() || stream.contains("/p.php")) return stream
        return "$MAIN_URL/p.php?url=${URLEncoder.encode(stream, "UTF-8")}" +
            "&sig=${URLEncoder.encode(sig, "UTF-8")}"
    }

    private fun mergeValidCookies(
        current: Map<String, String>,
        incoming: Map<String, String>,
    ): Map<String, String> {
        if (incoming.isEmpty()) return current
        val valid = incoming.filter { (name, value) ->
            name.isNotBlank() && value.isNotBlank()
        }
        return if (valid.isEmpty()) current else current + valid
    }

    private fun isCfChallenge(cfMitigated: String?): Boolean =
        cfMitigated?.equals("challenge", ignoreCase = true) == true

    private fun detectBlockReason(body: String, cfMitigated: String?): String? {
        if (isCfChallenge(cfMitigated)) {
            return "cf-mitigated=$cfMitigated"
        }
        val idMatch = BLOCK_CHALLENGE_ID.find(body)
        if (idMatch != null) {
            return "challenge_node(${idMatch.value})"
        }
        val title = HTML_TITLE.find(body)?.groupValues?.get(1)
            ?.replace("&#39;", "'")
            ?.replace("&#x27;", "'", ignoreCase = true)
            ?.replace("&apos;", "'", ignoreCase = true)
            ?.trim()
            .orEmpty()
        val isBlockTitle = title.equals("Just a moment...", ignoreCase = true) ||
            title.equals("Un momento...", ignoreCase = true) ||
            title.contains("Attention Required! | Cloudflare", ignoreCase = true) ||
            title.equals("Access denied", ignoreCase = true) ||
            title.equals("Acceso denegado", ignoreCase = true) ||
            title.equals("Making sure you're not a bot!", ignoreCase = true)
        return if (isBlockTitle) "block_title('$title')" else null
    }

    private fun validateResponse(
        step: String,
        requestUrl: String,
        finalUrl: String,
        code: Int,
        cfMitigated: String?,
        retryAfter: String?,
        contentType: String?,
        body: String,
        allowEmptyBody: Boolean,
    ): HttpStatusOutcome {
        val finalPart = if (finalUrl.isNotBlank() && finalUrl != requestUrl) " finalUrl=$finalUrl" else ""
        val retryPart = if (!retryAfter.isNullOrBlank()) " retryAfter=$retryAfter" else ""
        val typePart = if (!contentType.isNullOrBlank()) " contentType=$contentType" else ""

        if (isCfChallenge(cfMitigated)) {
            Log.w(
                TAG,
                "PELISSERIESHOY step=$step CF_CHALLENGE | http=$code url=$requestUrl$finalPart " +
                    "cfMitigated=$cfMitigated$retryPart"
            )
            return HttpStatusOutcome.ABORT_ALL
        }
        if (code !in 200..299) {
            val outcome = if (code in ABORT_HTTP_CODES) {
                HttpStatusOutcome.ABORT_ALL
            } else {
                HttpStatusOutcome.SKIP_SERVER
            }
            Log.w(
                TAG,
                "PELISSERIESHOY step=$step HTTP_FAIL | http=$code url=$requestUrl$finalPart" +
                    "$retryPart$typePart action=$outcome body=${body.take(200)}"
            )
            return outcome
        }
        if (!allowEmptyBody && body.isBlank()) {
            Log.w(
                TAG,
                "PELISSERIESHOY step=$step EMPTY_BODY | http=$code url=$requestUrl$finalPart$typePart"
            )
            return HttpStatusOutcome.SKIP_SERVER
        }
        if (body.isNotBlank()) {
            detectBlockReason(body, cfMitigated)?.let { reason ->
                Log.w(
                    TAG,
                    "PELISSERIESHOY step=$step BLOCKED_PAGE | http=$code url=$requestUrl$finalPart " +
                        "reason=$reason$typePart"
                )
                return HttpStatusOutcome.ABORT_ALL
            }
        }
        return HttpStatusOutcome.OK
    }

    suspend fun load(
        url: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val completed = withTimeoutOrNull(SoloLatinoConcurrency.PELISSERIESHOY_TIMEOUT_MS) {
                loadInternal(url, subtitleCallback, callback)
                true
            }
            if (completed == null) {
                Log.w(
                    TAG,
                    "PelisserieshoyExtractor timeout tras ${SoloLatinoConcurrency.PELISSERIESHOY_TIMEOUT_MS}ms url=$url"
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "PelisserieshoyExtractor falló", e)
        }
    }

    private suspend fun loadInternal(
        url: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        // 1) Página del player simulando carga dentro del <iframe> de SoloLatino
        val iframeHeaders = mapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8",
            "Accept-Language" to "es-ES,es;q=0.6",
            "Referer" to REFERER,
            "Upgrade-Insecure-Requests" to "1",
            "Sec-CH-UA" to SEC_CH_UA,
            "Sec-CH-UA-Mobile" to "?0",
            "Sec-CH-UA-Platform" to "\"Windows\"",
            "Sec-Fetch-Dest" to "iframe",
            "Sec-Fetch-Mode" to "navigate",
            "Sec-Fetch-Site" to "cross-site",
        )

        val page = app.get(url, headers = iframeHeaders)
        val html = page.text
        Log.d(
            TAG,
            "player page -> code=${page.code} finalUrl=${page.url} len=${html.length} cookies=${page.cookies.keys}"
        )
        val pageOutcome = validateResponse(
            step = "player_page",
            requestUrl = url,
            finalUrl = page.url,
            code = page.code,
            cfMitigated = page.headers["cf-mitigated"],
            retryAfter = page.headers["retry-after"],
            contentType = page.headers["content-type"],
            body = html,
            allowEmptyBody = false,
        )
        if (pageOutcome != HttpStatusOutcome.OK) return
        var activeCookies = mergeValidCookies(emptyMap(), page.cookies)

        // 2) Variables del JS (regex tolerantes a espacios y tipo de comillas)
        val token = Regex("""_t\s*=\s*['"]([a-f0-9]+)['"]""").find(html)?.groupValues?.get(1)
        if (token == null) {
            Log.e(TAG, "No se encontró _t. finalUrl=${page.url} html[0..500]=${html.take(500)}")
            return
        }
        val qk = Regex("""_qk\s*=\s*\[([^\]]*)\]""").find(html)?.groupValues?.get(1)
            ?.let { Regex("""["']([^"']*)["']""").findAll(it).map { m -> m.groupValues[1] }.toList() }
        if (qk == null || qk.size < 4) {
            Log.e(TAG, "No se encontró _qk válido: $qk")
            return
        }
        val qc = Regex("""_qc\s*=\s*["']([^"']*)["']""").find(html)?.groupValues?.get(1).orEmpty()
        val rt = qk[1] + qk[3] + qk[0] + qk[2]
        val tk = fnv1a("$rt|clk|$qc")

        // /s.php es same-origin: cabeceras fetch iguales a las del navegador (sin X-Requested-With)
        val apiUrl = "$MAIN_URL/s.php"
        val postHeaders = mapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "*/*",
            "Accept-Language" to "es-ES,es;q=0.6",
            "Origin" to MAIN_URL,
            "Referer" to url,
            "Sec-CH-UA" to SEC_CH_UA,
            "Sec-CH-UA-Mobile" to "?0",
            "Sec-CH-UA-Platform" to "\"Windows\"",
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "same-origin",
        )

        // Valores en CRUDO: app.post ya codifica el formulario
        fun form(a: String, v: String? = null, includeTs: Boolean = false): Map<String, String> =
            linkedMapOf<String, String>().apply {
                put("a", a)
                put("tok", token)
                if (v != null) put("v", v)
                if (includeTs) put("ts", "1")
                put("rt", rt)
                put("tk", tk)
                put("ao", AO)
            }

        // 3) a=click inicial (con ts=1 y tk): habilita el listado de servidores
        val initClickRes = app.post(
            apiUrl,
            headers = postHeaders,
            cookies = activeCookies,
            data = form("click", includeTs = true)
        )
        Log.d(TAG, "click(init) -> code=${initClickRes.code} body=${initClickRes.text.take(200)}")
        val initClickOutcome = validateResponse(
            step = "click_init",
            requestUrl = apiUrl,
            finalUrl = initClickRes.url,
            code = initClickRes.code,
            cfMitigated = initClickRes.headers["cf-mitigated"],
            retryAfter = initClickRes.headers["retry-after"],
            contentType = initClickRes.headers["content-type"],
            body = initClickRes.text,
            allowEmptyBody = true,
        )
        if (initClickOutcome != HttpStatusOutcome.OK) return
        activeCookies = mergeValidCookies(activeCookies, initClickRes.cookies)

        // 4) a=1 (con tk): lista de servidores
        val scanRes = app.post(
            apiUrl,
            headers = postHeaders,
            cookies = activeCookies,
            data = form("1")
        )
        Log.d(TAG, "scan -> code=${scanRes.code} body=${scanRes.text.take(500)}")
        val scanOutcome = validateResponse(
            step = "scan",
            requestUrl = apiUrl,
            finalUrl = scanRes.url,
            code = scanRes.code,
            cfMitigated = scanRes.headers["cf-mitigated"],
            retryAfter = scanRes.headers["retry-after"],
            contentType = scanRes.headers["content-type"],
            body = scanRes.text,
            allowEmptyBody = false,
        )
        if (scanOutcome != HttpStatusOutcome.OK) return
        activeCookies = mergeValidCookies(activeCookies, scanRes.cookies)

        val scan = scanRes.parsedSafe<PlayerScanResponse>() ?: return

        // Agrupa por idioma; si no hay langs_s, usa un solo grupo "LAT"
        val langServers: List<Pair<String, List<Pair<String, String>>>> =
            scan.langsS?.entries?.map { (lang, servers) ->
                lang to servers.mapNotNull { s -> if (s.size >= 2) s[0] to s[1] else null }
            }?.filter { it.second.isNotEmpty() }?.takeIf { it.isNotEmpty() }
                ?: listOf(
                    "LAT" to (scan.s?.mapNotNull { s -> if (s.size >= 2) s[0] to s[1] else null }
                        ?: emptyList())
                )
        Log.d(TAG, "servidores: $langServers")

        val totalServers = langServers.sumOf { it.second.size }
        if (totalServers == 0) return

        // 5 y 6) Secuencial contra /s.php (a=click -> a=2) para evitar colisiones de estado,
        //        emitiendo directos al instante y procesando iframes con un pool acotado.
        coroutineScope {
            val iframeQueue = Channel<PendingIframe>(Channel.UNLIMITED)
            val workerCount = minOf(
                totalServers,
                SoloLatinoConcurrency.MAX_CONCURRENT_PELISSERIESHOY_IFRAMES
            )
            val workers = List(workerCount) {
                launch {
                    for (task in iframeQueue) {
                        Log.d(TAG, "iframe START ${task.serverName}/${task.lang} url=${task.iframeUrl}")
                        try {
                            loadSourceNameExtractor(
                                task.lang,
                                task.iframeUrl,
                                url,
                                subtitleCallback,
                                callback
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.e(TAG, "Falló la extracción de ${task.serverName}/${task.lang}", e)
                        } finally {
                            Log.d(TAG, "iframe END ${task.serverName}/${task.lang}")
                        }
                    }
                }
            }

            try {
                var processed = 0
                serverLoop@ for ((lang, servers) in langServers) {
                    for ((serverName, serverId) in servers) {
                        processed++
                        val data = try {
                            val srvClickRes = app.post(
                                apiUrl,
                                headers = postHeaders,
                                cookies = activeCookies,
                                data = form("click", v = serverId, includeTs = true)
                            )
                            Log.d(
                                TAG,
                                "click($serverName/$lang) -> code=${srvClickRes.code} body=${srvClickRes.text.take(200)}"
                            )
                            val clickOutcome = validateResponse(
                                step = "click($serverName/$lang)",
                                requestUrl = apiUrl,
                                finalUrl = srvClickRes.url,
                                code = srvClickRes.code,
                                cfMitigated = srvClickRes.headers["cf-mitigated"],
                                retryAfter = srvClickRes.headers["retry-after"],
                                contentType = srvClickRes.headers["content-type"],
                                body = srvClickRes.text,
                                allowEmptyBody = true,
                            )
                            if (clickOutcome == HttpStatusOutcome.ABORT_ALL) {
                                val skipped = totalServers - processed
                                Log.w(
                                    TAG,
                                    "PELISSERIESHOY abortando secuencia tras click($serverName/$lang) " +
                                        "(restantes=$skipped + a=2 de este servidor)"
                                )
                                break@serverLoop
                            }
                            if (clickOutcome == HttpStatusOutcome.SKIP_SERVER) continue
                            activeCookies = mergeValidCookies(activeCookies, srvClickRes.cookies)

                            val r = app.post(
                                apiUrl,
                                headers = postHeaders,
                                cookies = activeCookies,
                                data = form("2", v = serverId)
                            )
                            Log.d(
                                TAG,
                                "resolve($serverName/$lang) -> code=${r.code} body=${r.text.take(300)}"
                            )
                            val resolveOutcome = validateResponse(
                                step = "resolve($serverName/$lang)",
                                requestUrl = apiUrl,
                                finalUrl = r.url,
                                code = r.code,
                                cfMitigated = r.headers["cf-mitigated"],
                                retryAfter = r.headers["retry-after"],
                                contentType = r.headers["content-type"],
                                body = r.text,
                                allowEmptyBody = false,
                            )
                            if (resolveOutcome == HttpStatusOutcome.ABORT_ALL) {
                                val skipped = totalServers - processed
                                Log.w(
                                    TAG,
                                    "PELISSERIESHOY abortando secuencia tras resolve($serverName/$lang) " +
                                        "(restantes=$skipped)"
                                )
                                break@serverLoop
                            }
                            if (resolveOutcome == HttpStatusOutcome.SKIP_SERVER) continue
                            activeCookies = mergeValidCookies(activeCookies, r.cookies)
                            r.parsedSafe<PlayerResolveResponse>() ?: continue
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.e(TAG, "Falló la resolución de $serverName/$lang", e)
                            continue
                        }

                        try {
                            val source = normalizeSourceServer(serverName)
                            val name = standardSourceName(lang, serverName)
                            val iframeUrl = data.url?.takeIf { it.isNotBlank() }
                            val directPath = data.u?.takeIf { it.isNotBlank() }

                            when {
                                data.type == "iframe" && iframeUrl != null -> {
                                    val sent = iframeQueue.trySend(
                                        PendingIframe(lang, serverName, iframeUrl)
                                    )
                                    if (sent.isFailure) {
                                        Log.w(TAG, "iframe descartado $serverName/$lang: cola cerrada")
                                    }
                                }
                                data.type == "mp4" && directPath != null -> {
                                    val streamUrl = directPath.absolute()
                                    val streamHeaders = streamHeadersFor(url, isMp4 = true)
                                    callback.invoke(
                                        newExtractorLink(source, name, streamUrl) {
                                            this.type = ExtractorLinkType.VIDEO
                                            this.referer = url
                                            this.headers = streamHeaders
                                        }
                                    )
                                }
                                directPath != null -> {
                                    val streamUrl = proxyUrl(directPath.absolute(), data.sig)
                                    val streamHeaders = streamHeadersFor(url, isMp4 = false)
                                    callback.invoke(
                                        newExtractorLink(source, name, streamUrl) {
                                            this.type = ExtractorLinkType.M3U8
                                            this.referer = url
                                            this.headers = streamHeaders
                                        }
                                    )
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.e(TAG, "Falló la extracción de $serverName/$lang", e)
                        }
                    }
                }
            } finally {
                iframeQueue.close()
            }
            workers.forEach { it.join() }
        }
    }

    private fun streamHeadersFor(refererUrl: String, isMp4: Boolean): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "*/*",
        "Accept-Language" to "es-ES,es;q=0.6",
        "Referer" to refererUrl,
        "Sec-CH-UA" to SEC_CH_UA,
        "Sec-CH-UA-Mobile" to "?0",
        "Sec-CH-UA-Platform" to "\"Windows\"",
        "Sec-Fetch-Dest" to if (isMp4) "video" else "empty",
        "Sec-Fetch-Mode" to if (isMp4) "no-cors" else "cors",
        "Sec-Fetch-Site" to "same-origin",
    )
}

data class PlayerScanResponse(
    val s: List<List<String>>? = null,
    @JsonProperty("langs_s") val langsS: Map<String, List<List<String>>>? = null,
)

data class PlayerResolveResponse(
    val type: String? = null,
    val u: String? = null,
    val url: String? = null,
    val sig: String? = null,
)