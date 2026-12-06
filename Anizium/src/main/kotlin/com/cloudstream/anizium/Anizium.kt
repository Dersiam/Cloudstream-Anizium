package com.cloudstream.anizium

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import java.util.Calendar
import java.util.TimeZone
import kotlin.random.Random

class Anizium : MainAPI() {
    override var mainUrl = "https://anizium.co"
    override var name = "Anizium"
    override val hasMainPage = true
    override var lang = "tr"
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    private val apiUrl = "https://api.anizium.co"
    private val embedHost = "https://x.anizium.co"
    private val tokenKey = "hlxjl1c2w281ax473rt1ofgrvhyjvi"

    private fun getIstanbulDay(): String {
        val days = arrayOf("sunday", "monday", "tuesday", "wednesday", "thursday", "friday", "saturday")
        val cal = Calendar.getInstance(TimeZone.getTimeZone("Europe/Istanbul"))
        return days[cal.get(Calendar.DAY_OF_WEEK) - 1]
    }

    private fun xorEncryptHex(text: String, key: String): String {
        val sb = StringBuilder(text.length * 2)
        for (i in text.indices) {
            val code = text[i].code xor key[i % key.length].code
            val hex = code.toString(16)
            if (hex.length < 2) sb.append('0')
            sb.append(hex)
        }
        return sb.toString()
    }

    private fun generateCfControl(): String {
        val key = "${tokenKey}_${getIstanbulDay()}"
        val chars = "abcdefghijklmnopqrstuvwxyz0123456789"
        val randomKey = (1..6).map { chars[Random.nextInt(chars.length)] }.joinToString("")
        val payload = "{\"$randomKey\":${System.currentTimeMillis()}}"
        return xorEncryptHex(payload, key)
    }

