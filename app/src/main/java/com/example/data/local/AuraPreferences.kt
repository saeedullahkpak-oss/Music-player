package com.example.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.data.model.EqPreset
import com.example.data.model.NetworkMode
import com.example.data.model.RadioStation
import com.example.data.model.TranslationLanguage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

private val Context.auraDataStore: DataStore<Preferences> by preferencesDataStore(name = "aurawave_prefs")

data class UserSettings(
    val preferredLanguage: TranslationLanguage = TranslationLanguage.URDU,
    val autoCatchLyrics: Boolean = true,
    val bilingualLyrics: Boolean = true,
    val networkMode: NetworkMode = NetworkMode.SLOW_INTERNET,
    val eqPreset: EqPreset = EqPreset.FLAT,
    val favoriteTrackIds: Set<String> = emptySet(),
    val favoriteStationIds: Set<String> = emptySet(),
    val favoriteStations: List<RadioStation> = emptyList(),
    val importedAudioUris: Set<String> = emptySet(),
    val customStreamUrls: Set<String> = emptySet()
)

class AuraPreferences(private val context: Context) {
    private object Keys {
        val PREFERRED_LANGUAGE = stringPreferencesKey("preferred_language")
        val AUTO_CATCH_LYRICS = booleanPreferencesKey("auto_catch_lyrics")
        val BILINGUAL_LYRICS = booleanPreferencesKey("bilingual_lyrics")
        val NETWORK_MODE = stringPreferencesKey("network_mode")
        val EQ_PRESET = stringPreferencesKey("eq_preset")
        val FAVORITE_TRACKS = stringSetPreferencesKey("favorite_tracks")
        val FAVORITE_STATIONS = stringSetPreferencesKey("favorite_stations")
        val FAVORITE_STATIONS_JSON = stringPreferencesKey("favorite_stations_json")
        val IMPORTED_URIS = stringSetPreferencesKey("imported_uris")
        val CUSTOM_STREAMS = stringSetPreferencesKey("custom_streams")
    }

    val settingsFlow: Flow<UserSettings> = context.auraDataStore.data.map { prefs ->
        val favIds = prefs[Keys.FAVORITE_STATIONS] ?: emptySet()
        val favStations = decodeFavoriteStations(prefs[Keys.FAVORITE_STATIONS_JSON])
            .filter { it.stationUuid in favIds }
        UserSettings(
            preferredLanguage = prefs[Keys.PREFERRED_LANGUAGE]?.let { name ->
                TranslationLanguage.entries.firstOrNull { it.name == name }
            } ?: TranslationLanguage.URDU,
            autoCatchLyrics = prefs[Keys.AUTO_CATCH_LYRICS] ?: true,
            bilingualLyrics = prefs[Keys.BILINGUAL_LYRICS] ?: true,
            networkMode = prefs[Keys.NETWORK_MODE]?.let { name ->
                NetworkMode.entries.firstOrNull { it.name == name }
            } ?: NetworkMode.SLOW_INTERNET,
            eqPreset = prefs[Keys.EQ_PRESET]?.let { name ->
                EqPreset.entries.firstOrNull { it.name == name }
            } ?: EqPreset.FLAT,
            favoriteTrackIds = prefs[Keys.FAVORITE_TRACKS] ?: emptySet(),
            favoriteStationIds = favIds,
            favoriteStations = favStations,
            importedAudioUris = prefs[Keys.IMPORTED_URIS] ?: emptySet(),
            customStreamUrls = prefs[Keys.CUSTOM_STREAMS] ?: emptySet()
        )
    }

    suspend fun setPreferredLanguage(language: TranslationLanguage) {
        context.auraDataStore.edit { it[Keys.PREFERRED_LANGUAGE] = language.name }
    }

    suspend fun setAutoCatchLyrics(enabled: Boolean) {
        context.auraDataStore.edit { it[Keys.AUTO_CATCH_LYRICS] = enabled }
    }

