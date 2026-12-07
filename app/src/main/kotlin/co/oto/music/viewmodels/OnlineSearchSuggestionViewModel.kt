// OnlineSearchSuggestionViewModel.kt

package co.oto.music.viewmodels

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.music.innertube.models.WatchEndpoint
import com.music.innertube.models.YTItem
import com.music.innertube.models.filterExplicit
import com.music.innertube.models.filterVideoSongs
import com.music.innertube.utils.YouTubeUrlParser
import com.music.innertube.YouTube
import co.oto.music.constants.HideExplicitKey
import co.oto.music.constants.HideVideoSongsKey
import co.oto.music.db.MusicDatabase
import co.oto.music.db.entities.SearchHistory
import co.oto.music.importer.ImportMatches
import co.oto.music.importer.ImportSource
import co.oto.music.importer.TrackMatcher
import co.oto.music.module.ServiceIds
import co.oto.music.utils.dataStore
import co.oto.music.utils.get
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class OnlineSearchSuggestionViewModel
@Inject
constructor(
    @ApplicationContext val context: Context,
    database: MusicDatabase,
) : ViewModel() {
    val query = MutableStateFlow("")
    private val _viewState = MutableStateFlow(SearchSuggestionViewState())
    val viewState = _viewState.asStateFlow()

    init {
        viewModelScope.launch {
            query
                .flatMapLatest { query ->
                    if (query.isEmpty()) {
                        database.searchHistory().map { history ->
                            SearchSuggestionViewState(
                                history = history,
                            )
                        }
                    } else if (co.oto.music.utils.OfflineMode.isOn) {
                        combine(
                            database.searchHistory(query).map { it.take(3) },
                            database.searchSongs(query, OfflinePreviewSize),
                            database.searchAlbums(query, OfflinePreviewSize),
                            database.searchArtists(query, OfflinePreviewSize),
                            database.searchPlaylists(query, OfflinePreviewSize),
                        ) { history, songs, albums, artists, playlists ->
                            SearchSuggestionViewState(
                                history = history,
                                items = co.oto.music.ui.screens.library.searchLibrary(
                                    query, songs, artists, albums, playlists,
                                ),
                            )
                        }
                    } else {
                        val activeService = if (!co.oto.music.utils.OfflineMode.isOn) {
                            ServiceHomeProvider.activeModule(context)
                        } else null

                        if (activeService != null) {
                            // Active service module (Spotify, Apple Music, etc.) directly powers live search suggestions
                            delay(180)
                            val searchRes = withContext(Dispatchers.IO) {
                                runCatching { activeService.search(query, limit = 8) }.getOrNull()
                            }
                            val queries = buildList {
                                searchRes?.artists?.take(3)?.forEach { add(it.name) }
                                searchRes?.tracks?.take(4)?.forEach { add("${it.title} ${it.artist}".trim()) }
                                searchRes?.albums?.take(2)?.forEach { add(it.name) }
                            }.distinct().take(6)

                            val importSource = when (activeService.serviceId) {
                                ServiceIds.SPOTIFY -> ImportSource.SPOTIFY
                                ServiceIds.APPLE_MUSIC -> ImportSource.APPLE_MUSIC
                                else -> ImportSource.OTHER
                            }
                            val matcher = TrackMatcher(ImportMatches.get(context), importSource)
                            val matchedItems = withContext(Dispatchers.IO) {
                                try {
                                    searchRes?.tracks?.take(4)?.map { track ->
                                        ServiceHomeProvider.toPlayableSongItem(track, activeService.serviceId, matcher)
                                    }.orEmpty().distinctBy { it.id }
                                } finally {
                                    matcher?.flush()
                                }
                            }
                            database
                                .searchHistory(query)
                                .map { it.take(3) }
                                .map { history ->
                                    SearchSuggestionViewState(
                                        history = history,
                                        suggestions = queries.filter { q -> history.none { it.query.equals(q, ignoreCase = true) } },
                                        items = matchedItems,
                                        isFromLink = false,
                                    )
                                }
                        } else if (co.oto.music.utils.OfflineMode.isOn || !true) {
                            // local-only mode: search only the device library with zero network requests
                            combine(
                                database.searchHistory(query).map { it.take(3) },
                                database.searchSongs(query, OfflinePreviewSize),
                                database.searchAlbums(query, OfflinePreviewSize),
                                database.searchArtists(query, OfflinePreviewSize),
                                database.searchPlaylists(query, OfflinePreviewSize),
                            ) { history, songs, albums, artists, playlists ->
                                SearchSuggestionViewState(
                                    history = history,
                                    items = co.oto.music.ui.screens.library.searchLibrary(
                                        query, songs, artists, albums, playlists,
                                    ),
                                )
                            }
                        } else {
                            val parsedUrl = YouTubeUrlParser.parse(query)
                            val parsedItem = if (parsedUrl != null) fetchParsedUrlItem(parsedUrl) else null

                            val result = if (parsedUrl != null) null else YouTube.searchSuggestions(query).getOrNull()
                            val hideExplicit = context.dataStore.get(HideExplicitKey, false)
                            val hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false)

                            database
                                .searchHistory(query)
                                .map { it.take(3) }
                                .map { history ->
                                    SearchSuggestionViewState(
                                        history = history,
                                        suggestions =
                                        result
                                            ?.queries
                                            ?.filter { suggestionQuery ->
                                                history.none { it.query == suggestionQuery }
                                            }
                                            // a suggestion repeated twice gave two rows the same key and closed the app
                                            ?.distinct()
                                            .orEmpty(),
                                        items = listOfNotNull(parsedItem) +
                                        result
                                            ?.recommendedItems
                                            ?.distinctBy { it.id }
                                            ?.filter { it.id != parsedItem?.id }
                                            ?.filterExplicit(hideExplicit)
                                            ?.filterVideoSongs(hideVideoSongs)
                                            .orEmpty(),
                                        isFromLink = parsedUrl != null
                                    )
                                }
                        }
                    }
                }.collect {
                    _viewState.value = it
                }
        }
    }

    private suspend fun fetchParsedUrlItem(parsedUrl: YouTubeUrlParser.ParsedUrl): YTItem? {
        return try {
            when (parsedUrl) {
                is YouTubeUrlParser.ParsedUrl.Video -> YouTube.queue(listOf(parsedUrl.id)).getOrNull()?.firstOrNull()
                is YouTubeUrlParser.ParsedUrl.Artist -> YouTube.artist(parsedUrl.id).getOrNull()?.artist
            }
        } catch (_: Exception) {
            null
        }
    }
}

data class SearchSuggestionViewState(
    val history: List<SearchHistory> = emptyList(),
    val suggestions: List<String> = emptyList(),
    val items: List<YTItem> = emptyList(),
    val isFromLink: Boolean = false,
)

/** how many of each kind offline search shows */
private const val OfflinePreviewSize = 8
