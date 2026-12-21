// use an integer for version numbers
version = 13.5


cloudstream {
    language = "mx"
    // All of these properties are optional, you can safely remove them

    description = "Peliculas, series, animes y cartoons en Español y Español Latio"
    authors = listOf("T4sabio")

    /**
     * Status int as the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta only
     * */
    status = 1 // will be 3 if unspecified
    tvTypes = listOf(
        "Movie",
        "TvSeries",
        "Anime",
        "Cartoon",
    )

    iconUrl = "https://raw.githubusercontent.com/T4sabio/storm-ext/master/assets/SoloLatino/iconSololatino.png"
}