    suspend fun setBilingualLyrics(enabled: Boolean) {
        context.auraDataStore.edit { it[Keys.BILINGUAL_LYRICS] = enabled }
    }

    suspend fun setNetworkMode(mode: NetworkMode) {
        context.auraDataStore.edit { it[Keys.NETWORK_MODE] = mode.name }
    }

    suspend fun setEqPreset(preset: EqPreset) {
        context.auraDataStore.edit { it[Keys.EQ_PRESET] = preset.name }
    }

    suspend fun toggleFavoriteTrack(trackId: String) {
        context.auraDataStore.edit { prefs ->
            val current = prefs[Keys.FAVORITE_TRACKS]?.toMutableSet() ?: mutableSetOf()
            if (!current.add(trackId)) {
                current.remove(trackId)
            }
            prefs[Keys.FAVORITE_TRACKS] = current
        }
    }

    suspend fun toggleFavoriteStation(station: RadioStation) {
        context.auraDataStore.edit { prefs ->
            val currentIds = prefs[Keys.FAVORITE_STATIONS]?.toMutableSet() ?: mutableSetOf()
            val currentList = decodeFavoriteStations(prefs[Keys.FAVORITE_STATIONS_JSON]).toMutableList()
            if (currentIds.add(station.stationUuid)) {
                currentList.removeAll { it.stationUuid == station.stationUuid }
                currentList.add(0, station)
            } else {
                currentIds.remove(station.stationUuid)
                currentList.removeAll { it.stationUuid == station.stationUuid }
            }
            prefs[Keys.FAVORITE_STATIONS] = currentIds
            prefs[Keys.FAVORITE_STATIONS_JSON] = encodeFavoriteStations(currentList)
        }
    }

    suspend fun addImportedAudioUris(uris: Collection<String>) {
        context.auraDataStore.edit { prefs ->
            val current = prefs[Keys.IMPORTED_URIS]?.toMutableSet() ?: mutableSetOf()
            current.addAll(uris)
            prefs[Keys.IMPORTED_URIS] = current
        }
    }

    suspend fun addCustomStreamUrl(entry: String) {
        context.auraDataStore.edit { prefs ->
            val current = prefs[Keys.CUSTOM_STREAMS]?.toMutableSet() ?: mutableSetOf()
            current.add(entry)
            prefs[Keys.CUSTOM_STREAMS] = current
        }
    }

    private fun encodeFavoriteStations(stations: List<RadioStation>): String {
        val arr = JSONArray()
        stations.forEach { s ->
            arr.put(JSONObject().apply {
                put("stationuuid", s.stationUuid)
                put("name", s.name)
                put("url_resolved", s.urlResolved)
                put("url", s.url)
                put("country", s.country)
                put("countrycode", s.countryCode)
                put("state", s.state)
                put("language", s.language)
                put("tags", s.tags)
                put("bitrate", s.bitrate)
                put("codec", s.codec)
                put("favicon", s.favicon)
                put("votes", s.votes)
                put("isCuratedFallback", s.isCuratedFallback)
            })
        }
        return arr.toString()
    }

    private fun decodeFavoriteStations(raw: String?): List<RadioStation> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val uuid = obj.optString("stationuuid")
                    val resolved = obj.optString("url_resolved")
                    val url = obj.optString("url")
                    if (uuid.isBlank() || (resolved.isBlank() && url.isBlank())) continue
                    add(
                        RadioStation(
                            stationUuid = uuid,
                            name = obj.optString("name"),
                            urlResolved = resolved,
                            url = url,
                            country = obj.optString("country"),
                            countryCode = obj.optString("countrycode"),
                            state = obj.optString("state"),
                            language = obj.optString("language"),
                            tags = obj.optString("tags"),
                            bitrate = obj.optInt("bitrate", 0),
                            codec = obj.optString("codec"),
                            favicon = obj.optString("favicon"),
                            votes = obj.optInt("votes", 0),
                            isCuratedFallback = obj.optBoolean("isCuratedFallback", false)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }
}
