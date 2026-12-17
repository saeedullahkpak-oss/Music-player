package com.example.data.network

import android.util.Log
import com.example.data.model.RadioCategory
import com.example.data.model.RadioStation
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import java.util.concurrent.TimeUnit

private const val TAG = "RadioRepository"

data class CountryFilter(val code: String?, val label: String)
data class GenreFilter(val tag: String?, val label: String)

class RadioRepository {

    private val moshi: Moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .addInterceptor { chain ->
            val request = chain.request().newBuilder()
                .header("User-Agent", "AuraWaveAndroid/1.0")
                .build()
            chain.proceed(request)
        }
        .build()

    private val mirrorUrls = listOf(
        "https://de1.api.radio-browser.info/",
        "https://fi1.api.radio-browser.info/",
        "https://at1.api.radio-browser.info/"
    )

    private fun createApi(baseUrl: String): RadioBrowserApi {
        return Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(okHttpClient)
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build()
            .create(RadioBrowserApi::class.java)
    }

    suspend fun fetchStations(
        category: RadioCategory = RadioCategory.ALL,
        query: String = "",
        countryCode: String? = null,
        genreTag: String? = null,
        slowInternetOnly: Boolean = true
    ): Result<List<RadioStation>> {
        return when (category) {
            RadioCategory.ALL -> fetchAllStations(query, countryCode, genreTag, slowInternetOnly)
            RadioCategory.PK_REGIONAL -> fetchPakistanRegionalStations(query, genreTag, slowInternetOnly)
            RadioCategory.PK_TV_NEWS -> fetchPakistanTvNewsChannels(query, slowInternetOnly)
            RadioCategory.SPORTS_CRICKET -> fetchSportsAndCricketStations(query, countryCode, genreTag, slowInternetOnly)
        }
    }

    private suspend fun fetchAllStations(
        query: String,
        countryCode: String?,
        genreTag: String?,
        slowInternetOnly: Boolean
    ): Result<List<RadioStation>> = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim().takeIf { it.isNotBlank() }
        val maxBitrate = if (slowInternetOnly) 96 else null

        for (mirror in mirrorUrls) {
            try {
                val api = createApi(mirror)
                val results = api.searchStations(
                    name = cleanQuery,
                    countryCode = countryCode,
                    tag = genreTag,
                    bitrateMax = maxBitrate,
                    order = "votes",
                    reverse = true,
                    hideBroken = true,
                    limit = 60
                ).filter { it.streamUrl.startsWith("http") }

                val sorted = sortBySlowNetPreference(results, slowInternetOnly)
                if (sorted.isNotEmpty()) {
                    return@withContext Result.success(sorted)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Radio mirror failed ($mirror): ${e.message}")
            }
        }

        val fallback = filterCuratedFallback(curatedGlobalStations, query, countryCode, genreTag, slowInternetOnly)
        if (fallback.isNotEmpty()) {
            Result.success(fallback)
        } else {
            Result.failure(IllegalStateException("Could not reach global radio directory. Check your internet connection."))
        }
    }

    private suspend fun fetchPakistanRegionalStations(
        query: String,
        regionKey: String?,
        slowInternetOnly: Boolean
    ): Result<List<RadioStation>> = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim()
        val regionKeywords = pakistanRegionKeywords[regionKey].orEmpty()

