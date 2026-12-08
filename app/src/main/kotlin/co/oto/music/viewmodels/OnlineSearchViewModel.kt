// OnlineSearchViewModel.kt

package co.oto.music.viewmodels

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import co.oto.music.backend.ServiceIntegrationBackend
import co.oto.music.constants.HideExplicitKey
import co.oto.music.constants.HideVideoSongsKey
import co.oto.music.constants.HideYoutubeShortsKey
import co.oto.music.extensions.toMediaItem
import co.oto.music.importer.ImportMatches
import co.oto.music.importer.ImportSource
import co.oto.music.importer.TrackMatcher
import co.oto.music.models.ItemsPage
import co.oto.music.models.toMediaMetadata
import co.oto.music.module.IntegrationArtist
import co.oto.music.module.IntegrationSearchResult
import co.oto.music.module.IntegrationTrack
import co.oto.music.module.ServiceIds
import com.music.innertube.YouTube
import com.music.innertube.pages.SearchSummaryPage
import com.music.innertube.models.filterExplicit
import com.music.innertube.models.filterVideoSongs
import com.music.innertube.models.filterYoutubeShorts
import co.oto.music.playback.PlayerConnection
import co.oto.music.playback.queues.ListQueue
import co.oto.music.playback.queues.YouTubeQueue
import co.oto.music.ui.component.TopToaster
import co.oto.music.utils.dataStore
import co.oto.music.utils.get
import co.oto.music.utils.reportException
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class OnlineSearchViewModel
@Inject
constructor(
    @ApplicationContext val context: Context,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {
    // navigation already decoded it, decoding again turned a typed + into a space
    val query = savedStateHandle.get<String>("query").orEmpty()
    val filter = MutableStateFlow<YouTube.SearchFilter?>(null)
    var summaryPage by mutableStateOf<SearchSummaryPage?>(null)
    var summaryFailed by mutableStateOf(false)
    val viewStateMap = mutableStateMapOf<String, ItemsPage?>()
    val failedFilters = mutableStateMapOf<String, Boolean>()

    /** non-null when an installed service module (Spotify, Apple Music, etc.) is replacing Oto Search */
    var activeServiceId by mutableStateOf<String?>(null)
        private set
    var activeServiceName by mutableStateOf<String?>(null)
        private set
    var serviceResult by mutableStateOf<IntegrationSearchResult?>(null)
        private set
    var serviceSearching by mutableStateOf(false)
        private set
    var serviceBusyTrackKey by mutableStateOf<String?>(null)
        private set

    init {
        viewModelScope.launch {
            val activeMod = ServiceHomeProvider.activeModule(context)
            if (activeMod != null) {
                activeServiceId = activeMod.serviceId
                activeServiceName = activeMod.info.name
                serviceSearching = true
                val res = withContext(Dispatchers.IO) {
                    runCatching { activeMod.search(query, limit = 25) }.getOrElse { IntegrationSearchResult() }
                }
                serviceResult = res
                serviceSearching = false
                return@launch
            }

            filter.collect { activeFilter ->
                loadFilter(activeFilter)
            }
        }
    }

    fun retry() {
        if (activeServiceId != null) return
        val activeFilter = filter.value
        if (activeFilter == null) {
            summaryFailed = false
        } else {
            failedFilters[activeFilter.value] = false
        }
        viewModelScope.launch {
            loadFilter(activeFilter)
        }
    }

    private suspend fun loadFilter(activeFilter: YouTube.SearchFilter?) {
        if (activeFilter == null) {
            if (summaryPage != null || summaryFailed) return
            YouTube
                .searchSummary(query)
                .onSuccess {
                    val hideExplicit = context.dataStore.get(HideExplicitKey, false)
                    val hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false)
                    val hideYoutubeShorts = context.dataStore.get(HideYoutubeShortsKey, true)
                    summaryFailed = false
                    summaryPage =
                        it.filterExplicit(
                            hideExplicit,
                        ).filterVideoSongs(hideVideoSongs).filterYoutubeShorts(hideYoutubeShorts).withoutRepeats()
                }.onFailure {
                    summaryFailed = true
                    reportException(it)
                }
        } else {
            val key = activeFilter.value
            if (viewStateMap[key] != null || failedFilters[key] == true) return
            YouTube
                .search(query, activeFilter)
                .onSuccess { result ->
                    val hideExplicit = context.dataStore.get(HideExplicitKey, false)
                    val hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false)
                    val hideYoutubeShorts = context.dataStore.get(HideYoutubeShortsKey, true)
                    failedFilters[key] = false
                    viewStateMap[key] =
                        ItemsPage(
                            result.items
                                .distinctBy { it.id }
                                .filterExplicit(
                                    hideExplicit,
                                )
                                .filterVideoSongs(hideVideoSongs)
                                .filterYoutubeShorts(hideYoutubeShorts),
                            result.continuation,
                        )
                }.onFailure {
                    failedFilters[key] = true
                    reportException(it)
                }
        }
    }

    // youtube sometimes lists the same song twice in one section, and two rows with one key closed the app
    private fun SearchSummaryPage.withoutRepeats() =
        copy(summaries = summaries.map { section -> section.copy(items = section.items.distinctBy { it.id }) })

    fun loadMore() {
        if (activeServiceId != null) return
        val filter = filter.value?.value
        viewModelScope.launch {
            if (filter == null) return@launch
            val viewState = viewStateMap[filter] ?: return@launch
            val continuation = viewState.continuation
            if (continuation != null) {
                val searchResult =
                    YouTube.searchContinuation(continuation).getOrNull() ?: return@launch
                val hideExplicit = context.dataStore.get(HideExplicitKey, false)
                val hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false)
                val hideYoutubeShorts = context.dataStore.get(HideYoutubeShortsKey, true)
                val newItems = searchResult.items
                    .filterExplicit(hideExplicit)
                    .filterVideoSongs(hideVideoSongs)
                    .filterYoutubeShorts(hideYoutubeShorts)
                viewStateMap[filter] = ItemsPage(
                    (viewState.items + newItems).distinctBy { it.id },
                    searchResult.continuation
                )
            }
        }
    }

    fun playServiceTrack(track: IntegrationTrack, playerConnection: PlayerConnection) {
        val serviceId = activeServiceId ?: return
        val importSource = importSourceOf(serviceId)
        val key = trackKey(track)
        viewModelScope.launch(Dispatchers.IO) {
            withContext(Dispatchers.Main) { serviceBusyTrackKey = key }
            try {
                val matcher = TrackMatcher(ImportMatches.get(context), importSource)
                val songItem = try {
                    ServiceHomeProvider.toPlayableSongItem(track, serviceId, matcher)
                } finally {
                    matcher.flush()
                }
                withContext(Dispatchers.Main) {
                    if (!songItem.id.startsWith("svc:")) {
                        playerConnection.playQueue(YouTubeQueue.radio(songItem.toMediaMetadata()))
                    } else {
                        playerConnection.playQueue(
                            ListQueue(title = track.title, items = listOf(songItem.toMediaItem())),
                        )
                    }
                }
            } finally {
                withContext(Dispatchers.Main) {
                    if (serviceBusyTrackKey == key) serviceBusyTrackKey = null
                }
            }
        }
    }

    fun startServiceRadio(seed: IntegrationTrack, playerConnection: PlayerConnection) {
        val serviceId = activeServiceId ?: return
        val serviceName = activeServiceName ?: serviceId
        val importSource = importSourceOf(serviceId)
        val key = trackKey(seed)
        viewModelScope.launch(Dispatchers.IO) {
            withContext(Dispatchers.Main) { serviceBusyTrackKey = key }
            try {
                val recs = ServiceIntegrationBackend.recommendations(
                    serviceId = serviceId,
                    seedTracks = listOfNotNull(seed.id),
                    limit = 16,
                )
                val candidates = (listOf(seed) + recs).distinctBy { it.id ?: "${it.title}|${it.artist}" }
                val matcher = TrackMatcher(ImportMatches.get(context), importSource)
                val gate = Semaphore(4)
                val items = try {
                    coroutineScope {
                        candidates.take(15).map { t ->
                            async { gate.withPermit { ServiceHomeProvider.toPlayableSongItem(t, serviceId, matcher) } }
                        }.awaitAll().distinctBy { it.id }
                    }
                } finally {
                    matcher.flush()
                }
                if (items.isNotEmpty()) {
                    withContext(Dispatchers.Main) {
                        playerConnection.playQueue(
                            ListQueue(
                                title = "${seed.title} Radio",
                                items = items.map { it.toMediaItem() },
                            ),
                        )
                    }
                    TopToaster.show("Started $serviceName Radio (${items.size} tracks)", thumbnail = seed.artworkUrl)
                }
            } finally {
                withContext(Dispatchers.Main) {
                    if (serviceBusyTrackKey == key) serviceBusyTrackKey = null
                }
            }
        }
    }

    fun startArtistRadio(artist: IntegrationArtist, playerConnection: PlayerConnection) {
        val serviceId = activeServiceId ?: return
        val serviceName = activeServiceName ?: serviceId
        val importSource = importSourceOf(serviceId)
        val key = "artist:${artist.id}"
        viewModelScope.launch(Dispatchers.IO) {
            withContext(Dispatchers.Main) { serviceBusyTrackKey = key }
            try {
                val recs = ServiceIntegrationBackend.recommendations(
                    serviceId = serviceId,
                    seedArtists = listOf(artist.id),
                    limit = 16,
                )
                val matcher = TrackMatcher(ImportMatches.get(context), importSource)
                val gate = Semaphore(4)
                val items = try {
                    coroutineScope {
                        recs.take(15).map { t ->
                            async { gate.withPermit { ServiceHomeProvider.toPlayableSongItem(t, serviceId, matcher) } }
                        }.awaitAll().distinctBy { it.id }
                    }
                } finally {
                    matcher?.flush()
                }
                if (items.isNotEmpty()) {
                    withContext(Dispatchers.Main) {
                        playerConnection.playQueue(
                            ListQueue(
                                title = "${artist.name} Radio",
                                items = items.map { it.toMediaItem() },
                            ),
                        )
                    }
                    TopToaster.show("Started ${artist.name} Radio ($serviceName)", thumbnail = artist.artworkUrl)
                }
            } finally {
                withContext(Dispatchers.Main) {
                    if (serviceBusyTrackKey == key) serviceBusyTrackKey = null
                }
            }
        }
    }

    fun trackKey(track: IntegrationTrack): String = "${track.id ?: track.title}|${track.artist}"

    private fun importSourceOf(serviceId: String): ImportSource = when (serviceId) {
        ServiceIds.SPOTIFY -> ImportSource.SPOTIFY
        ServiceIds.APPLE_MUSIC -> ImportSource.APPLE_MUSIC
        else -> ImportSource.OTHER
    }
}