    private fun apiHeaders(): Map<String, String> = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
        "Origin" to mainUrl,
        "Referer" to "$mainUrl/",
        "Cf-Control" to generateCfControl(),
        "device" to "browser",
        "language" to "tr",
        "site" to "main"
    )

    override val mainPage = mainPageOf(
        "$apiUrl/page/home#settlement_top" to "Öne Çıkanlar",
        "$apiUrl/page/home#settlement_middle" to "Popüler Animeler",
        "$apiUrl/page/home#settlement_lower" to "Yeni Eklenenler",
        "$apiUrl/page/home#special_list" to "Özel Listeler"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val parts = request.data.split("#")
        val url = parts[0]
        val section = parts.getOrNull(1) ?: "settlement_top"

        val res = app.get(url, headers = apiHeaders()).parsedSafe<HomeResponse>()
            ?: throw ErrorLoadingException("Anizium API yanıt vermedi")

        val items = when (section) {
            "settlement_top" -> res.settlementTop
            "settlement_middle" -> res.settlementMiddle
            "settlement_lower" -> res.settlementLower
            "special_list" -> res.specialList
            else -> res.settlementTop
        }.orEmpty().mapNotNull { it.toSearchResponse() }

        return newHomePageResponse(request.name, items, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        val res = app.get(
            "$apiUrl/page/search",
            params = mapOf("value" to query),
            headers = apiHeaders()
        ).parsedSafe<SearchPageResponse>() ?: return emptyList()

        return res.page?.data.orEmpty().mapNotNull { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse {
        val id = url.substringAfterLast("/").substringBefore("?")
        val res = app.get("$apiUrl/anime/get?id=$id", headers = apiHeaders())
            .parsedSafe<AnimeGetResponse>()
            ?: throw ErrorLoadingException("Anime detayları yüklenemedi")

        val anime = res.data ?: throw ErrorLoadingException("Anime bulunamadı")
        val title = anime.name ?: "Bilinmeyen Anime"
        val poster = anime.poster ?: anime.banner
        val backdrop = anime.detailsBanner ?: anime.banner
        val isMovie = anime.type == "movie"

        val episodes = mutableListOf<Episode>()
        anime.seasons.orEmpty().forEach { season ->
            val seasonNum = season.number ?: 1
            season.episodes.orEmpty().forEach { ep ->
                val epNum = ep.number ?: 1
                val epData = "$id|$seasonNum|$epNum|${ep.id ?: ""}"
                episodes.add(
                    newEpisode(epData) {
                        this.name = ep.name ?: "Bölüm $epNum"
                        this.season = seasonNum
                        this.episode = epNum
                        this.posterUrl = ep.bannerLink ?: poster
                        this.description = ep.overview
                    }
                )
            }
        }

        return if (isMovie && episodes.size <= 1) {
            val movieData = episodes.firstOrNull()?.data ?: "$id|1|1|"
            newMovieLoadResponse(title, url, TvType.AnimeMovie, movieData) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = anime.overview
                this.year = anime.releaseYear?.toIntOrNull()
                this.tags = anime.genre?.mapNotNull { it.name }
            }
        } else {
            newAnimeLoadResponse(title, url, TvType.Anime) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = anime.overview
                this.year = anime.releaseYear?.toIntOrNull()
                this.tags = anime.genre?.mapNotNull { it.name }
                addEpisodes(DubStatus.Subbed, episodes)
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.split("|")
        val animeId = parts.getOrNull(0) ?: return false
        val season = parts.getOrNull(1) ?: "1"
        val episode = parts.getOrNull(2) ?: "1"

        val embedUrl = "$embedHost/embed?site=main&lang=tr&id=$animeId&season=$season&episode=$episode"
        val html = app.get(
            embedUrl,
            headers = mapOf(
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
                "Referer" to "$mainUrl/"
            )
        ).text

        val m3u8Regex = Regex("""https?://[^"'\s<>]+\.m3u8[^"'\s<>]*""")
        var found = false
        m3u8Regex.findAll(html).forEach { match ->
            found = true
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "$name HLS",
                    url = match.value,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = "$embedHost/"
                    this.quality = Qualities.P1080.value
                }
            )
        }

        return found
    }

    private fun AnimeItem.toSearchResponse(): SearchResponse? {
        val id = this.id ?: return null
        val title = this.name ?: return null
        val itemUrl = "$mainUrl/anime/$id"
        val type = if (this.type == "movie") TvType.AnimeMovie else TvType.Anime
        return newAnimeSearchResponse(title, itemUrl, type) {
            this.posterUrl = this@toSearchResponse.poster ?: this@toSearchResponse.banner
        }
    }

    data class HomeResponse(
        @JsonProperty("success") val success: Boolean? = null,
        @JsonProperty("settlement_top") val settlementTop: List<AnimeItem>? = null,
        @JsonProperty("settlement_middle") val settlementMiddle: List<AnimeItem>? = null,
        @JsonProperty("settlement_lower") val settlementLower: List<AnimeItem>? = null,
        @JsonProperty("special_list") val specialList: List<AnimeItem>? = null
    )

    data class SearchPageResponse(
        @JsonProperty("success") val success: Boolean? = null,
        @JsonProperty("page") val page: PageData? = null
    )

    data class PageData(
        @JsonProperty("data") val data: List<AnimeItem>? = null
    )

    data class AnimeItem(
        @JsonProperty("ID") val id: String? = null,
        @JsonProperty("type") val type: String? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("banner") val banner: String? = null
    )

    data class AnimeGetResponse(
        @JsonProperty("success") val success: Boolean? = null,
        @JsonProperty("data") val data: AnimeDetail? = null
    )

    data class AnimeDetail(
        @JsonProperty("ID") val id: String? = null,
        @JsonProperty("type") val type: String? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("banner") val banner: String? = null,
        @JsonProperty("details_banner") val detailsBanner: String? = null,
        @JsonProperty("overview") val overview: String? = null,
        @JsonProperty("release_year") val releaseYear: String? = null,
        @JsonProperty("genre") val genre: List<GenreItem>? = null,
        @JsonProperty("seasons") val seasons: List<SeasonItem>? = null
    )

    data class GenreItem(
        @JsonProperty("name") val name: String? = null
    )

    data class SeasonItem(
        @JsonProperty("ID") val id: String? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("number") val number: Int? = null,
        @JsonProperty("episodes") val episodes: List<EpisodeItem>? = null
    )

    data class EpisodeItem(
        @JsonProperty("ID") val id: String? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("number") val number: Int? = null,
        @JsonProperty("overview") val overview: String? = null,
        @JsonProperty("banner_link") val bannerLink: String? = null
    )
}