        for (mirror in mirrorUrls) {
            try {
                val api = createApi(mirror)
                val combined = coroutineScope {
                    val baseTasks = mutableListOf(
                        async { safeSearch(api, countryCode = "PK", name = cleanQuery.takeIf { it.isNotBlank() }, limit = 150) },
                        async { safeSearch(api, name = cleanQuery.ifBlank { "pakistan" }, limit = 60) }
                    )
                    if (regionKey != null) {
                        val primaryTerm = when (regionKey) {
                            "punjab" -> "lahore"
                            "islamabad" -> "islamabad"
                            "sindh" -> "karachi"
                            "kpk" -> "peshawar"
                            "balochistan" -> "quetta"
                            "ajk_gb" -> "kashmir"
                            else -> regionKey
                        }
                        baseTasks += async { safeSearch(api, name = primaryTerm, limit = 40) }
                        if (regionKey in listOf("punjabi", "pashto", "sindhi", "balochi", "saraiki")) {
                            baseTasks += async { safeSearch(api, tag = regionKey, limit = 40) }
                        }
                    } else if (cleanQuery.isBlank()) {
                        baseTasks += async { safeSearch(api, tag = "pashto", limit = 25) }
                        baseTasks += async { safeSearch(api, tag = "punjabi", limit = 25) }
                        baseTasks += async { safeSearch(api, tag = "sindhi", limit = 20) }
                    }
                    baseTasks.awaitAll().flatten()
                }

                val deduped = combined
                    .filter { it.streamUrl.startsWith("http") }
                    .distinctBy { it.stationUuid.ifBlank { it.streamUrl } }

                val filtered = deduped.filter { station ->
                    val text = "${station.name} ${station.state} ${station.tags} ${station.language} ${station.country}".lowercase()
                    val matchesQuery = cleanQuery.isBlank() || text.contains(cleanQuery.lowercase())
                    val isPakistaniOrRegional = station.countryCode.equals("PK", true) ||
                        text.contains("pakistan") ||
                        listOf("lahore", "karachi", "islamabad", "rawalpindi", "peshawar", "quetta", "multan", "faisalabad", "sindhi", "punjabi", "pashto", "balochi", "saraiki", "kashmir", "urdu")
                            .any { kw -> text.contains(kw) }
                    val matchesRegion = regionKeywords.isEmpty() ||
                        regionKeywords.any { kw -> text.contains(kw) }
                    matchesQuery && isPakistaniOrRegional && matchesRegion
                }

                val curatedMatches = curatedPakistanRegionalFallback.filter { station ->
                    val text = "${station.name} ${station.state} ${station.tags} ${station.language}".lowercase()
                    val matchesQuery = cleanQuery.isBlank() || text.contains(cleanQuery.lowercase())
                    val matchesRegion = regionKeywords.isEmpty() || regionKeywords.any { kw -> text.contains(kw) }
                    matchesQuery && matchesRegion
                }

                val merged = (filtered + curatedMatches).distinctBy { it.streamUrl }
                if (merged.isNotEmpty()) {
                    val prioritized = merged.sortedWith(
                        compareBy<RadioStation> {
                            if (it.countryCode.equals("PK", true)) 0 else 1
                        }.thenBy {
                            if (slowInternetOnly && it.bitrate in 1..64) 0 else 1
                        }.thenByDescending { it.votes }
                    )
                    return@withContext Result.success(prioritized)
                }
            } catch (e: Exception) {
                Log.w(TAG, "PK Regional mirror failed ($mirror): ${e.message}")
            }
        }

