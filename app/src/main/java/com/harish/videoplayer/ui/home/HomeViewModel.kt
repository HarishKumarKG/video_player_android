package com.harish.videoplayer.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.harish.videoplayer.data.files.FileRenamer
import com.harish.videoplayer.data.files.FolderRenamer
import com.harish.videoplayer.data.files.RenameResult
import com.harish.videoplayer.data.resume.ResumeRepository
import com.harish.videoplayer.data.settings.PlayerSettingsRepository
import com.harish.videoplayer.data.settings.SortRepository
import com.harish.videoplayer.data.settings.ThemeRepository
import com.harish.videoplayer.domain.model.PlayerSettings
import com.harish.videoplayer.data.video.VideoRepository
import com.harish.videoplayer.domain.library.BrowseDir
import com.harish.videoplayer.domain.library.VideoSearchIndex
import com.harish.videoplayer.domain.library.browse
import com.harish.videoplayer.domain.library.sortedFor
import com.harish.videoplayer.domain.library.storageRoots
import com.harish.videoplayer.domain.model.sortedByOrder
import com.harish.videoplayer.domain.resume.recentlyPlayed
import com.harish.videoplayer.domain.model.ThemeMode
import com.harish.videoplayer.domain.model.Video
import com.harish.videoplayer.domain.model.VideoSortOrder
import com.harish.videoplayer.domain.resume.ResumeEntry
import com.harish.videoplayer.playback.PlaybackController
import com.harish.videoplayer.playback.contentUri
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the videos screen shows. */
data class HomeUiState(
    val videos: List<Video> = emptyList(),
    val isLoading: Boolean = true,      // first load, nothing cached yet
    val isRefreshing: Boolean = false,  // re-scanning MediaStore
    val sortOrder: VideoSortOrder = VideoSortOrder.DATE_MODIFIED
)

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val videoRepository: VideoRepository,
    private val playbackController: PlaybackController,
    private val themeRepository: ThemeRepository,
    private val fileRenamer: FileRenamer,
    private val folderRenamer: FolderRenamer,
    resumeRepository: ResumeRepository,
    settingsRepository: PlayerSettingsRepository,
    private val sortRepository: SortRepository
) : ViewModel() {

    /** Resume / recently played switches (Settings screen). */
    val settings: StateFlow<PlayerSettings> = settingsRepository.settings

    // Starts with the sort you picked last time (saved on the phone)
    private val _state = MutableStateFlow(HomeUiState(sortOrder = sortRepository.videoSort))
    val state: StateFlow<HomeUiState> = _state.asStateFlow()

    /** Where you stopped each video: drives the red progress bars and "Recently played". */
    val resume: StateFlow<Map<Long, ResumeEntry>> = resumeRepository.entries

    val themeMode: StateFlow<ThemeMode> = themeRepository.themeMode

    /*
     * Work that goes over every video is done here, in the background, and kept while you're on
     * other screens. Coming back (e.g. swiping back from the player) then shows the list at once
     * instead of re-sorting thousands of videos on the main thread during the back animation.
     */

    /** Internal storage / SD card at the top level. */
    val roots: StateFlow<List<BrowseDir>> = _state
        .map { it.videos }
        .distinctUntilChanged()
        .map { it.storageRoots() }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** The "Recently played" strip (latest 10 half-watched videos). */
    val recent: StateFlow<List<Video>> = combine(_state.map { it.videos }.distinctUntilChanged(), resumeRepository.entries) { videos, entries ->
        recentlyPlayed(videos, entries)
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    // One folder's sub-folders + videos, remembered per folder until the video list changes
    private var listingFor: List<Video>? = null
    private val listings = HashMap<Pair<String, VideoSortOrder>, Pair<List<BrowseDir>, List<Video>>>()

    fun listing(videos: List<Video>, dir: String, sortOrder: VideoSortOrder): Pair<List<BrowseDir>, List<Video>> {
        if (listingFor !== videos) {
            listings.clear()
            listingFor = videos
        }
        return listings.getOrPut(dir to sortOrder) {
            videos.browse(dir).let { it.dirs.sortedFor(sortOrder) to it.videos.sortedByOrder(sortOrder) }
        }
    }

    /**
     * Search data, prepared in the background as soon as videos load (and again only when the
     * list changes), so the very first letter you type already searches instantly.
     */
    val searchIndex: StateFlow<VideoSearchIndex?> = _state
        .map { it.videos }
        .distinctUntilChanged()
        .map { videos -> VideoSearchIndex(videos) }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // One-time UI messages (shown as a Toast)
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    init {
        viewModelScope.launch {
            // 1. Show the cached list straight away
            val cached = videoRepository.loadCached()
            if (cached.isNotEmpty()) _state.update { it.copy(videos = cached, isLoading = false) }
            // 2. Then quietly re-scan MediaStore and swap in the fresh list
            loadVideos(userTriggered = false)
        }
    }

    /** Refresh button: re-scan MediaStore and report what changed. */
    fun refresh() {
        viewModelScope.launch { loadVideos(userTriggered = true) }
    }

    fun setSortOrder(order: VideoSortOrder) {
        sortRepository.videoSort = order // kept for next time
        _state.update { it.copy(sortOrder = order) }
    }

    /** Sun / moon button in the header. */
    fun toggleDarkMode(isDarkNow: Boolean) =
        themeRepository.setThemeMode(if (isDarkNow) ThemeMode.LIGHT else ThemeMode.DARK)

    /** Starts [videos] at [index]; the screen then opens the player. */
    fun play(videos: List<Video>, index: Int) = playbackController.play(videos, index)

    /** Renames the file on the phone (the ⋮ menu's "Rename"). */
    suspend fun rename(video: Video, newFileName: String): RenameResult =
        fileRenamer.rename(video.contentUri(), newFileName)

    /** Renames a folder on the phone (the folder row's ⋮ menu). Videos inside keep their resume spots. */
    suspend fun renameFolder(folderPath: String, newName: String): RenameResult =
        folderRenamer.rename(folderPath, newName)

    /** After a rename: re-read the list so the new name (and path) shows everywhere. */
    fun onRenamed() {
        viewModelScope.launch { loadVideos(userTriggered = false) }
    }

    private suspend fun loadVideos(userTriggered: Boolean) {
        if (_state.value.isRefreshing) return
        _state.update { it.copy(isRefreshing = true) }

        val before = _state.value.videos
        val fresh = try {
            videoRepository.refresh()
        } catch (e: Exception) {
            _state.update { it.copy(isLoading = false, isRefreshing = false) }
            if (userTriggered) _messages.tryEmit("Couldn't load videos")
            return
        }

        _state.update { it.copy(videos = fresh, isLoading = false, isRefreshing = false) }

        if (userTriggered) {
            val oldIds = before.mapTo(HashSet()) { it.id }
            val added = fresh.count { it.id !in oldIds }
            _messages.tryEmit(
                when {
                    added == 1 -> "1 new video found"
                    added > 1 -> "$added new videos found"
                    else -> "Video list is up to date"
                }
            )
        }
    }
}
