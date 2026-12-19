package com.stormunblessed

import android.util.Log
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder

/**
 * Custom player for https://player.pelisserieshoy.com (SoloLatino's "Principal" server).
 *
 * Flow:
 *  1. GET /f/{id} with Referer https://sololatino.net/ and iframe headers -> player page (+ session cookies).
 *  2. Extract token `_t`, scrambled `rt` parts `_qk`, and content id `_qc`.
 *  3. rt = _qk[1]+_qk[3]+_qk[0]+_qk[2]; ao = https://sololatino.net.
 *  4. POST /s.php a=1     -> server list (grouped by language in langs_s).
 *  5. POST /s.php a=click -> unlock.
 *  6. POST /s.php a=2     -> {type,u|url} per server (tk = FNV-1a(rt+"|clk|"+qc)).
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
        """"Brave";v="159", "Not/A)Brand";v="8", "Chromium";v="159""""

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
            loadInternal(url, subtitleCallback, callback)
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
        val pageCookies = page.cookies
        Log.d(
            TAG,
            "player page -> code=${page.code} finalUrl=${page.url} len=${html.length} cookies=${pageCookies.keys}"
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
        fun form(a: String, tk: String = "", extra: Map<String, String> = emptyMap()) =
            mapOf(
                "a" to a,
                "tok" to token,
                "rt" to rt,
                "tk" to tk,
                "ao" to AO,
            ) + extra
        
        val tk = fnv1a("$rt|clk|$qc")

        // 3) a=click primero: el servidor ahora exige registrar el clic antes de listar (a=1)
        val clickRes = app.post(
            "$MAIN_URL/s.php",
            headers = postHeaders,
            cookies = pageCookies,
            data = form("click")
        )
        Log.d(
            TAG,
            "click -> code=${clickRes.code} cookies=${clickRes.cookies.keys} body=${clickRes.text.take(200)}"
        )
        val afterClickCookies = pageCookies + clickRes.cookies

        // 4) a=1: lista de servidores
        var scanRes = app.post(
            "$MAIN_URL/s.php",
            headers = postHeaders,
            cookies = afterClickCookies,
            data = form("1")
        )
        Log.d(
            TAG,
            "scan -> code=${scanRes.code} cookies=${scanRes.cookies.keys} body=${scanRes.text.take(500)}"
        )

        // Si a=1 también exige tk, reintenta una vez incluyéndolo
        if (scanRes.code == 403) {
            scanRes = app.post(
                "$MAIN_URL/s.php",
                headers = postHeaders,
                cookies = afterClickCookies + scanRes.cookies,
                data = form("1", tk)
            )
            Log.d(TAG, "scan(+tk) -> code=${scanRes.code} body=${scanRes.text.take(500)}")
        }

        if (scanRes.code != 200) {
            val sIdx = html.indexOf("s.php")
            val hint = if (sIdx >= 0) {
                html.substring(
                    (sIdx - 200).coerceAtLeast(0),
                    (sIdx + 500).coerceAtMost(html.length)
                ).replace("\n", " ")
            } else {
                "no s.php en html"
            }
            Log.e(TAG, "scan falló; hint=$hint")
            return
        }

        val scan = scanRes.parsedSafe<PlayerScanResponse>() ?: return
        val activeCookies = afterClickCookies + scanRes.cookies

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

        // 5) a=2: resolver cada servidor
        langServers.forEach { (lang, servers) ->
            servers.amap { (serverName, serverId) ->
                try {
                    val r = app.post(
                        "$MAIN_URL/s.php",
                        headers = postHeaders,
                        cookies = activeCookies,
                        data = form("2", tk, mapOf("v" to serverId))
                    )
                    Log.d(TAG, "resolve $serverName -> code=${r.code} body=${r.text.take(300)}")
                    val resolve = r.parsedSafe<PlayerResolveResponse>() ?: return@amap

                    val source = normalizeSourceServer(serverName)
                    val name = standardSourceName(lang, serverName)
                    when {
                        resolve.type == "iframe" && !resolve.url.isNullOrBlank() -> {
                            loadSourceNameExtractor(lang, resolve.url, url, subtitleCallback, callback)
                        }
                        resolve.type == "mp4" && !resolve.u.isNullOrBlank() -> {
                            callback.invoke(
                                newExtractorLink(source, name, resolve.u.absolute()) {
                                    this.type = ExtractorLinkType.VIDEO
                                    this.referer = url
                                }
                            )
                        }
                        !resolve.u.isNullOrBlank() -> {
                            callback.invoke(
                                newExtractorLink(
                                    source,
                                    name,
                                    proxyUrl(resolve.u.absolute(), resolve.sig)
                                ) {
                                    this.type = ExtractorLinkType.M3U8
                                    this.referer = url
                                }
                            )
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Falló el servidor $serverName", e)
                }
            }
        }
    }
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