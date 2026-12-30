package com.kraptor

import android.util.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink

/**
 * vaplayer.ru / imdb.su oynatıcısı. Video adresi WASM ile şifreli ve IP'ye bağlı
 * token ile geldiği için düz HTTP ile çıkarılamıyor; gizli WebView'da oynatıcı
 * açılıp ağdaki m3u8 isteği yakalanıyor.
 */
open class VaPlayer : ExtractorApi() {
    override val name            = "VaPlayer"
    override val mainUrl         = "https://vaplayer.ru"
    override val requiresReferer = true

    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36"
    private val manifest = Regex("""\.m3u8|\.mpd|/plp/[A-Za-z0-9_-]+\?token=""")

    private val playScript = """
        (function() {
            try {
                var tries = 0;
                var t = setInterval(function() {
                    tries++;
                    document.querySelectorAll('button').forEach(function(b) {
                        var x = (b.innerText || '').toLowerCase();
                        if (x.indexOf('start over') >= 0) { b.click(); }
                    });
                    document.querySelectorAll('video').forEach(function(v) {
                        try { v.muted = true; v.play(); } catch (e) {}
                    });
                    if (tries > 30) clearInterval(t);
                }, 500);
            } catch (e) {}
        })();
    """.trimIndent()

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val resolver = WebViewResolver(
            interceptUrl    = manifest,
            additionalUrls  = listOf(manifest),
            userAgent       = ua,
            useOkhttp       = false,
            script          = playScript,
            timeout         = 30_000L
        )

        val (intercepted, additional) = resolver.resolveUsingWebView(url = url, referer = referer ?: "$mainUrl/")
        val request = intercepted ?: additional.firstOrNull { manifest.containsMatchIn(it.url.toString()) }
        if (request == null) {
            Log.d(name, "m3u8 yakalanamadı: $url")
            return
        }

        val videoUrl = request.url.toString()
        val headers = mutableMapOf("User-Agent" to ua)
        request.headers.forEach { (k, v) ->
            if (k.lowercase() in setOf("referer", "origin", "cookie") && v.isNotBlank()) headers[k] = v
        }

        callback.invoke(
            newExtractorLink(
                source = name,
                name   = name,
                url    = VaProxy.proxyUrl(videoUrl, headers),
                type   = ExtractorLinkType.M3U8
            ) {
                this.quality = Qualities.Unknown.value
                this.referer = headers["Referer"] ?: "$mainUrl/"
            }
        )
    }
}
