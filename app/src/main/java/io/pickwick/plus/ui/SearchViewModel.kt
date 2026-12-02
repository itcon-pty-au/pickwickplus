package io.pickwick.plus.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.pickwick.plus.data.JunkFilter
import io.pickwick.plus.data.Video
import io.pickwick.plus.data.YouTubeRepository
import io.pickwick.plus.data.YouTubeRepository.SearchFilter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.schabi.newpipe.extractor.Page

/**
 * One page of open-search results. Only the list matching [filter] is ever
 * populated — switching chips clears the others rather than keeping three
 * parallel result sets warm, because a stale list under a newly tapped chip is
 * worse than a spinner.
 */
data class SearchState(
    val query: String = "",
    val filter: SearchFilter = SearchFilter.VIDEOS,
    val loading: Boolean = false,
    /** A "More" fetch, kept separate so the existing results stay on screen. */
    val loadingMore: Boolean = false,
    val videos: List<Video> = emptyList(),
    val channels: List<YouTubeRepository.ChannelResult> = emptyList(),
    val playlists: List<YouTubeRepository.PlaylistResult> = emptyList(),
    /** Mirrors the held page cursor: the "More" button's enablement. */
    val hasMore: Boolean = false,
    val error: String? = null,
    /**
     * A failed "More" fetch, rendered in-list rather than full-screen: the
     * results the user is already reading must stay standing. Kept separate
     * from [error] so a playlist-open failure (also reported through this
     * state) can never masquerade as "couldn't load more".
     */
    val moreError: String? = null,
    /**
     * True once a query has actually run. Distinguishes "type something" from
     * "nothing matched", which look identical from the result lists alone.
     */
    val searched: Boolean = false,
    /** URL of the playlist whose first video is being resolved, if any. */
    val openingPlaylist: String? = null
)

/**
 * Open search: the watch-anything surface, and the richer path to "make this a
 * card". Owns only the search itself — adding a card goes through the shared
 * [BoardViewModel] so the board never has two writers.
 */
class SearchViewModel(app: Application) : AndroidViewModel(app) {

    private val repo = YouTubeRepository()

    private val _state = MutableStateFlow(SearchState())
    val state: StateFlow<SearchState> = _state.asStateFlow()

    /**
     * The extractor's continuation cursor, held here and nowhere else: it is
     * only readable by the extractor version that produced it, and a page cursor
     * that outlives the process is a bug waiting for the next dependency bump.
     */
    private var nextPage: Page? = null

    private var searchJob: Job? = null
    private var moreJob: Job? = null
    private var openJob: Job? = null

    /**
     * Typing only edits the query — the search itself waits for the keypad's
     * Search action ([retry]). Search-as-you-type was dropped by user request:
     * every keystroke fired a real extractor fetch (no suggestion endpoint
     * exists here to make it cheap) and wiped the on-screen results mid-type.
     * Clearing the field is the one exception: the results belonged to a query
     * that no longer exists, so they reset immediately.
     */
    fun onQueryChange(query: String) {
        _state.update { it.copy(query = query) }
        if (query.isBlank()) run()
    }

    /** A chip tap runs immediately: the user already finished expressing intent. */
    fun onFilterChange(filter: SearchFilter) {
        if (filter == _state.value.filter) return
        _state.update { it.copy(filter = filter) }
        run()
    }

    /** The error-state retry, and the keyboard's search action. */
    fun retry() = run()

