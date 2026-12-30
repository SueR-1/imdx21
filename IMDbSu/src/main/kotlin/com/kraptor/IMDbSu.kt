package com.kraptor

import android.util.Log
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLDecoder
import java.net.URLEncoder
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.*

/**
 * Meta veri: Cinemeta (IMDb ID tabanlı, açık API).
 * Video: imdb.su ile aynı servis olan vaplayer.ru gömülü oynatıcısı.
 */
class IMDbSu : MainAPI() {
    override var mainUrl              = "https://www.imdb.su"
    override var name                 = "IMDb.su"
    override val hasMainPage          = true
    override var lang                 = "en"
    override val hasQuickSearch       = false
    override val supportedTypes       = setOf(TvType.Movie, TvType.TvSeries)

    private val meta     = "https://v3-cinemeta.strem.io"
    private val catalogs = "https://cinemeta-catalogs.strem.io"

    // data = katalog yolu
    override val mainPage = mainPageOf(
        "$catalogs/top/catalog/movie/top.json"                  to "Popüler Filmler",
        "$catalogs/top/catalog/series/top.json"                 to "Popüler Diziler",
        "$catalogs/imdbRating/catalog/movie/imdbRating.json"    to "IMDb Puanı Yüksek Filmler",
        "$catalogs/imdbRating/catalog/series/imdbRating.json"   to "IMDb Puanı Yüksek Diziler"
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Catalog(@JsonProperty("metas") val metas: List<Meta>? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class MetaResponse(@JsonProperty("meta") val meta: Meta? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Meta(
        @JsonProperty("imdb_id") val imdbId: String? = null,
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("type") val type: String? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("background") val background: String? = null,
        @JsonProperty("description") val description: String? = null,
        @JsonProperty("year") val year: String? = null,
        @JsonProperty("releaseInfo") val releaseInfo: String? = null,
        @JsonProperty("imdbRating") val imdbRating: String? = null,
        @JsonProperty("runtime") val runtime: String? = null,
        @JsonProperty("genre") val genre: List<String>? = null,
        @JsonProperty("cast") val cast: List<String>? = null,
        @JsonProperty("videos") val videos: List<Video>? = null,
        @JsonProperty("trailerStreams") val trailerStreams: List<Trailer>? = null,
    ) {
        val imdb get() = imdbId ?: id
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Video(
        @JsonProperty("season") val season: Int? = null,
        @JsonProperty("episode") val episode: Int? = null,
        @JsonProperty("number") val number: Int? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("thumbnail") val thumbnail: String? = null,
        @JsonProperty("overview") val overview: String? = null,
        @JsonProperty("firstAired") val released: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Trailer(@JsonProperty("ytId") val ytId: String? = null)

    // url biçimi: https://www.imdb.su/title/tt1234567?t=movie|series
    private fun Meta.toSearchResult(): SearchResponse? {
        val imdb  = imdb ?: return null
        val title = name ?: return null
        val isTv  = type == "series"
        val href  = "$mainUrl/title/$imdb?t=${if (isTv) "series" else "movie"}"
        return if (isTv) newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = poster }
        else newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = poster }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val skip = (page - 1) * 50
        val url  = request.data.removeSuffix(".json").let { if (skip > 0) "$it/skip=$skip.json" else "$it.json" }
        val home = app.get(url).parsedSafe<Catalog>()?.metas.orEmpty().mapNotNull { it.toSearchResult() }
        return newHomePageResponse(request.name, home)
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        if (page > 1) return newSearchResponseList(emptyList(), hasNext = false)
        val q = query.trim().replace(" ", "%20")
        val movies = app.get("$meta/catalog/movie/top/search=$q.json").parsedSafe<Catalog>()?.metas.orEmpty()
        val series = app.get("$meta/catalog/series/top/search=$q.json").parsedSafe<Catalog>()?.metas.orEmpty()
        val list   = (movies + series).mapNotNull { it.toSearchResult() }
        return newSearchResponseList(list, hasNext = false)
    }

    override suspend fun load(url: String): LoadResponse? {
        Log.d(name, "Load aşaması: $url")
        val imdb = Regex("""tt\d+""").find(url)?.value ?: return null
        val hint = url.substringAfter("t=", "")

        // Önce ipucundaki tür, olmazsa diğeri denenir.
        val types = if (hint == "series") listOf("series", "movie") else listOf("movie", "series")
        var type = types.first()
        var m: Meta? = null
        for (t in types) {
            m = app.get("$meta/meta/$t/$imdb.json").parsedSafe<MetaResponse>()?.meta
            if (m?.name != null) { type = t; break }
        }
        val info  = m?.takeIf { it.name != null } ?: return null
        val title = info.name ?: return null

        val year   = (info.year ?: info.releaseInfo)?.take(4)?.toIntOrNull()
        val actors = info.cast.orEmpty().map { Actor(it) }
        val trailer = info.trailerStreams?.firstOrNull()?.ytId?.let { "https://www.youtube.com/watch?v=$it" }
        val duration = info.runtime?.filter { it.isDigit() }?.toIntOrNull()

        return if (type == "series") {
            val episodes = info.videos.orEmpty()
                .filter { (it.season ?: 0) > 0 && (it.episode ?: it.number) != null }
                .map { v ->
                    val ep = (v.episode ?: v.number)!!
                    newEpisode("$VAPLAYER/embed/tv/$imdb/${v.season}/$ep${meta(title, year)}") {
                        this.name        = v.name ?: v.title ?: "Bölüm $ep"
                        this.season      = v.season
                        this.episode     = ep
                        this.posterUrl   = v.thumbnail
                        this.description = v.overview
                        addDate(v.released?.take(10))
                    }
                }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl           = info.poster
                this.backgroundPosterUrl = info.background
                this.plot                = info.description
                this.year                = year
                this.tags                = info.genre
                this.score               = Score.from10(info.imdbRating)
                this.duration            = duration
                addActors(actors)
                addTrailer(trailer)
                addImdbId(imdb)
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, "$VAPLAYER/embed/movie/$imdb${meta(title, year)}") {
                this.posterUrl           = info.poster
                this.backgroundPosterUrl = info.background
                this.plot                = info.description
                this.year                = year
                this.tags                = info.genre
                this.score               = Score.from10(info.imdbRating)
                this.duration            = duration
                addActors(actors)
                addTrailer(trailer)
                addImdbId(imdb)
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        Log.d(name, "loadLinks: $data")
        val base  = data.substringBefore("#")
        val frag  = data.substringAfter("#", "")
        val title = Regex("(?:^|&)t=([^&]*)").find(frag)?.groupValues?.get(1)
            ?.let { URLDecoder.decode(it, "UTF-8") }.orEmpty()
        val year  = Regex("(?:^|&)y=(\\d{4})").find(frag)?.groupValues?.get(1)?.toIntOrNull()

        loadSubtitles(base, subtitleCallback)

        // Türkçe dublaj/altyazı için kurulu diğer Türkçe eklentilere sor (köprü) ve vaplayer ile paralel çalış.
        val ok = coroutineScope {
            val bridge = async { runCatching { loadBridge(base, title, year, subtitleCallback, callback) }.getOrDefault(false) }
            val own    = loadExtractor(base, "$mainUrl/", subtitleCallback, callback)
            bridge.await() || own
        }
        return ok
    }

    private fun meta(title: String, year: Int?): String =
        "#t=" + URLEncoder.encode(title, "UTF-8") + (year?.let { "&y=$it" } ?: "")

    private fun norm(s: String) = s.lowercase()
        .replace('ı', 'i').replace('ş', 's').replace('ğ', 'g').replace('ü', 'u').replace('ö', 'o').replace('ç', 'c')
        .filter { it.isLetterOrDigit() }

    private val bridgeNames = listOf(
        "UgurFilm", "Dizilla", "DiziYou", "SetFilmIzle", "SinemaCX", "HDFilmCehennemi",
        "FullHDFilmizlesene", "FullHDFilm", "WebteIzle", "FilmMakinesi", "JetFilmizle", "DiziPal"
    )

    /** Kurulu Türkçe eklentilerde başlıkla arar, eşleşenin linklerini "[TR] Eklenti" öneki ile ekler. */
    private suspend fun loadBridge(
        base: String, title: String, year: Int?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (title.isBlank()) return false
        val tv = Regex("/tv/tt\\d+/(\\d+)/(\\d+)").find(base)
        val season  = tv?.groupValues?.get(1)?.toIntOrNull()
        val episode = tv?.groupValues?.get(2)?.toIntOrNull()
        val want = norm(title)

        Log.d(name, "Kurulu tüm sağlayıcılar: ${APIHolder.allProviders.joinToString { it.name }}")
        val bridgeNorm = bridgeNames.map { norm(it) }
        val providers = APIHolder.allProviders.filter { p -> p.name != name && norm(p.name) in bridgeNorm }
        Log.d(name, "Köprü sağlayıcıları: ${providers.joinToString { it.name }.ifEmpty { "(kurulu yok)" }}")

        var found = false
        coroutineScope {
            providers.map { p ->
                async {
                    withTimeoutOrNull(40_000L) {
                        try {
                            val results = p.search(title, 1)?.items.orEmpty()
                            Log.d(name, "Köprü arama ${p.name}: '$title' -> ${results.size} sonuç ${results.take(4).joinToString(prefix = "[", postfix = "]") { it.name }}")
                            val hit = results.firstOrNull {
                                val n = norm(it.name); n == want || n.startsWith(want) || want.startsWith(n) && n.length > 3 ||
                                    want.length > 4 && n.contains(want)
                            } ?: run {
                                Log.d(name, "Köprü eşleşme yok: ${p.name}")
                                return@withTimeoutOrNull
                            }
                            val resp = p.load(hit.url) ?: return@withTimeoutOrNull
                            val target: String? = when (resp) {
                                is MovieLoadResponse -> resp.dataUrl
                                is TvSeriesLoadResponse ->
                                    resp.episodes.firstOrNull { it.season == season && it.episode == episode }?.data
                                else -> null
                            }
                            if (target == null) return@withTimeoutOrNull
                            Log.d(name, "Köprü eşleşti: ${p.name} -> ${hit.name}")

                            suspend fun run(url: String, tag: String) {
                                try {
                                    p.loadLinks(url, false, subtitleCallback) { link ->
                                        found = true
                                        callback(
                                            runBlocking {
                                                newExtractorLink(
                                                    source = "[TR $tag] ${p.name} · ${link.source}",
                                                    name   = "[TR $tag] ${p.name} · ${link.name}",
                                                    url    = link.url,
                                                    type   = link.type
                                                ) {
                                                    this.quality       = link.quality
                                                    this.referer       = link.referer
                                                    this.headers       = link.headers
                                                    this.extractorData = link.extractorData
                                                }
                                            }
                                        )
                                    }
                                } catch (e: Exception) {
                                    Log.d(name, "Köprü hatası ${p.name} ($tag): ${e.message}")
                                }
                            }

                            // FullHDFilm: varsayılan sayfa Türkçe altyazılı, ?page=2 Türkçe dublaj.
                            if (p.name.equals("FullHDFilm", true) && target.startsWith("http") && !target.contains("?")) {
                                run(target, "Altyazılı")
                                run("$target?page=2", "Dublaj")
                            } else {
                                run(target, "")
                            }
                        } catch (e: Exception) {
                            Log.d(name, "Köprü hatası ${p.name}: ${e.message}")
                        }
                    }
                }
            }.awaitAll()
        }
        return found
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SubList(@JsonProperty("subtitles") val subtitles: List<Sub>? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Sub(
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("lang") val lang: String? = null,
    )

    // Stremio'nun açık OpenSubtitles servisinden Türkçe (ve İngilizce) altyazılar.
    private suspend fun loadSubtitles(data: String, subtitleCallback: (SubtitleFile) -> Unit) {
        try {
            val id  = Regex("""tt\d+""").find(data)?.value ?: return
            val tv  = Regex("""/tv/tt\d+/(\d+)/(\d+)""").find(data)
            val key = if (tv != null) "series/$id:${tv.groupValues[1]}:${tv.groupValues[2]}" else "movie/$id"
            val subs = app.get("https://opensubtitles-v3.strem.io/subtitles/$key.json", timeout = 15)
                .parsedSafe<SubList>()?.subtitles.orEmpty()

            val wanted = mapOf("tur" to "Türkçe", "eng" to "English")
            wanted.forEach { (code, label) ->
                subs.filter { it.lang == code && !it.url.isNullOrBlank() }
                    .take(if (code == "tur") 5 else 2)
                    .forEachIndexed { i, sub ->
                        subtitleCallback(newSubtitleFile("$label ${i + 1}", sub.url!!))
                    }
            }
        } catch (e: Exception) {
            Log.d(name, "Altyazı alınamadı: ${e.message}")
        }
    }

    companion object {
        const val VAPLAYER = "https://vaplayer.ru"
    }
}
