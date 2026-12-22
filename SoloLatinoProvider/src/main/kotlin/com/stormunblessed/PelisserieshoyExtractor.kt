package com.stormunblessed

import android.util.Log
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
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
        var activeCookies = page.cookies
        Log.d(
            TAG,
            "player page -> code=${page.code} finalUrl=${page.url} len=${html.length} cookies=${activeCookies.keys}"
        )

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
            "$MAIN_URL/s.php",
            headers = postHeaders,
            cookies = activeCookies,
            data = form("click", includeTs = true)
        )
        Log.d(TAG, "click(init) -> code=${initClickRes.code} body=${initClickRes.text.take(200)}")
        activeCookies = activeCookies + initClickRes.cookies

        // 4) a=1 (con tk): lista de servidores
        val scanRes = app.post(
            "$MAIN_URL/s.php",
            headers = postHeaders,
            cookies = activeCookies,
            data = form("1")
        )
        Log.d(TAG, "scan -> code=${scanRes.code} body=${scanRes.text.take(500)}")
        activeCookies = activeCookies + scanRes.cookies
        if (scanRes.code != 200) return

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
                for ((lang, servers) in langServers) {
                    for ((serverName, serverId) in servers) {
                        val data = try {
                            val srvClickRes = app.post(
                                "$MAIN_URL/s.php",
                                headers = postHeaders,
                                cookies = activeCookies,
                                data = form("click", v = serverId, includeTs = true)
                            )
                            Log.d(
                                TAG,
                                "click($serverName/$lang) -> code=${srvClickRes.code} body=${srvClickRes.text.take(200)}"
                            )
                            activeCookies = activeCookies + srvClickRes.cookies

                            val r = app.post(
                                "$MAIN_URL/s.php",
                                headers = postHeaders,
                                cookies = activeCookies,
                                data = form("2", v = serverId)
                            )
                            Log.d(
                                TAG,
                                "resolve($serverName/$lang) -> code=${r.code} body=${r.text.take(300)}"
                            )
                            if (r.code != 200) continue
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