    private fun run() {
        searchJob?.cancel()
        moreJob?.cancel()
        nextPage = null
        val query = _state.value.query.trim()
        if (query.isBlank()) {
            _state.update {
                it.copy(
                    loading = false, loadingMore = false, error = null, moreError = null,
                    searched = false, hasMore = false, videos = emptyList(),
                    channels = emptyList(), playlists = emptyList()
                )
            }
            return
        }
        // Results are dropped up front rather than left standing under a
        // spinner: they belong to the previous query or filter, and letting the
        // user tap one would play something they didn't ask for.
        _state.update {
            it.copy(
                loading = true, loadingMore = false, error = null, moreError = null,
                hasMore = false, videos = emptyList(), channels = emptyList(),
                playlists = emptyList()
            )
        }
        val filter = _state.value.filter
        searchJob = viewModelScope.launch {
            val page = runCatching { repo.search(query, filter) }
                .getOrElse { e ->
                    if (e is CancellationException) throw e
                    _state.update {
                        it.copy(
                            loading = false,
                            searched = true,
                            error = e.message ?: e.javaClass.simpleName
                        )
                    }
                    return@launch
                }
            nextPage = page.nextPage
            _state.update {
                it.copy(
                    loading = false,
                    searched = true,
                    // Shorts (and live/premiere entries, which carry no
                    // duration) never reach an open-search result list.
                    // Deduped like loadMore: the first page can carry
                    // repeats too, and the LazyColumn's keys would crash on
                    // one.
                    videos = page.videos.filter(JunkFilter::keepOpenSearchVideo)
                        .distinctBy { it.id },
                    channels = page.channels.distinctBy { it.url },
                    playlists = page.playlists.distinctBy { it.url },
                    hasMore = page.nextPage != null
                )
            }
        }
    }

    /**
     * One more page, appended. Deduped by identity because YouTube's
     * continuations do repeat items across page boundaries, and a duplicate key
     * would crash the LazyColumn.
     */
    fun loadMore() {
        val page = nextPage ?: return
        if (_state.value.loadingMore || _state.value.loading) return
        val query = _state.value.query.trim()
        val filter = _state.value.filter
        _state.update { it.copy(loadingMore = true, moreError = null) }
        moreJob = viewModelScope.launch {
            val more = runCatching { repo.searchMore(query, filter, page) }
                .getOrElse { e ->
                    if (e is CancellationException) throw e
                    // The existing results stay: a failed "More" costs the next
                    // page, not the page the user is already reading.
                    _state.update {
                        it.copy(
                            loadingMore = false,
                            moreError = e.message ?: e.javaClass.simpleName
                        )
                    }
                    return@launch
                }
            nextPage = more.nextPage
            _state.update { s ->
                s.copy(
                    loadingMore = false,
                    videos = (s.videos + more.videos.filter(JunkFilter::keepOpenSearchVideo))
                        .distinctBy { it.id },
                    channels = (s.channels + more.channels).distinctBy { it.url },
                    playlists = (s.playlists + more.playlists).distinctBy { it.url },
                    hasMore = more.nextPage != null
                )
            }
        }
    }

    /**
     * Playlist v1 treatment: tapping plays the playlist's first video. There is
     * no queue — the player takes one video — so this is the whole of "opening"
     * a playlist, and it costs one memoized extractor fetch.
     */
    fun openPlaylist(playlist: YouTubeRepository.PlaylistResult, onPlay: (Video) -> Unit) {
        openJob?.cancel()
        _state.update { it.copy(openingPlaylist = playlist.url, error = null) }
        openJob = viewModelScope.launch {
            val video = runCatching { repo.playlistFirstVideo(playlist.url) }
                .getOrElse { e ->
                    if (e is CancellationException) throw e
                    _state.update {
                        it.copy(
                            openingPlaylist = null,
                            error = e.message ?: e.javaClass.simpleName
                        )
                    }
                    return@launch
                }
            _state.update {
                it.copy(
                    openingPlaylist = null,
                    error = if (video == null) "That playlist has no playable videos" else it.error
                )
            }
            video?.let(onPlay)
        }
    }

    /**
     * Called on both back paths out of search. Without this, a slow
     * [openPlaylist] (or an in-flight search/loadMore) keeps running behind
     * the board and can still fire its callback — e.g. launching PlayerActivity
     * over a screen the user already left.
     */
    fun onLeaveSearch() {
        openJob?.cancel()
        searchJob?.cancel()
        moreJob?.cancel()
    }
}
