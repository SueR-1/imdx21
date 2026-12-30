package com.kraptor

import android.util.Log
import com.lagradost.cloudstream3.app
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Oynatıcıya 127.0.0.1 üzerinden verilen yerel proxy; istekleri uygulamanın okhttp'si atar.
 *
 * Neden: (1) vaplayer token'ları istemcinin IPv6 /64 ağına bağlı; ExoPlayer'ın Cronet katmanı
 * IPv4 ile çıkıp 401 alıyor. (2) Cronet uygulamanın DNS-over-HTTPS ayarını kullanmıyor, engelli
 * sitelerde HTML engel sayfası geliyor; okhttp DoH kullanıyor.
 *
 * Alt liste ve parça adreslerini de proxy adresine çevirir, token'sız isteklere token ekler,
 * ".jpg" kılığındaki parçaların başındaki sahte resmi keser.
 */
object VaProxy {
    private const val TAG = "VaProxy"

    private class Ctx(val headers: Map<String, String>, val token: String)

    @Volatile private var server: ServerSocket? = null
    private val contexts = ConcurrentHashMap<String, Ctx>()
    private var counter = 0

    @Synchronized
    private fun ensureStarted(): Int {
        server?.let { if (!it.isClosed) return it.localPort }
        val s = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        server = s
        thread(isDaemon = true, name = "VaProxy-accept") {
            while (!s.isClosed) {
                try {
                    val c = s.accept()
                    thread(isDaemon = true, name = "VaProxy-conn") { handle(c) }
                } catch (_: Exception) {
                    break
                }
            }
        }
        Log.d(TAG, "Proxy başladı: 127.0.0.1:${s.localPort}")
        return s.localPort
    }

    @Synchronized
    fun proxyUrl(target: String, headers: Map<String, String>): String {
        val token = Regex("""[?&]token=([^&]+)""").find(target)?.groupValues?.get(1).orEmpty()
        val id = "k" + (++counter)
        contexts[id] = Ctx(headers, token)
        val port = ensureStarted()
        return "http://127.0.0.1:$port/p?k=$id&u=" + URLEncoder.encode(target, "UTF-8")
    }

    private fun queryParam(path: String, key: String): String =
        Regex("""[?&]$key=([^&]*)""").find(path)?.groupValues?.get(1)
            ?.let { URLDecoder.decode(it, "UTF-8") }.orEmpty()