        val fallback = curatedPakistanRegionalFallback.filter { station ->
            val text = "${station.name} ${station.state} ${station.tags} ${station.language}".lowercase()
            val matchesQuery = cleanQuery.isBlank() || text.contains(cleanQuery.lowercase())
            val matchesRegion = regionKeywords.isEmpty() || regionKeywords.any { kw -> text.contains(kw) }
            matchesQuery && matchesRegion
        }
        if (fallback.isNotEmpty()) {
            Result.success(fallback)
        } else {
            Result.failure(IllegalStateException("No Pakistani regional FM stations matched this filter."))
        }
    }

    private suspend fun fetchPakistanTvNewsChannels(
        query: String,
        slowInternetOnly: Boolean
    ): Result<List<RadioStation>> = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim()
        val pkTvNewsBrands = listOf(
            "geo news", "geo", "ary news", "ary", "samaa", "dunya", "dawn news", "dawn",
            "express news", "express", "hum news", "bol news", "bol", "92 news", "92",
            "ptv news", "ptv world", "ptv parliament", "ptv", "aaj news", "aaj", "neo news", "neo",
            "24 news", "24news", "channel 24", "gnn", "public news", "capital tv", "capital",
            "abb takk", "abbtakk", "such tv", "such news", "sun news", "suno news", "aik news",
            "news one", "din news", "7 news", "waqt", "metro", "roze news", "royal news",
            "kohinoor", "khyber news", "mashriq", "vsh", "ktn news", "sindh tv", "awaz",
            "mehran", "dharti", "rohi", "city 42", "city 41", "city 21", "lahore news",
            "lahore rang", "karachi news", "discover pakistan", "bbc urdu", "voa urdu",
            "radio pakistan", "pbc", "ncac", "saut-ul-quran", "trt urdu", "news"
        )
        val excludedEntertainmentKeywords = listOf(
            "geo kahani", "geo entertainment", "geo super", "ary digital", "ary zindagi",
            "ary qtv", "ary musik", "hum tv", "hum masala", "hum sitaray", "ptv sports",
            "ptv home", "a sports", "ten sports", "green entertainment", "cartoon", "kids",
            "movie", "cinema", "drama", "music", "fm 100", "fm 101", "mast fm", "hot fm"
        )

        val iptvPlaylists = listOf(
            "https://iptv-org.github.io/iptv/countries/pk.m3u",
            "https://raw.githubusercontent.com/iptv-org/iptv/master/streams/pk.m3u",
            "https://iptv-org.github.io/iptv/categories/news.m3u",
            "https://iptv-org.github.io/iptv/languages/urd.m3u",
            "https://raw.githubusercontent.com/Free-TV/IPTV/master/playlists/playlist_pakistan.m3u8",
            "https://raw.githubusercontent.com/Rayyan98/my-curated-iptv/refs/heads/main/real_data/main_working.m3u"
        )

        val (m3uCandidates, radioBrowserCandidates) = coroutineScope {
            val m3uTask = async {
                iptvPlaylists.map { url ->
                    async { fetchM3uStations(url) }
                }.awaitAll().flatten()
            }
            val rbTask = async {
                for (mirror in mirrorUrls) {
                    try {
                        val api = createApi(mirror)
                        val rbList = coroutineScope {
                            if (cleanQuery.isNotBlank()) {
                                listOf(
                                    async { safeSearch(api, name = cleanQuery, countryCode = "PK", limit = 30) },
                                    async { safeSearch(api, name = cleanQuery, tag = "news", limit = 25) }
                                ).awaitAll().flatten()
                            } else {
                                listOf(
                                    async { safeSearch(api, countryCode = "PK", tag = "news", limit = 40) },
                                    async { safeSearch(api, name = "news", countryCode = "PK", limit = 30) },
                                    async { safeSearch(api, name = "radio pakistan", limit = 20) },
                                    async { safeSearch(api, name = "bbc urdu", limit = 15) },
                                    async { safeSearch(api, name = "urdu", tag = "news", limit = 25) },
                                    async { safeSearch(api, name = "geo", limit = 15) },
                                    async { safeSearch(api, name = "ary", limit = 15) },
                                    async { safeSearch(api, name = "samaa", limit = 15) },
                                    async { safeSearch(api, name = "dunya", limit = 15) },
                                    async { safeSearch(api, name = "dawn", limit = 15) },
                                    async { safeSearch(api, name = "express", limit = 15) },
                                    async { safeSearch(api, name = "ptv", limit = 15) },
                                    async { safeSearch(api, name = "hum", limit = 15) },
                                    async { safeSearch(api, name = "92 news", limit = 15) },
                                    async { safeSearch(api, name = "bol", limit = 15) },
                                    async { safeSearch(api, name = "aaj", limit = 15) }
                                ).awaitAll().flatten()
                            }
                        }
                        if (rbList.isNotEmpty()) return@async rbList
                    } catch (e: Exception) {
                        Log.w(TAG, "PK TV News mirror failed ($mirror): ${e.message}")
                    }
                }
                emptyList()
            }
            m3uTask.await() to rbTask.await()
        }

        val filteredM3u = m3uCandidates
            .filter { it.streamUrl.startsWith("http") }
            .distinctBy { it.streamUrl }
            .filter { station ->
                val lowerName = station.name.lowercase()
                val lowerTags = station.tags.lowercase()
                val lowerText = "$lowerName $lowerTags ${station.language.lowercase()} ${station.country.lowercase()}"
                val isExcluded = excludedEntertainmentKeywords.any { lowerName.contains(it) } &&
                    !lowerName.contains("news")
                val isNewsOrPkBrand = lowerTags.contains("news") ||
                    lowerTags.contains("legislative") ||
                    pkTvNewsBrands.any { lowerName.contains(it) }
                val isPakistanOrUrdu = station.countryCode.equals("PK", true) ||
                    lowerText.contains("pakistan") ||
                    lowerText.contains("urdu") ||
                    listOf(
                        "geo", "ary", "samaa", "dunya", "express", "dawn", "hum news",
                        "bol", "92", "ptv", "aaj", "neo", "gnn", "abbtakk", "abb takk",
                        "such", "suno news", "aik news", "khyber", "ktn", "rohi",
                        "city 42", "city 41", "city 21", "lahore news", "lahore rang"
                    ).any { lowerName.contains(it) }
                val matchesQuery = cleanQuery.isBlank() || lowerText.contains(cleanQuery.lowercase())
                !isExcluded && isNewsOrPkBrand && isPakistanOrUrdu && matchesQuery
            }

        val filteredRadio = radioBrowserCandidates
            .filter { it.streamUrl.startsWith("http") }
            .distinctBy { it.streamUrl }
            .filter { station ->
                val lowerText = "${station.name} ${station.tags} ${station.language}".lowercase()
                val isExcluded = excludedEntertainmentKeywords.any { lowerText.contains(it) } &&
                    !lowerText.contains("news")
                val hasNewsSignal = lowerText.contains("news") ||
                    lowerText.contains("talk") ||
                    lowerText.contains("radio pakistan") ||
                    lowerText.contains("pbc") ||
                    lowerText.contains("bbc urdu") ||
                    lowerText.contains("voa") ||
                    listOf("geo", "ary", "samaa", "dunya", "dawn", "express", "ptv", "92", "bol", "hum", "aaj")
                        .any { lowerText.contains(it) }
                val isPkOrUrdu = station.countryCode.equals("PK", true) ||
                    lowerText.contains("pakistan") ||
                    lowerText.contains("urdu")
                val matchesQuery = cleanQuery.isBlank() || lowerText.contains(cleanQuery.lowercase())
                !isExcluded && hasNewsSignal && isPkOrUrdu && matchesQuery
            }

        val curatedMatches = filterCuratedFallback(
            curatedPakistanNewsFallback,
            cleanQuery,
            null,
            null,
            false
        )

        val allCandidates = (filteredM3u + filteredRadio + curatedMatches)
            .distinctBy { it.streamUrl }
            .distinctBy { it.stationUuid.ifBlank { it.streamUrl } }

        val verifiedLiveUrls = probeLiveStreams(allCandidates.take(60))
            .map { it.streamUrl }
            .toSet()

        if (allCandidates.isNotEmpty()) {
            val prioritized = allCandidates.sortedWith(
                compareBy<RadioStation> { station ->
                    if (station.streamUrl in verifiedLiveUrls) 0 else 1
                }.thenBy { station ->
                    val name = station.name.lowercase()
                    val isTopPkTv = listOf(
                        "geo news", "ary news", "samaa", "dunya", "express news",
                        "dawn news", "hum news", "92 news", "ptv news", "ptv world",
                        "aaj news", "bol news", "neo news", "24 news", "gnn",
                        "public news", "capital tv", "abb takk", "suno news", "aik news"
                    ).any { name.contains(it) }
                    when {
                        isTopPkTv -> 0
                        station.streamUrl.contains(".m3u8", ignoreCase = true) -> 1
                        name.contains("radio pakistan") || name.contains("pbc") || name.contains("bbc") -> 2
                        station.countryCode.equals("PK", true) -> 3
                        else -> 4
                    }
                }.thenBy {
                    if (slowInternetOnly && it.bitrate in 1..64) 0 else 1
                }.thenByDescending { it.votes }
            )
            Result.success(prioritized)
        } else {
            Result.failure(IllegalStateException("Could not load Pakistani TV & News channels."))
        }
    }

    private suspend fun fetchM3uStations(playlistUrl: String): List<RadioStation> = withContext(Dispatchers.IO) {
        runCatching {
            val req = okhttp3.Request.Builder()
                .url(playlistUrl)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
                )
                .build()
            okHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching emptyList()
                val body = resp.body?.string().orEmpty()
                parseM3uContent(body, playlistUrl)
            }
        }.getOrDefault(emptyList())
    }

    private fun parseM3uContent(content: String, sourceUrl: String): List<RadioStation> {
        if (content.isBlank()) return emptyList()
        val stations = mutableListOf<RadioStation>()
        var pendingName = ""
        var pendingTvgId = ""
        var pendingLogo = ""
        var pendingGroup = ""
        var pendingLanguage = ""

        val tvgIdRegex = Regex("""tvg-id="([^"]*)"""")
        val logoRegex = Regex("""tvg-logo="([^"]*)"""")
        val groupRegex = Regex("""group-title="([^"]*)"""")
        val langRegex = Regex("""tvg-language="([^"]*)"""")
        val isPkSource = sourceUrl.contains("pk.m3u", ignoreCase = true) ||
            sourceUrl.contains("pakistan", ignoreCase = true) ||
            sourceUrl.contains("main_working", ignoreCase = true)

        content.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            when {
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    pendingTvgId = tvgIdRegex.find(line)?.groupValues?.getOrNull(1).orEmpty()
                    pendingLogo = logoRegex.find(line)?.groupValues?.getOrNull(1).orEmpty()
                    pendingGroup = groupRegex.find(line)?.groupValues?.getOrNull(1).orEmpty()
                    pendingLanguage = langRegex.find(line)?.groupValues?.getOrNull(1).orEmpty()
                    pendingName = line.substringAfterLast(',', "").trim()
                        .replace(Regex("""\s*\(\d+p\)|\s*\[Geo-blocked]|\s*\[Not 24/7]""", RegexOption.IGNORE_CASE), "")
                        .trim()
                }
                line.startsWith("#") || line.isBlank() -> Unit
                line.startsWith("http://", ignoreCase = true) || line.startsWith("https://", ignoreCase = true) -> {
                    val cleanName = pendingName.ifBlank { "Pakistani News Live" }
                    val isPkChannel = isPkSource ||
                        pendingTvgId.substringBefore('@').endsWith(".pk", ignoreCase = true)
                    val cleanTags = listOfNotNull(
                        pendingGroup.takeIf { it.isNotBlank() },
                        "tv news",
                        "audio"
                    ).joinToString(",")
                    stations += RadioStation(
                        stationUuid = "pktv_${line.hashCode().toUInt()}",
                        name = cleanName,
                        urlResolved = line,
                        url = line,
                        country = if (isPkChannel) "Pakistan" else "Pakistan / Urdu",
                        countryCode = if (isPkChannel) "PK" else "",
                        state = "Live TV Audio",
                        language = pendingLanguage.ifBlank { "urdu" },
                        tags = cleanTags,
                        bitrate = 64,
                        codec = if (line.contains(".m3u8", ignoreCase = true)) "HLS" else "STREAM",
                        favicon = pendingLogo,
                        votes = 9000,
                        isCuratedFallback = false
                    )
                    pendingName = ""
                    pendingTvgId = ""
                    pendingLogo = ""
                    pendingGroup = ""
                    pendingLanguage = ""
                }
            }
        }
        return stations
    }

    private suspend fun probeLiveStreams(candidates: List<RadioStation>): List<RadioStation> = coroutineScope {
        if (candidates.isEmpty()) return@coroutineScope emptyList()
        val probeClient = okHttpClient.newBuilder()
            .connectTimeout(3500, TimeUnit.MILLISECONDS)
            .readTimeout(3500, TimeUnit.MILLISECONDS)
            .callTimeout(4000, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        candidates.map { station ->
            async(Dispatchers.IO) {
                val reachable = runCatching {
                    val req = okhttp3.Request.Builder()
                        .url(station.streamUrl)
                        .header(
                            "User-Agent",
                            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
                        )
                        .build()
                    probeClient.newCall(req).execute().use { resp ->
                        val contentType = resp.header("Content-Type")?.lowercase().orEmpty()
                        resp.isSuccessful && !contentType.contains("text/html")
                    }
                }.getOrDefault(false)
                if (reachable) station else null
            }
        }.awaitAll().filterNotNull()
    }

    private suspend fun fetchSportsAndCricketStations(
        query: String,
        countryCode: String?,
        sportTag: String?,
        slowInternetOnly: Boolean
    ): Result<List<RadioStation>> = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim()
        val maxBitrate = if (slowInternetOnly) 128 else null

        for (mirror in mirrorUrls) {
            try {
                val api = createApi(mirror)
                val combined = coroutineScope {
                    when {
                        cleanQuery.isNotBlank() -> listOf(
                            async { safeSearch(api, name = cleanQuery, countryCode = countryCode, tag = sportTag ?: "sports", bitrateMax = maxBitrate, limit = 40) },
                            async { safeSearch(api, name = cleanQuery, countryCode = countryCode, limit = 30) }
                        ).awaitAll().flatten()

                        sportTag == "cricket" -> listOf(
                            async { safeSearch(api, name = "cricket", countryCode = countryCode, limit = 40) },
                            async { safeSearch(api, tag = "cricket", countryCode = countryCode, limit = 40) },
                            async { safeSearch(api, name = "talksport", countryCode = countryCode, limit = 15) }
                        ).awaitAll().flatten()

                        sportTag != null -> listOf(
                            async { safeSearch(api, tag = sportTag, countryCode = countryCode, bitrateMax = maxBitrate, limit = 50) },
                            async { safeSearch(api, name = sportTag, countryCode = countryCode, limit = 30) }
                        ).awaitAll().flatten()

                        else -> listOf(
                            async { safeSearch(api, name = "cricket", countryCode = countryCode, limit = 35) },
                            async { safeSearch(api, tag = "cricket", countryCode = countryCode, limit = 35) },
                            async { safeSearch(api, countryCode = countryCode, tag = "sports", bitrateMax = maxBitrate, limit = 50) },
                            async { safeSearch(api, countryCode = countryCode, tag = "football", bitrateMax = maxBitrate, limit = 30) }
                        ).awaitAll().flatten()
                    }
                }

                val liveStreams = combined
                    .filter { it.streamUrl.startsWith("http") }
                    .distinctBy { it.stationUuid.ifBlank { it.streamUrl } }

                val fallbackSports = filterCuratedFallback(
                    curatedSportsFallback,
                    cleanQuery,
                    countryCode,
                    sportTag,
                    false
                )

                val merged = (liveStreams + fallbackSports)
                    .distinctBy { it.streamUrl }

                if (merged.isNotEmpty()) {
                    val prioritized = merged.sortedWith(
                        compareBy<RadioStation> { station ->
                            val text = "${station.name} ${station.tags}".lowercase()
                            when {
                                text.contains("cricket") -> 0
                                station.countryCode.equals("PK", true) || station.countryCode.equals("IN", true) -> 1
                                text.contains("talksport") || text.contains("5 live") -> 2
                                text.contains("football") || text.contains("soccer") -> 3
                                else -> 4
                            }
                        }.thenBy {
                            if (slowInternetOnly && it.bitrate in 1..64) 0 else 1
                        }.thenByDescending { it.votes }
                    )
                    return@withContext Result.success(prioritized)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Sports & Cricket mirror failed ($mirror): ${e.message}")
            }
        }

        val fallback = filterCuratedFallback(curatedSportsFallback, cleanQuery, countryCode, sportTag, false)
        if (fallback.isNotEmpty()) {
            Result.success(fallback)
        } else {
            Result.failure(IllegalStateException("Could not load Cricket & Sports radio right now."))
        }
    }

    private suspend fun safeSearch(
        api: RadioBrowserApi,
        name: String? = null,
        countryCode: String? = null,
        tag: String? = null,
        bitrateMax: Int? = null,
        limit: Int = 30
    ): List<RadioStation> {
        return runCatching {
            api.searchStations(
                name = name,
                countryCode = countryCode,
                tag = tag,
                bitrateMax = bitrateMax,
                order = "votes",
                reverse = true,
                hideBroken = true,
                limit = limit
            )
        }.getOrDefault(emptyList())
    }

    private fun sortBySlowNetPreference(
        list: List<RadioStation>,
        slowInternetOnly: Boolean
    ): List<RadioStation> {
        return if (slowInternetOnly) {
            list.sortedWith(
                compareBy<RadioStation> {
                    when {
                        it.bitrate in 1..64 -> 0
                        it.bitrate in 65..96 -> 1
                        it.bitrate == 0 -> 2
                        else -> 3
                    }
                }.thenByDescending { it.votes }
            )
        } else {
            list
        }
    }

    private fun filterCuratedFallback(
        source: List<RadioStation>,
        query: String,
        countryCode: String?,
        genreTag: String?,
        slowInternetOnly: Boolean
    ): List<RadioStation> {
        return source.filter { station ->
            val matchesQuery = query.isBlank() ||
                station.name.contains(query, ignoreCase = true) ||
                station.country.contains(query, ignoreCase = true) ||
                station.tags.contains(query, ignoreCase = true)
            val matchesCountry = countryCode == null ||
                station.countryCode.equals(countryCode, ignoreCase = true)
            val matchesTag = genreTag == null ||
                station.tags.contains(genreTag, ignoreCase = true) ||
                station.name.contains(genreTag, ignoreCase = true) ||
                station.language.contains(genreTag, ignoreCase = true)
            val matchesBitrate = !slowInternetOnly || station.bitrate <= 96
            matchesQuery && matchesCountry && matchesTag && matchesBitrate
        }
    }

    companion object {
        val countryFilters = listOf(
            CountryFilter(null, "Worldwide"),
            CountryFilter("PK", "Pakistan"),
            CountryFilter("IN", "India"),
            CountryFilter("AF", "Afghanistan"),
            CountryFilter("AE", "UAE"),
            CountryFilter("SA", "Saudi Arabia"),
            CountryFilter("TR", "Turkey"),
            CountryFilter("GB", "UK"),
            CountryFilter("AU", "Australia"),
            CountryFilter("US", "USA")
        )

        val genreFilters = listOf(
            GenreFilter(null, "All Genres"),
            GenreFilter("pop", "Pop"),
            GenreFilter("lofi", "Lo-Fi"),
            GenreFilter("chill", "Chill"),
            GenreFilter("bollywood", "Bollywood"),
            GenreFilter("urdu", "Urdu"),
            GenreFilter("pashto", "Pashto"),
            GenreFilter("arabic", "Arabic"),
            GenreFilter("news", "World News"),
            GenreFilter("classical", "Classical")
        )

        val sportSubFilters = listOf(
            GenreFilter(null, "All Sports"),
            GenreFilter("cricket", "Cricket"),
            GenreFilter("football", "Football"),
            GenreFilter("sports", "Talk & Live")
        )

        val pakistanRegionFilters = listOf(
            GenreFilter(null, "All Pakistan"),
            GenreFilter("punjab", "Punjab"),
            GenreFilter("islamabad", "Islamabad / RWP"),
            GenreFilter("sindh", "Sindh / Karachi"),
            GenreFilter("kpk", "KPK / Peshawar"),
            GenreFilter("balochistan", "Balochistan / Quetta"),
            GenreFilter("ajk_gb", "AJK & Gilgit"),
            GenreFilter("punjabi", "Punjabi"),
            GenreFilter("pashto", "Pashto"),
            GenreFilter("sindhi", "Sindhi"),
            GenreFilter("balochi", "Balochi"),
            GenreFilter("saraiki", "Saraiki")
        )

        private val pakistanRegionKeywords = mapOf(
            "punjab" to listOf("punjab", "lahore", "multan", "faisalabad", "gujranwala", "sialkot", "bahawalpur", "sargodha", "rawalpindi", "sahiwal", "punjabi", "saraiki"),
            "islamabad" to listOf("islamabad", "rawalpindi", "pothohar", "potohar", "capital", "fm 101"),
            "sindh" to listOf("sindh", "karachi", "hyderabad", "sukkur", "larkana", "nawabshah", "sindhi", "apna karachi", "hot fm"),
            "kpk" to listOf("kpk", "khyber", "pakhtunkhwa", "peshawar", "mardan", "swat", "abbottabad", "hazara", "kohat", "bannu", "chitral", "pashto", "pukhto", "hindko", "mashal", "buraq"),
            "balochistan" to listOf("balochistan", "quetta", "gwadar", "turbat", "khuzdar", "zhob", "balochi", "brahui", "bolan", "chiltan"),
            "ajk_gb" to listOf("kashmir", "azad", "ajk", "mirpur", "muzaffarabad", "gilgit", "baltistan", "skardu", "hunza", "shina", "balti", "fm 93"),
            "punjabi" to listOf("punjabi", "punjab", "lahore", "bhangra", "saraiki"),
            "pashto" to listOf("pashto", "pukhto", "pakhto", "peshawar", "khyber", "kpk", "afghan"),
            "sindhi" to listOf("sindhi", "sindh", "karachi", "hyderabad", "sukkur"),
            "balochi" to listOf("balochi", "baloch", "quetta", "gwadar"),
            "saraiki" to listOf("saraiki", "seraiki", "multan", "bahawalpur", "dera")
        )

        val curatedGlobalStations = listOf(
            RadioStation(
                stationUuid = "curated-somafm-groovesalad-64",
                name = "SomaFM Groove Salad (Low-Bitrate)",
                urlResolved = "https://ice2.somafm.com/groovesalad-64-aac",
                country = "United States",
                countryCode = "US",
                language = "english",
                tags = "ambient,chill,lofi,downtempo",
                bitrate = 64,
                codec = "AAC+",
                votes = 9500,
                isCuratedFallback = true
            ),
            RadioStation(
                stationUuid = "curated-somafm-lush-64",
                name = "SomaFM Lush Vocals (64k)",
                urlResolved = "https://ice2.somafm.com/lush-64-aac",
                country = "United States",
                countryCode = "US",
                language = "english",
                tags = "chill,vocals,electronic,indie",
                bitrate = 64,
                codec = "AAC+",
                votes = 8200,
                isCuratedFallback = true
            ),
            RadioStation(
                stationUuid = "curated-radioparadise-mellow-64",
                name = "Radio Paradise Mellow Mix (64k)",
                urlResolved = "https://stream.radioparadise.com/mellow-64",
                country = "Global",
                countryCode = "US",
                language = "english",
                tags = "rock,acoustic,chill,eclectic",
                bitrate = 64,
                codec = "AAC",
                votes = 9100,
                isCuratedFallback = true
            ),
            RadioStation(
                stationUuid = "curated-somafm-defcon-32",
                name = "SomaFM DEF CON Radio (Ultra-Low 32k)",
                urlResolved = "https://ice2.somafm.com/defcon-32-aac",
                country = "United States",
                countryCode = "US",
                language = "english",
                tags = "electronic,lofi,ambient",
                bitrate = 32,
                codec = "AAC+",
                votes = 7400,
                isCuratedFallback = true
            ),
            RadioStation(
                stationUuid = "curated-bbc-world",
                name = "BBC World Service",
                urlResolved = "https://stream.live.vc.bbcmedia.co.uk/bbc_world_service",
                country = "United Kingdom",
                countryCode = "GB",
                language = "english",
                tags = "news,world,talk",
                bitrate = 56,
                codec = "MP3",
                votes = 9800,
                isCuratedFallback = true
            ),
            RadioStation(
                stationUuid = "curated-fip-world",
                name = "FIP World Radio",
                urlResolved = "https://icecast.radiofrance.fr/fipworld-lofi.mp3",
                country = "France",
                countryCode = "FR",
                language = "multilingual",
                tags = "world,arabic,urdu,pop,jazz",
                bitrate = 32,
                codec = "MP3",
                votes = 8900,
                isCuratedFallback = true
            )
        )

        val curatedPakistanRegionalFallback = listOf(
            RadioStation(
                stationUuid = "curated-pk-suno-fm-894",
                name = "Suno FM 89.4 Pakistan Network",
                urlResolved = "http://51.255.235.165:5476/",
                country = "Pakistan",
                countryCode = "PK",
                state = "Punjab / Islamabad / Sindh / KPK / Balochistan",
                language = "urdu,punjabi,pashto",
                tags = "pakistan,fm,punjab,islamabad,karachi,peshawar,quetta,kashmir",
                bitrate = 128,
                codec = "MP3",
                votes = 9400,
                isCuratedFallback = true
            ),
            RadioStation(
                stationUuid = "curated-pk-bbc-south-asia",
                name = "BBC World Service (Pakistan & South Asia)",
                urlResolved = "https://stream.live.vc.bbcmedia.co.uk/bbc_world_service",
                country = "Pakistan / World",
                countryCode = "PK",
                state = "All Pakistan",
                language = "urdu,english",
                tags = "pakistan,news,urdu,punjab,sindh,kpk,balochistan",
                bitrate = 56,
                codec = "MP3",
                votes = 9800,
                isCuratedFallback = true
            )
        )

        val curatedPakistanNewsFallback = listOf(
            RadioStation(
                stationUuid = "curated-geo-news-hls",
                name = "Geo News (Live TV Audio)",
                urlResolved = "https://jk3lz82elw79-hls-live.5centscdn.com/GEONEWS/3500ba09d0538297440ca620c9dd46bf.sdp/playlist.m3u8",
                country = "Pakistan",
                countryCode = "PK",
                state = "Live TV Audio",
                language = "urdu",
                tags = "tv news,geo news,pakistan,audio",
                bitrate = 64,
                codec = "HLS",
                votes = 9950,
                isCuratedFallback = true
            ),
            RadioStation(
                stationUuid = "curated-dunya-news-hls",
                name = "Dunya News (Live TV Audio)",
                urlResolved = "http://imob.dunyanews.tv:1935/live/smil:stream.smil/playlist.m3u8",
                country = "Pakistan",
                countryCode = "PK",
                state = "Live TV Audio",
                language = "urdu",
                tags = "tv news,dunya,pakistan,audio",
                bitrate = 64,
                codec = "HLS",
                votes = 9900,
                isCuratedFallback = true
            ),
            RadioStation(
                stationUuid = "curated-samaa-news-hls",
                name = "Samaa News (Live TV Audio)",
                urlResolved = "http://samaatr.videocdn.scaleengine.net/samaatr-iphone/play/samaatr_264k.stream/playlist.m3u8",
                country = "Pakistan",
                countryCode = "PK",
                state = "Live TV Audio",
                language = "urdu",
                tags = "tv news,samaa,pakistan,audio",
                bitrate = 64,
                codec = "HLS",
                votes = 9850,
                isCuratedFallback = true
            ),
            RadioStation(
                stationUuid = "curated-express-news-hls",
                name = "Express News (Live TV Audio)",
                urlResolved = "http://ams2.jadoo.tv/ECpull/expressnews.stream/playlist.m3u8",
                country = "Pakistan",
                countryCode = "PK",
                state = "Live TV Audio",
                language = "urdu",
                tags = "tv news,express,pakistan,audio",
                bitrate = 64,
                codec = "HLS",
                votes = 9800,
                isCuratedFallback = true
            ),
            RadioStation(
                stationUuid = "curated-pbc-karachi-news",
                name = "Radio Pakistan Karachi MW 639 (News & Current Affairs)",
                urlResolved = "https://whmsonic.radio.gov.pk:7000/MW639khi",
                country = "Pakistan",
                countryCode = "PK",
                state = "Karachi / National",
                language = "urdu",
                tags = "news,radio pakistan,pbc,karachi",
                bitrate = 64,
                codec = "MP3",
                votes = 9600,
                isCuratedFallback = true
            ),
            RadioStation(
                stationUuid = "curated-pbc-multan-news",
                name = "Radio Pakistan Multan MW (National News)",
                urlResolved = "https://whmsonic.radio.gov.pk:8034/stream",
                country = "Pakistan",
                countryCode = "PK",
                state = "Multan / Punjab",
                language = "urdu,saraiki",
                tags = "news,radio pakistan,pbc,multan",
                bitrate = 64,
                codec = "MP3",
                votes = 9500,
                isCuratedFallback = true
            ),
            RadioStation(
                stationUuid = "curated-bbc-world-pk-news",
                name = "BBC World Service (South Asia & Pakistan News)",
                urlResolved = "https://stream.live.vc.bbcmedia.co.uk/bbc_world_service",
                country = "Pakistan / World",
                countryCode = "PK",
                state = "All Pakistan",
                language = "urdu,english",
                tags = "news,pakistan,world,audio",
                bitrate = 56,
                codec = "MP3",
                votes = 9400,
                isCuratedFallback = true
            ),
            RadioStation(
                stationUuid = "curated-dw-news-en",
                name = "DW News Audio (World & South Asia)",
                urlResolved = "https://dwamdstream102.akamaized.net/hls/live/2015525/dwstream102/index.m3u8",
                country = "Global / South Asia",
                countryCode = "PK",
                state = "All Pakistan",
                language = "english",
                tags = "tv news,world,pakistan,audio",
                bitrate = 64,
                codec = "HLS",
                votes = 8600,
                isCuratedFallback = true
            )
        )

        val curatedSportsFallback = listOf(
            RadioStation(
                stationUuid = "curated-talksport2-cricket",
                name = "talkSPORT 2 (Live Cricket & Football)",
                urlResolved = "https://radio.talksport.com/stream2",
                country = "United Kingdom",
                countryCode = "GB",
                language = "english",
                tags = "cricket,sports,football,live commentary",
                bitrate = 64,
                codec = "MP3",
                votes = 9900,
                isCuratedFallback = true
            ),
            RadioStation(
                stationUuid = "curated-talksport-main",
                name = "talkSPORT Live (Football & Cricket)",
                urlResolved = "https://radio.talksport.com/stream",
                country = "United Kingdom",
                countryCode = "GB",
                language = "english",
                tags = "sports,cricket,football,live commentary",
                bitrate = 64,
                codec = "MP3",
                votes = 9700,
                isCuratedFallback = true
            ),
            RadioStation(
                stationUuid = "curated-bbc-5-live-ww",
                name = "BBC Radio 5 Live (Cricket & Sports Worldwide)",
                urlResolved = "https://as-hls-ww-live.akamaized.net/pool_89021708/live/ww/bbc_radio_five_live/bbc_radio_five_live.isml/bbc_radio_five_live-audio%3d96000.norewind.m3u8",
                country = "United Kingdom",
                countryCode = "GB",
                language = "english",
                tags = "cricket,sports,football,bbc",
                bitrate = 96,
                codec = "HLS",
                votes = 9500,
                isCuratedFallback = true
            )
        )
    }
}
