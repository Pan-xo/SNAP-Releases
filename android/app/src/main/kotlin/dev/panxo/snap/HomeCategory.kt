package dev.panxo.snap

/** Home views over the catalog SNAP already fetches. */
internal enum class HomeCategory(val label: String, val shelves: List<MalRail>) {
    ALL("All", MalRail.entries),
    SERIES("Series", listOf(MalRail.TOP_TV, MalRail.AIRING, MalRail.POPULAR, MalRail.TOP_RATED, MalRail.UPCOMING)),
    MOVIES("Movies", listOf(MalRail.TOP_MOVIES, MalRail.POPULAR, MalRail.TOP_RATED, MalRail.UPCOMING)),
    SEASONAL("Seasonal", listOf(MalRail.THIS_SEASON)),
    UPCOMING("Upcoming", listOf(MalRail.UPCOMING)),
    SPECIALS("Specials & OVAs", listOf(MalRail.TOP_SPECIALS, MalRail.TOP_OVAS, MalRail.THIS_SEASON));

    fun matches(shelf: MalRail, anime: MalAnime): Boolean {
        if (shelf !in shelves) return false
        // Older cached rows can use the ranking's guaranteed type.
        return when (this) {
            ALL, SEASONAL -> true
            UPCOMING -> anime.upcoming || shelf == MalRail.UPCOMING
            SPECIALS -> anime.mediaType in setOf("special", "tv_special", "ova") ||
                anime.mediaType.isBlank() && shelf in setOf(MalRail.TOP_SPECIALS, MalRail.TOP_OVAS)
            SERIES -> anime.mediaType == "tv" || anime.mediaType == "ona" && anime.episodes > 1 ||
                anime.mediaType.isBlank() && shelf == MalRail.TOP_TV
            MOVIES -> anime.mediaType == "movie" || anime.mediaType.isBlank() && shelf == MalRail.TOP_MOVIES
        }
    }
}
