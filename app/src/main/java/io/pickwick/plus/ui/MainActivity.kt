package io.pickwick.plus.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel

/** The board is the home screen: no feed, no recommendations, no account. */
class MainActivity : ComponentActivity() {

    /** Set on return from the player so watch marks refresh without polling. */
    private var onResumed: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // App open is the reliable recovery moment for downloads a process
        // death stranded: the app is foreground, so the download service may
        // start. (The connectivity-return path is DownloadRetryWorker.)
        DownloadService.resumeInterrupted(this)
        setContent {
            PickwickPlusTheme {
                val isTv = remember { isTelevision(this) }
                val lockSettings = remember {
                    io.pickwick.plus.data.AppLockSettings(
                        io.pickwick.plus.data.PrefsStore(this, "applock", scoped = false)
                    )
                }
                // isConfigured held as state, not read off the settings object
                // each time: prefs writes don't recompose, so setup/manage must
                // push the new answer here on their way out.
                var lockConfigured by remember { mutableStateOf(lockSettings.isConfigured) }
                // First-run offer shown at most once per session on top of the
                // persisted setupDeclined — declining shouldn't re-nag even
                // within the session if prefs lag.
                var setupOfferDismissed by rememberSaveable { mutableStateOf(false) }
                val locked by AppLock.locked.collectAsState()
                var manageLock by rememberSaveable { mutableStateOf(false) }
                val profileStore = remember { io.pickwick.plus.data.ProfileStore(this) }
                val profileGatePending by ProfileGate.pending.collectAsState()

                // The gates REPLACE the content tree rather than overlaying
                // it: neither may leak content behind it, and neither may kick
                // off shelf refreshes (the ViewModel loads on creation) for
                // someone who hasn't got in yet. Order on TV: the one-time
                // lock-setup offer, then the profile gate, then the parental
                // lock for whoever entered a profile without a PIN.
                if (isTv && !lockConfigured && !lockSettings.setupDeclined &&
                    !setupOfferDismissed
                ) {
                    LockSetupScreen(
                        settings = lockSettings,
                        onDone = { set ->
                            if (set) {
                                lockConfigured = true
                                // Enrolling counts as proving you know the
                                // pattern; go straight to the board.
                                AppLock.unlock()
                            } else {
                                lockSettings.setupDeclined = true
                            }
                            setupOfferDismissed = true
                        },
                        allowSkip = true
                    )
                } else if (profileGatePending) {
                    // Ahead of the parental lock, and before any content: on a
                    // shared TV "who's watching" is the entry question. Like
                    // the lock, the gate replaces the tree so no ViewModel
                    // starts fetching for a profile nobody has entered yet.
                    ProfileGateScreen(profileStore, onEnter = { profile ->
                        ProfileGate.clear()
                        // A profile PIN unlocks the app in its own right:
                        // having just proved who you are, the parental pattern
                        // would be a second door onto the same room. A
                        // PIN-less profile proves nothing, so that one still
                        // meets the lock gate below.
                        if (profileStore.hasPin(profile.id)) AppLock.unlock()
                        if (profile.id != profileStore.activeId) {
                            switchProfile(profileStore, profile)
                        }
                    })
                } else if (isTv && lockConfigured && locked) {
                    LockGateScreen(lockSettings, onUnlocked = { AppLock.unlock() })
                } else {
                    MainContent(
                        isTv = isTv,
                        profileStore = profileStore,
                        lockSettings = lockSettings,
                        manageLock = manageLock,
                        onManageLock = { manageLock = true },
                        onManageLockClose = {
                            manageLock = false
                            lockConfigured = lockSettings.isConfigured
                        }
                    )
                }
            }
        }
    }

    /**
     * Point the active pointer at [profile] and rebuild the world: every
     * store instance in the live UI was opened on the old profile's prefs,
     * so the activity restarts — the same total-refresh idiom the TV board
     * import uses.
     */
    private fun switchProfile(
        store: io.pickwick.plus.data.ProfileStore,
        profile: io.pickwick.plus.data.Profile
    ) {
        store.activeId = profile.id
        ProfileGate.clear()
        finish()
        startActivity(Intent(this, MainActivity::class.java))
    }

    @androidx.compose.runtime.Composable
    private fun MainContent(
        isTv: Boolean,
        profileStore: io.pickwick.plus.data.ProfileStore,
        lockSettings: io.pickwick.plus.data.AppLockSettings,
        manageLock: Boolean,
        onManageLock: () -> Unit,
        onManageLockClose: () -> Unit
    ) {
        val vm: BoardViewModel = viewModel()
        val state by vm.state.collectAsState()
        val addState by vm.addCard.collectAsState()
        val cardNotice by vm.cardNotice.collectAsState()
        var adding by rememberSaveable { mutableStateOf(false) }
        // Search is a destination inside this activity, not an activity
        // of its own: it adds cards, so it needs the *same*
        // BoardViewModel — a second activity would mean a second
        // BoardStore writer and a stale board behind it. (PlayerActivity
        // is separate for the opposite reason: it shares no state and
        // owns a surface and a lifecycle the board must not disturb.)
        var searching by rememberSaveable { mutableStateOf(false) }
        // The offline catalog. Like search, a destination inside this
        // activity — it must work with no network at all, so it reads
        // only DownloadStore and local files.
        var downloadsOpen by rememberSaveable { mutableStateOf(false) }
        // Board sync, one branch per form factor: the phone sends, the TV
        // imports. Full-screen like downloads — the code entry / code display
        // both want the whole screen.
        var sendingToTv by rememberSaveable { mutableStateOf(false) }
        var importingFromPhone by rememberSaveable { mutableStateOf(false) }
        // Profile management, a full-screen destination like downloads.
        var profilesOpen by rememberSaveable { mutableStateOf(false) }
        // Music Discover, a destination like search: its Add button writes
        // through the same BoardViewModel. Plain remember — a source carries
        // a Card, and losing the screen to process death costs one tap
        // (the answer itself is cached).
        var discoverSource by remember { mutableStateOf<DiscoverSource?>(null) }
        // App-wide settings. Above Discover in the branch order, so Discover's
        // gear opens it on top and Back returns to Discover.
        var settingsOpen by rememberSaveable { mutableStateOf(false) }
        // The "Add to list…" picker's subject. Plain remember (not
        // Saveable): a Video doesn't fit a Bundle, and losing an open
        // picker to process death is a non-event.
        var addToListVideo by remember {
            mutableStateOf<io.pickwick.plus.data.Video?>(null)
        }
        // SideEffect: assigning an activity field is a side effect, and
        // must only happen once the composition actually commits.
        androidx.compose.runtime.SideEffect {
            onResumed = { vm.refreshProgress() }
        }

        val download: (io.pickwick.plus.data.Video) -> Unit = { video ->
            DownloadService.enqueue(this@MainActivity, video)
        }

        val play: (io.pickwick.plus.data.Video) -> Unit = { video ->
            // Snapshot before launch: watch history knows positions
            // but not titles/thumbnails, and this is the one moment
            // the full Video is in hand for Continue Watching.
            vm.recordPlayed(video)
            startActivity(
                Intent(this@MainActivity, PlayerActivity::class.java)
                    .putExtra(PlayerActivity.EXTRA_VIDEO_URL, video.url)
                    .putExtra(PlayerActivity.EXTRA_VIDEO_TITLE, video.title)
            )
        }
        // A play from a card shelf carries the card's own playback
        // choices — the SponsorBlock opt-out and the Continue Watching
        // exclusion (an excluded card's plays are never snapshotted).
        val playFromCard: (
            io.pickwick.plus.data.Card, io.pickwick.plus.data.Video
        ) -> Unit = { card, video ->
            if (!card.excludeFromContinueWatching) vm.recordPlayed(video)
            startActivity(
                Intent(this@MainActivity, PlayerActivity::class.java)
                    .putExtra(PlayerActivity.EXTRA_VIDEO_URL, video.url)
                    .putExtra(PlayerActivity.EXTRA_VIDEO_TITLE, video.title)
                    .putExtra(
                        PlayerActivity.EXTRA_NO_SPONSORBLOCK,
                        card.sponsorBlockDisabled
                    )
            )
        }

        Surface(Modifier.fillMaxSize()) {
            if (manageLock) {
                // A full-screen branch like downloads/search — management
                // needs the whole screen for its own blind entry.
                LockManageScreen(
                    settings = lockSettings,
                    onClose = onManageLockClose
                )
            } else if (profilesOpen) {
                ProfileManageScreen(
                    store = profileStore,
                    onSwitched = { profile -> switchProfile(profileStore, profile) },
                    onClose = { profilesOpen = false }
                )
            } else if (sendingToTv) {
                SendToTvScreen(onDone = { sendingToTv = false })
            } else if (importingFromPhone) {
                ImportFromPhoneScreen(onDone = { imported ->
                    importingFromPhone = false
                    if (imported) {
                        // The import replaced the whole profile world; re-arm
                        // the gate so the restarted activity asks who's
                        // watching (and for a PIN) under the NEW registry.
                        ProfileGate.init(application)
                        // The running BoardViewModel (and every remembered
                        // store) was built from the pre-import data; restarting
                        // the activity gives a fresh scope that re-reads every
                        // store, which is the only refresh path that can't miss
                        // one. AppLock stays unlocked across the restart — the
                        // process never backgrounded, so nothing relocks.
                        finish()
                        startActivity(Intent(this@MainActivity, MainActivity::class.java))
                    }
                })
            } else if (downloadsOpen) {
                val store = remember { io.pickwick.plus.data.DownloadStore(this@MainActivity) }
                val progressFor = remember(state.progress) {
                    { video: io.pickwick.plus.data.Video -> state.progress[video.id] }
                }
                androidx.activity.compose.BackHandler { downloadsOpen = false }
                DownloadsScreen(
                    store = store,
                    progressFor = progressFor,
                    onPlay = play,
                    onBack = { downloadsOpen = false }
                )
            } else if (settingsOpen) {
                val settingsVm: SettingsViewModel = viewModel()
                val settingsState by settingsVm.state.collectAsState()
                androidx.activity.compose.BackHandler { settingsOpen = false }
                SettingsScreen(
                    state = settingsState,
                    onApiKeyChange = settingsVm::setApiKey,
                    onModelChange = settingsVm::setModel,
                    onRefreshModels = settingsVm::refreshModels,
                    onBack = { settingsOpen = false }
                )
            } else if (discoverSource != null) {
                val discoverVm: DiscoverViewModel = viewModel()
                androidx.activity.compose.BackHandler { discoverSource = null }
                DiscoverHost(
                    source = discoverSource!!,
                    board = vm,
                    discover = discoverVm,
                    onPlay = play,
                    onOpenSettings = { settingsOpen = true },
                    onBack = { discoverSource = null }
                )
            } else if (searching) {
                val searchVm: SearchViewModel = viewModel()
                val rawSearchState by searchVm.state.collectAsState()
                // The blocklist holds on search too: results from a
                // blocked channel (and hidden video ids) never render,
                // and a block made mid-session scrubs the visible list.
                val blocklist by vm.blocklist.collectAsState()
                val searchState = remember(rawSearchState, blocklist) {
                    if (blocklist.isEmpty()) rawSearchState
                    else rawSearchState.copy(
                        videos = rawSearchState.videos.filterNot { blocklist.blocks(it) },
                        channels = rawSearchState.channels.filterNot {
                            blocklist.blocksChannel(it.channelId.orEmpty(), it.name)
                        }
                    )
                }
                // Recomputed only when the progress map itself changes,
                // not on every board recomposition — otherwise a board
                // shelf write (unrelated to search) recomposes the whole
                // search screen through this lambda's identity.
                val progressFor = remember(state.progress) {
                    { video: io.pickwick.plus.data.Video -> state.progress[video.id] }
                }
                androidx.activity.compose.BackHandler {
                    searchVm.onLeaveSearch()
                    searching = false
                    vm.clearCardNotice()
                }
                SearchScreen(
                    state = searchState,
                    notice = cardNotice,
                    progressFor = progressFor,
                    onQueryChange = searchVm::onQueryChange,
                    onFilterChange = searchVm::onFilterChange,
                    onRetry = searchVm::retry,
                    onLoadMore = searchVm::loadMore,
                    onBack = {
                        searchVm.onLeaveSearch()
                        searching = false
                        vm.clearCardNotice()
                    },
                    onPlay = play,
                    onOpenPlaylist = { playlist ->
                        searchVm.openPlaylist(playlist, play)
                    },
                    onAddChannelCard = vm::addChannelCardFor,
                    onAddTopicCard = { vm.addTopicCard(it) },
                    onAddPlaylistCard = vm::addPlaylistCard,
                    onBlockChannel = vm::blockChannel,
                    onHideVideo = vm::hideVideo,
                    onDownload = download,
                    watchLaterIds = remember(state.watchLater) {
                        state.watchLater.mapTo(mutableSetOf()) { it.id }
                    },
                    onToggleWatchLater = vm::toggleWatchLater,
                    favoriteIds = remember(state.favorites) {
                        state.favorites.mapTo(mutableSetOf()) { it.id }
                    },
                    onToggleFavorite = vm::toggleFavorite,
                    onAddToList = { addToListVideo = it },
                    onDismissNotice = vm::clearCardNotice
                )
            } else {
                BoardScreen(
                    state = state,
                    onPlay = play,
                    onPlayFromCard = playFromCard,
                    onRefresh = vm::refresh,
                    onLoadMore = vm::loadMore,
                    onLoadCatalogArtwork = vm::loadCatalogArtwork,
                    onRediscover = vm::rediscover,
                    onBlockChannel = vm::blockChannel,
                    onHideVideo = vm::hideVideo,
                    onDownload = download,
                    onToggleWatchLater = vm::toggleWatchLater,
                    onToggleFavorite = vm::toggleFavorite,
                    onAddToList = { addToListVideo = it },
                    onRemoveFromList = vm::removeFromList,
                    onToggleCardFavorite = vm::toggleCardFavorite,
                    onToggleCardSponsorBlock = vm::toggleCardSponsorBlock,
                    onToggleCardShowWatched = vm::toggleCardShowWatched,
                    onToggleCardExcludeContinueWatching =
                        vm::toggleCardExcludeContinueWatching,
                    onRemoveContinue = vm::removeContinueWatching,
                    onRemove = vm::removeCard,
                    onRename = { card, title -> vm.renameCard(card.id, title) },
                    onMoveCard = vm::moveCard,
                    onAddCard = { adding = true },
                    onSearch = {
                        // A notice left over from a previous visit would
                        // otherwise greet the next search.
                        vm.clearCardNotice()
                        searching = true
                    },
                    onDownloads = { downloadsOpen = true },
                    onProfiles = { profilesOpen = true },
                    // TV only: phones keep today's UI, and the lock is a
                    // TV-form-factor control anyway.
                    onAppLock = if (isTv) onManageLock else null,
                    // Mutually exclusive by form factor: a TV imports, a
                    // phone (or tablet) sends.
                    onSendToTv = if (isTv) null else ({ sendingToTv = true }),
                    onImportFromPhone = if (isTv) ({ importingFromPhone = true }) else null,
                    // Phone/tablet only for now: Discover's rows aren't
                    // D-pad-tuned yet.
                    onDiscover = if (isTv) null else ({ source ->
                        vm.clearCardNotice()
                        discoverSource = source
                    }),
                    onSettings = if (isTv) null else ({ settingsOpen = true })
                )
                if (adding) {
                    AddChannelDialog(
                        state = addState,
                        onQueryChange = vm::onAddQuery,
                        onTopicModeChange = vm::setTopicMode,
                        onListModeChange = vm::setListMode,
                        onAddTopic = { query ->
                            vm.addTopicCard(query) {
                                adding = false
                                vm.resetAddCard()
                            }
                        },
                        onAddList = { name ->
                            vm.addListCard(name) {
                                adding = false
                                vm.resetAddCard()
                            }
                        },
                        onPick = { channel ->
                            // Only close on an actual add: "already on
                            // board" or a resolution error both keep the
                            // dialog open so the user sees the notice.
                            vm.addChannelCard(channel) {
                                adding = false
                                vm.resetAddCard()
                            }
                        },
                        onDismiss = {
                            adding = false
                            vm.resetAddCard()
                        }
                    )
                }
            }
            // Hosted here, outside the board/search branches: the
            // picker must open over either surface.
            addToListVideo?.let { video ->
                AddToListDialog(
                    video = video,
                    lists = state.cards.filter { it.isList },
                    onPick = { card ->
                        vm.addToList(card, video)
                        addToListVideo = null
                    },
                    onCreate = { name ->
                        vm.addListCard(name, withVideo = video)
                        addToListVideo = null
                    },
                    onDismiss = { addToListVideo = null }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Progress written by the player lands in prefs while this screen is
        // stopped; re-reading here is what makes the resume bars appear.
        onResumed?.invoke()
    }
}
