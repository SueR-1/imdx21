version = 18

cloudstream {
    authors     = listOf("SueR-1")
    language    = "en"
    description = "IMDb listeleri (Cinemeta), imdb.su / vaplayer oynatıcısı ve Türkçe kaynak köprüsü ile film ve dizi izle"

    /**
     * Status int as the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta only
    **/
    status  = 1
    tvTypes = listOf("Movie", "TvSeries")
    iconUrl = "https://www.google.com/s2/favicons?sz=64&domain=imdb.com"
}