    private fun handle(sock: Socket) {
        sock.use { c ->
            try {
                c.soTimeout = 30_000
                val input = BufferedInputStream(c.getInputStream())
                val out = c.getOutputStream()

                val requestLine = readLine(input) ?: return
                val reqHeaders = mutableMapOf<String, String>()
                while (true) {
                    val l = readLine(input) ?: break
                    if (l.isEmpty()) break
                    val i = l.indexOf(':')
                    if (i > 0) reqHeaders[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
                }

                val parts = requestLine.split(" ")
                val method = parts.getOrNull(0) ?: return
                val path = parts.getOrNull(1) ?: return
                if (method != "GET" && method != "HEAD") {
                    writeStatus(out, 405, "Method Not Allowed", emptyMap(), 0); return
                }
                val key = queryParam(path, "k")
                val ctx = contexts[key]
                val target = queryParam(path, "u")
                if (target.isBlank() || ctx == null) { writeStatus(out, 400, "Bad Request", emptyMap(), 0); return }

                val withToken = if (ctx.token.isNotEmpty() && !target.contains("token="))
                    target + (if (target.contains("?")) "&" else "?") + "token=" + ctx.token
                else target
                // vidpapi, Accept başlığı olmayan isteğe "security error" döndürüyor (curl bunu kendiliğinden ekler).
                val rb = Request.Builder().url(withToken).header("Accept", "*/*")
                ctx.headers.forEach { (k, v) -> rb.header(k, v) }
                reqHeaders["range"]?.let { rb.header("Range", it) }
                if (method == "HEAD") rb.head()

                app.baseClient.newCall(rb.build()).execute().use { resp ->
                    val ctype = resp.header("Content-Type").orEmpty()
                    val body = resp.body
                    // İçeriğin ilk baytlarına bak (tüketmeden): liste mi, MPEG-TS parçası mı?
                    val head: ByteArray = try {
                        val src = body?.source()
                        if (method == "GET" && resp.isSuccessful && src != null && src.request(8)) src.peek().readByteArray(8)
                        else ByteArray(0)
                    } catch (_: Exception) { ByteArray(0) }
                    val startsM3u = head.size >= 7 && String(head, 0, 7, Charsets.ISO_8859_1) == "#EXTM3U"
                    val startsTs  = head.isNotEmpty() && head[0] == 0x47.toByte()
                    Log.d(TAG, "[$key] ${resp.code} ${ctype.take(24)} m3u=$startsM3u ts=$startsTs len=${body?.contentLength()} <- ${target.substringBefore('?').takeLast(70)}")
                    if (!startsM3u && !startsTs && method == "GET" && resp.isSuccessful && ctype.contains("text", true)) {
                        // Teşhis: beklenmeyen metin cevabının başını göster (gövdeyi tüketmez).
                        val peek = try { body?.source()?.peek()?.let { it.request(300); it.readUtf8(minOf(300L, it.buffer.size)) } } catch (_: Exception) { null }
                        Log.d(TAG, "[$key] BEKLENMEYEN METIN: ${peek?.replace('\n', ' ')?.replace('\r', ' ')?.take(300)}")
                    }
                    val looksPlaylist = startsM3u || target.contains("/plp/") || target.contains(".m3u8") ||
                            target.contains("master.txt") || ctype.contains("mpegurl", true)

                    if (method == "GET" && looksPlaylist && resp.isSuccessful && body != null) {
                        val bytes = body.bytes()
                        val text = String(bytes, Charsets.UTF_8)
                        if (text.trimStart().startsWith("#EXTM3U")) {
                            val rewritten = rewritePlaylist(text, target, key).toByteArray(Charsets.UTF_8)
                            writeStatus(
                                out, 200, "OK",
                                mapOf("Content-Type" to "application/vnd.apple.mpegurl"),
                                rewritten.size.toLong()
                            )
                            out.write(rewritten); out.flush()
                            return
                        }
                        // Liste değilse (ör. parça) aşağıdaki akışa bırak: içeriği olduğu gibi ilet.
                        val ts = stripImagePrefix(bytes, target, ctype)
                        writeStatus(out, resp.code, resp.message.ifBlank { "OK" },
                            if (ts !== bytes) mapOf("Content-Type" to "video/mp2t") else passHeaders(resp),
                            ts.size.toLong())
                        out.write(ts); out.flush()
                        return
                    }

                    // Düz MPEG-TS parçası (ör. .html uzantılı, text/html tipli): tipi düzelt, olduğu gibi aktar.
                    if (startsTs && method == "GET" && body != null) {
                        val len = body.contentLength()
                        writeStatus(out, resp.code, resp.message.ifBlank { "OK" },
                            mapOf("Content-Type" to "video/mp2t") + passHeaders(resp).filterKeys { it != "Content-Type" }, len)
                        body.byteStream().use { it.copyTo(out, 32 * 1024) }
                        out.flush()
                        return
                    }

                    // Parçalar .jpg gibi görünür: önce sahte resim, sonra gerçek MPEG-TS gelir.
                    val imageLike = method == "GET" && resp.isSuccessful && body != null &&
                            (target.contains("/staticp/") || ctype.startsWith("image/") ||
                                    Regex("""\.(jpe?g|png|gif|webp)(\?|$)""", RegexOption.IGNORE_CASE).containsMatchIn(target))
                    if (imageLike) {
                        val raw = body!!.bytes()
                        val ts = stripImagePrefix(raw, target, ctype)
                        writeStatus(out, 200, "OK", mapOf("Content-Type" to "video/mp2t"), ts.size.toLong())
                        out.write(ts); out.flush()
                        return
                    }

                    if (!resp.isSuccessful) {
                        Log.d(TAG, "Upstream ${resp.code} için ${target.substringBefore('?').takeLast(60)}")
                    }
                    val len = body?.contentLength() ?: -1L
                    writeStatus(out, resp.code, resp.message.ifBlank { "OK" }, passHeaders(resp), len)
                    if (method == "GET" && body != null) {
                        body.byteStream().use { it.copyTo(out, 32 * 1024) }
                    }
                    out.flush()
                }
            } catch (e: Exception) {
                Log.d(TAG, "Bağlantı hatası: ${e.javaClass.simpleName} ${e.message}")
            }
        }
    }

    /** Resim kılığındaki parçada MPEG-TS başlangıcı bulunursa öncesini keser; yoksa aynı diziyi döndürür. */
    private fun stripImagePrefix(raw: ByteArray, target: String, ctype: String): ByteArray {
        val maybeImage = ctype.startsWith("image/") || target.contains("/staticp/") ||
                Regex("""\.(jpe?g|png|gif|webp)(\?|$)""", RegexOption.IGNORE_CASE).containsMatchIn(target)
        if (!maybeImage) return raw
        val off = findTsStart(raw)
        return if (off > 0) raw.copyOfRange(off, raw.size) else raw
    }

    /** Verinin içinde 188 baytlık aralıklarla en az 6 kez 0x47 gelen ilk konumu bulur. */
    private fun findTsStart(d: ByteArray): Int {
        val need = 6
        val last = d.size - 188 * (need - 1)
        var i = 0
        while (i < last) {
            if (d[i] == 0x47.toByte()) {
                var ok = true
                for (k in 1 until need) if (d[i + 188 * k] != 0x47.toByte()) { ok = false; break }
                if (ok) return i
            }
            i++
        }
        return -1
    }

    private fun passHeaders(resp: okhttp3.Response): Map<String, String> {
        val m = linkedMapOf<String, String>()
        resp.header("Content-Type")?.let { m["Content-Type"] = it }
        resp.header("Content-Range")?.let { m["Content-Range"] = it }
        resp.header("Accept-Ranges")?.let { m["Accept-Ranges"] = it }
        return m
    }

    private fun rewritePlaylist(text: String, base: String, key: String): String {
        val baseUri = URI(base)
        val uriAttr = Regex("""URI="([^"]+)"""")
        return text.lines().joinToString("\n") { line ->
            when {
                line.isBlank() -> line
                line.startsWith("#") ->
                    uriAttr.replace(line) { m ->
                        "URI=\"" + proxied(baseUri, m.groupValues[1], key) + "\""
                    }
                else -> proxied(baseUri, line.trim(), key)
            }
        }
    }

    private fun proxied(base: URI, ref: String, key: String): String {
        val abs = try { base.resolve(ref).toString() } catch (_: Exception) { ref }
        val port = server?.localPort ?: 0
        return "http://127.0.0.1:$port/p?k=$key&u=" + URLEncoder.encode(abs, "UTF-8")
    }

    private fun writeStatus(out: OutputStream, code: Int, msg: String, headers: Map<String, String>, len: Long) {
        val sb = StringBuilder("HTTP/1.1 $code $msg\r\n")
        headers.forEach { (k, v) -> sb.append("$k: $v\r\n") }
        if (len >= 0) sb.append("Content-Length: $len\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
            if (sb.length > 16_384) return sb.toString()
        }
    }
}
