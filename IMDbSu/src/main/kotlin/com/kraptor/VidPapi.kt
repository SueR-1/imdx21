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
 * FullHDFilm (hdfilm.us) gibi sitelerin gömdüğü vidpapi.xyz (FirePlayer) oynatıcısı.
 * Video adresi paketlenmiş JS içinde olduğundan gizli WebView ile açılıp video isteği yakalanır.
 * Oynatıcı yalnızca doğru Referer ile gömülünce çalışır.
 */
open class VidPapi : ExtractorApi() {
    override val name            = "VidPapi"
    override val mainUrl         = "https://vidpapi.xyz"
    override val requiresReferer = true

    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36"
    private val stream = Regex("""\.m3u8|\.mp4|\.mpd|/hls/|/playlist""")

    private val playScript = """
        (function() {
            var tries = 0;
            var t = setInterval(function() {
                tries++;
                try {
                    document.querySelectorAll('video').forEach(function(v) { try { v.muted = true; v.play(); } catch (e) {} });
                    var b = document.querySelector('.jw-icon-display, .jw-display-icon-container, .play, #play, [class*=play]');
                    if (b) b.click();
                } catch (e) {}
                if (tries > 40) clearInterval(t);
            }, 500);
        })();
    """.trimIndent()

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val ref = referer ?: "https://hdfilm.us/"
        val resolver = WebViewResolver(
            interceptUrl   = stream,
            additionalUrls = listOf(stream),
            userAgent      = ua,
            useOkhttp      = false,
            script         = playScript,
            timeout        = 30_000L
        )
        val (intercepted, additional) = resolver.resolveUsingWebView(url = url, referer = ref)
        val request = intercepted ?: additional.firstOrNull { stream.containsMatchIn(it.url.toString()) }
        if (request == null) {
            Log.d(name, "video isteği yakalanamadı: $url")
            return
        }
        val videoUrl = request.url.toString()
        Log.d(name, "yakalandı: ${videoUrl.substringBefore('?').takeLast(80)}")

        Log.d(name, "yakalanan istek başlıkları: ${request.headers.names().sorted()} | çerez var mı: ${request.header("Cookie") != null}")
        val headers = mutableMapOf("User-Agent" to ua, "Referer" to url)
        request.headers.forEach { (k, v) ->
            if (k.lowercase() in setOf("referer", "origin", "cookie") && v.isNotBlank()) headers[k] = v
        }

        callback.invoke(
            newExtractorLink(
                source = name,
                name   = name,
                // Cronet DoH'u kullanmadığı için engelli sitelerde HTML engel sayfası alıyor; okhttp proxy'sinden geçir.
                url    = if (videoUrl.contains(".mp4", true)) videoUrl else VaProxy.proxyUrl(videoUrl, headers),
                type   = if (videoUrl.contains(".mp4", true)) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
            ) {
                this.quality = Qualities.Unknown.value
                this.referer = headers["Referer"] ?: url
                this.headers = headers
            }
        )
    }
}
