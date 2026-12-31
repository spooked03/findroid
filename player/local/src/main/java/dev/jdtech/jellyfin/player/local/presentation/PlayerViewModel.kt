package dev.jdtech.jellyfin.player.local.presentation

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.core.net.toUri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.jdtech.jellyfin.models.FindroidSegment
import dev.jdtech.jellyfin.models.FindroidSegmentType
import dev.jdtech.jellyfin.player.core.domain.models.PlayerChapter
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import dev.jdtech.jellyfin.player.core.domain.models.Trickplay
import dev.jdtech.jellyfin.player.local.R
import dev.jdtech.jellyfin.player.local.domain.PlayerBackendSelector
import dev.jdtech.jellyfin.player.local.domain.PlaylistManager
import dev.jdtech.jellyfin.player.local.domain.RememberedTrackSelection
import dev.jdtech.jellyfin.player.local.domain.ResolvedTrackSelection
import dev.jdtech.jellyfin.player.local.domain.TrackSelectionResolver
import dev.jdtech.jellyfin.player.local.domain.TrackSelectionStore
import dev.jdtech.jellyfin.player.local.mpv.MPVPlayer
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.settings.domain.Constants
import java.util.UUID
import javax.inject.Inject
import kotlin.math.ceil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.PlayMethod
import timber.log.Timber

@HiltViewModel
class PlayerViewModel
@Inject
constructor(
    private val application: Application,
    private val playlistManager: PlaylistManager,
    private val repository: JellyfinRepository,
    private val appPreferences: AppPreferences,
    private val trackSelectionStore: TrackSelectionStore,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel(), Player.Listener {
    private val _player = MutableStateFlow<Player?>(null)
    val playerFlow = _player.asStateFlow()
    val player: Player?
        get() = _player.value

    private val configuredBackend: String = appPreferences.getValue(appPreferences.playerBackend)
    private var activeBackend: String? = null
    private val audioAttributes: AudioAttributes

    private val _uiState =
        MutableStateFlow(
            UiState(
                currentItemTitle = "",
                currentSegment = null,
                currentSkipButtonStringRes = R.string.player_controls_skip_intro,
                currentTrickplay = null,
                currentChapters = emptyList(),
                fileLoaded = false,
            ),
        )
    val uiState = _uiState.asStateFlow()

    private val eventsChannel = Channel<PlayerEvents>()
    val eventsChannelFlow = eventsChannel.receiveAsFlow()

    data class UiState(
        val currentItemTitle: String,
        val currentSegment: FindroidSegment?,
        val currentSkipButtonStringRes: Int,
        val currentTrickplay: Trickplay?,
        val currentChapters: List<PlayerChapter>,
        val fileLoaded: Boolean,
    )

    private var items: MutableList<PlayerItem> = mutableListOf()

    private data class TrackResolutionState(
        val player: Player,
        val itemId: UUID,
        var audioResolved: Boolean = false,
        var subtitleResolved: Boolean = false,
        var userOverrodeAudio: Boolean = false,
        var userOverrodeSubtitle: Boolean = false,
        var externalSubtitlesSettled: Boolean = false,
    )

    private data class ActivePlaybackSession(
        val itemId: UUID,
        val mediaSourceId: String,
        val playSessionId: String?,
        val playMethod: PlayMethod,
        var lastPositionMs: Long = 0L,
        var lastDurationMs: Long = C.TIME_UNSET,
    )

    private var trackResolutionState: TrackResolutionState? = null
    private var activePlaybackSession: ActivePlaybackSession? = null
    private val transcodeFallbackAttemptedItemIds: MutableSet<UUID> = mutableSetOf()
    private var initJob: Job? = null
    private var transitionJob: Job? = null
    private var endOfItemJob: Job? = null
    private var subtitleDeferFallbackJob: Job? = null
    private var errorFallbackJob: Job? = null

    var onBeforePlayerRelease: ((Player) -> Unit)? = null
    var onPlayerCreated: ((Player) -> Unit)? = null

    var playWhenReady = true
    var isPausedInBackground = false
    private var currentMediaItemIndex = savedStateHandle["mediaItemIndex"] ?: 0
    private var playbackPosition: Long = savedStateHandle["position"] ?: 0
    private var currentMediaItemSegments: List<FindroidSegment> = emptyList()

    // Segments preferences
    var segmentsSkipButton: Boolean = false
    private var segmentsSkipButtonTypes: Set<String> = emptySet()
    var segmentsSkipButtonDuration: Long = 0L
    var segmentsAutoSkip: Boolean = false
    private var segmentsAutoSkipTypes: Set<String> = emptySet()
    private var segmentsAutoSkipMode: String = "always"

    var playbackSpeed: Float = 1f

    var isInPictureInPictureMode: Boolean = false

    init {
        segmentsSkipButton = appPreferences.getValue(appPreferences.playerMediaSegmentsSkipButton)
        segmentsSkipButtonTypes =
            appPreferences.getValue(appPreferences.playerMediaSegmentsSkipButtonType)
        segmentsSkipButtonDuration =
            appPreferences.getValue(appPreferences.playerMediaSegmentsSkipButtonDuration)
        segmentsAutoSkip = appPreferences.getValue(appPreferences.playerMediaSegmentsAutoSkip)
        segmentsAutoSkipTypes =
            appPreferences.getValue(appPreferences.playerMediaSegmentsAutoSkipType)
        segmentsAutoSkipMode =
            appPreferences.getValue(appPreferences.playerMediaSegmentsAutoSkipMode)

        audioAttributes =
            AudioAttributes.Builder()
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .setUsage(C.USAGE_MEDIA)
                .build()

        if (configuredBackend != PlayerBackendSelector.BACKEND_AUTO) {
            val initialPlayer = buildPlayer(configuredBackend)
            initialPlayer.addListener(this)
            activeBackend = configuredBackend
            _player.value = initialPlayer
        }
    }

    private fun buildTrackSelector(): DefaultTrackSelector {
        return DefaultTrackSelector(application).apply {
            setParameters(
                buildUponParameters()
                    .setTunnelingEnabled(true)
                    .setPreferredAudioLanguage(
                        appPreferences.getValue(appPreferences.preferredAudioLanguage),
                    )
                    .setPreferredTextLanguage(
                        appPreferences.getValue(appPreferences.preferredSubtitleLanguage),
                    ),
            )
        }
    }

    private fun buildBaseTrackSelectionParameters(): TrackSelectionParameters {
        return TrackSelectionParameters.DEFAULT.buildUpon()
            .setPreferredAudioLanguage(
                appPreferences.getValue(appPreferences.preferredAudioLanguage),
            )
            .setPreferredTextLanguage(
                appPreferences.getValue(appPreferences.preferredSubtitleLanguage),
            )
            .build()
    }

    private fun buildPlayer(backend: String): Player {
        return when (backend) {
            PlayerBackendSelector.BACKEND_EXOPLAYER -> {
                val renderersFactory =
                    DefaultRenderersFactory(application)
                        .setExtensionRendererMode(
                            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON,
                        )
                ExoPlayer.Builder(application, renderersFactory)
                    .setAudioAttributes(audioAttributes, true)
                    .setTrackSelector(buildTrackSelector())
                    .setSeekBackIncrementMs(
                        appPreferences.getValue(appPreferences.playerSeekBackInc),
                    )
                    .setSeekForwardIncrementMs(
                        appPreferences.getValue(appPreferences.playerSeekForwardInc),
                    )
                    .setPauseAtEndOfMediaItems(true)
                    .build()
            }
            PlayerBackendSelector.BACKEND_MPV -> {
                MPVPlayer.Builder(application)
                    .setAudioAttributes(audioAttributes, true)
                    .setTrackSelectionParameters(buildBaseTrackSelectionParameters())
                    .setSeekBackIncrementMs(
                        appPreferences.getValue(appPreferences.playerSeekBackInc),
                    )
                    .setSeekForwardIncrementMs(
                        appPreferences.getValue(appPreferences.playerSeekForwardInc),
                    )
                    .setPauseAtEndOfMediaItems(true)
                    .setVideoOutput(appPreferences.getValue(appPreferences.playerMpvVo))
                    .setAudioOutput(appPreferences.getValue(appPreferences.playerMpvAo))
                    .setHwDec(appPreferences.getValue(appPreferences.playerMpvHwdec))
                    .build()
            }
            else -> throw RuntimeException("$backend is not a valid player backend")
        }
    }

    private fun ensurePlayerForItem(item: PlayerItem): Player {
        val targetBackend = PlayerBackendSelector.selectBackend(configuredBackend, item)
        val existingPlayer = _player.value
        if (activeBackend == targetBackend && existingPlayer != null) {
            return existingPlayer
        }

        Timber.d(
            "Switching player backend from %s to %s for %s (%sx%s, hdr=%s, transcoding=%s)",
            activeBackend,
            targetBackend,
            item.name,
            item.videoWidth,
            item.videoHeight,
            item.isHdr,
            item.isTranscoding,
        )

        existingPlayer?.removeListener(this)
        existingPlayer?.playWhenReady = false
        existingPlayer?.let { onBeforePlayerRelease?.invoke(it) }
        existingPlayer?.release()
        endOfItemJob?.cancel()
        endOfItemJob = null
        subtitleDeferFallbackJob?.cancel()
        subtitleDeferFallbackJob = null
        trackResolutionState = null

        val newPlayer = buildPlayer(targetBackend)
        newPlayer.addListener(this)
        if (playbackSpeed != 1f) {
            newPlayer.setPlaybackSpeed(playbackSpeed)
        }
        activeBackend = targetBackend
        _player.value = newPlayer
        onPlayerCreated?.invoke(newPlayer)
        return newPlayer
    }

    fun initializePlayer(itemId: UUID, itemKind: String, startFromBeginning: Boolean) {
        snapshotActiveSessionProgress(_player.value)
        activePlaybackSession?.let { previousSession ->
            activePlaybackSession = null
            stopPlaybackSessionAsync(previousSession)
        }
        initJob?.cancel()
        transitionJob?.cancel()
        endOfItemJob?.cancel()
        subtitleDeferFallbackJob?.cancel()
        errorFallbackJob?.cancel()
        transcodeFallbackAttemptedItemIds.clear()
        initJob = viewModelScope.launch {
            val startItem =
                try {
                    playlistManager.getInitialItem(
                        itemId = itemId,
                        itemKind = BaseItemKind.fromName(itemKind),
                        mediaSourceIndex = null,
                        startFromBeginning = startFromBeginning,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e)
                    Toast.makeText(application, e.localizedMessage, Toast.LENGTH_LONG).show()
                    null
                }

            if (startItem == null) {
                Timber.e("No start item, stopping player initialization")
                return@launch
            }

            val activePlayer = ensurePlayerForItem(startItem)

            items = listOfNotNull(startItem).toMutableList()
            currentMediaItemIndex = items.indexOf(startItem)

            val mediaItems = mutableListOf<MediaItem>()
            try {
                for (item in items) {
                    mediaItems.add(item.toMediaItem())
                }
            } catch (e: Exception) {
                Timber.e(e)
            }

            val startPosition =
                if (playbackPosition == 0L) {
                    items.getOrNull(currentMediaItemIndex)?.playbackPosition ?: C.TIME_UNSET
                } else {
                    playbackPosition
                }
            playbackPosition = 0L

            trackResolutionState = null
            clearTrackSelectionOverrides(activePlayer)
            activePlayer.setMediaItems(mediaItems, 0, startPosition)
            activePlayer.prepare()
            activePlayer.playWhenReady = playWhenReady && !isPausedInBackground
        }
    }

    private fun PlayerItem.toMediaItem(): MediaItem {
        val streamUrl = mediaSourceUri
        val mediaSubtitles = externalSubtitles.mapIndexed { index, externalSubtitle ->
            MediaItem.SubtitleConfiguration.Builder(externalSubtitle.uri)
                .setId(TrackSelectionResolver.buildExternalSubtitleId(externalSubtitle, index))
                .setLabel(
                    externalSubtitle.title.ifBlank { application.getString(R.string.external) },
                )
                .setMimeType(externalSubtitle.mimeType)
                .setLanguage(externalSubtitle.language.ifBlank { null })
                .build()
        }

        val mediaItemBuilder =
            MediaItem.Builder()
                .setMediaId(itemId.toString())
                .setUri(streamUrl)
                .setMediaMetadata(MediaMetadata.Builder().setTitle(name).build())
                .setSubtitleConfigurations(mediaSubtitles)
        val isHlsStream =
            isTranscoding &&
                (streamUrl.toUri().path?.endsWith(".m3u8", ignoreCase = true)
                    ?: streamUrl.contains(".m3u8", ignoreCase = true))
        if (isHlsStream) {
            mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }
        val mediaItem = mediaItemBuilder.build()

        return mediaItem
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun releasePlayer() {
        val currentPlayer = _player.value
        snapshotActiveSessionProgress(currentPlayer)
        val session = activePlaybackSession
        activePlaybackSession = null
        val position =
            if (
                currentPlayer != null &&
                    session != null &&
                    currentPlayer.currentMediaItem?.mediaId == session.itemId.toString()
            ) {
                currentPlayer.currentPosition.coerceAtLeast(0L)
            } else {
                session?.lastPositionMs ?: 0L
            }
        val duration =
            if (
                currentPlayer != null &&
                    session != null &&
                    currentPlayer.currentMediaItem?.mediaId == session.itemId.toString()
            ) {
                currentPlayer.duration
            } else {
                session?.lastDurationMs ?: C.TIME_UNSET
            }
        val playedPercentage = calculatePlayedPercentage(position, duration)
        if (session != null && (playedPercentage >= 0 || session.playSessionId != null)) {
            GlobalScope.launch {
                delay(200L)
                try {
                    Timber.d("Sending playback stop")
                    repository.postPlaybackStop(
                        itemId = session.itemId,
                        positionTicks = position.times(10000),
                        playedPercentage = playedPercentage,
                        mediaSourceId = session.mediaSourceId,
                        playSessionId = session.playSessionId,
                    )
                } catch (e: Exception) {
                    Timber.e(e)
                }
            }
        }

        initJob?.cancel()
        transitionJob?.cancel()
        endOfItemJob?.cancel()
        subtitleDeferFallbackJob?.cancel()
        errorFallbackJob?.cancel()
        transcodeFallbackAttemptedItemIds.clear()
        _uiState.update { it.copy(currentTrickplay = null) }
        playWhenReady = false
        playbackPosition = 0L
        currentMediaItemIndex = 0
        currentPlayer?.removeListener(this)
        currentPlayer?.let { onBeforePlayerRelease?.invoke(it) }
        currentPlayer?.release()
        onBeforePlayerRelease = null
        onPlayerCreated = null
        trackResolutionState = null
        _player.value = null
        activeBackend = null
    }

    fun updatePlaybackProgress() {
        Timber.d("Updating playback progress")
        viewModelScope.launch(Dispatchers.Main) {
            val currentPlayer = _player.value ?: return@launch
            val positionMs = currentPlayer.currentPosition.coerceAtLeast(0L)
            savedStateHandle["position"] = positionMs
            snapshotActiveSessionProgress(currentPlayer)
            if (
                currentPlayer.currentMediaItem != null &&
                    currentPlayer.currentMediaItem!!.mediaId.isNotEmpty()
            ) {
                val itemId = UUID.fromString(currentPlayer.currentMediaItem!!.mediaId)
                val currentItem = getCurrentPlayerItem(currentPlayer)
                try {
                    repository.postPlaybackProgress(
                        itemId = itemId,
                        positionTicks = positionMs.times(10000),
                        isPaused = !currentPlayer.isPlaying,
                        mediaSourceId = currentItem?.mediaSourceId,
                        playSessionId = currentItem?.playSessionId,
                        playMethod = currentItem?.playMethod() ?: PlayMethod.DIRECT_PLAY,
                    )
                } catch (e: Exception) {
                    Timber.e(e)
                }
            }
        }
    }

    fun updateCurrentSegment() {
        Timber.d("Updating current segment")
        viewModelScope.launch(Dispatchers.Main) {
            val currentPlayer = _player.value ?: return@launch
            if (currentMediaItemSegments.isEmpty()) {
                return@launch
            }

            val milliSeconds = currentPlayer.currentPosition

            // Get current segment, - 100 milliseconds to avoid showing button after segment ends
            val currentSegment = currentMediaItemSegments.find { segment ->
                milliSeconds in segment.startTicks..<(segment.endTicks - 100L)
            }

            if (currentSegment == null) {
                // Remove button if not pressed and there is no current segment
                if (_uiState.value.currentSegment != null) {
                    _uiState.update { it.copy(currentSegment = null) }
                }
                return@launch
            }

            Timber.tag("SegmentInfo").d("currentSegment: %s", currentSegment)

            if (
                segmentsAutoSkip &&
                    segmentsAutoSkipTypes.contains(currentSegment.type.toString()) &&
                    (segmentsAutoSkipMode == Constants.PlayerMediaSegmentsAutoSkip.ALWAYS ||
                        (segmentsAutoSkipMode == Constants.PlayerMediaSegmentsAutoSkip.PIP &&
                            isInPictureInPictureMode))
            ) {
                // Auto Skip segment
                skipSegment(currentSegment)
            } else if (segmentsSkipButtonTypes.contains(currentSegment.type.toString())) {
                // Skip Button segment
                _uiState.update {
                    it.copy(
                        currentSegment = currentSegment,
                        currentSkipButtonStringRes = getSkipButtonTextStringId(currentSegment),
                    )
                }
            } else {
                _uiState.update { it.copy(currentSegment = null) }
            }
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        Timber.d("Playing MediaItem: ${mediaItem?.mediaId}")
        val currentPlayer = _player.value ?: return
        savedStateHandle["mediaItemIndex"] = currentPlayer.currentMediaItemIndex
        val transitionedItem =
            mediaItem?.mediaId?.let { id -> items.firstOrNull { it.itemId.toString() == id } }
        val previousSession = activePlaybackSession
        if (previousSession != null && previousSession.itemId != transitionedItem?.itemId) {
            activePlaybackSession = null
            stopPlaybackSessionAsync(previousSession)
        }
        if (transitionedItem != null) {
            val targetBackend =
                PlayerBackendSelector.selectBackend(configuredBackend, transitionedItem)
            val existingState = trackResolutionState
            val isNewItem =
                existingState == null ||
                    existingState.player !== currentPlayer ||
                    existingState.itemId != transitionedItem.itemId
            if (targetBackend == activeBackend && isNewItem) {
                trackResolutionState =
                    TrackResolutionState(player = currentPlayer, itemId = transitionedItem.itemId)
                clearTrackSelectionOverrides(currentPlayer)
            }
        }
        transitionJob?.cancel()
        endOfItemJob?.cancel()
        subtitleDeferFallbackJob?.cancel()
        errorFallbackJob?.cancel()
        transitionJob = viewModelScope.launch {
            try {
                val activePlayer = _player.value ?: return@launch
                val item =
                    items.firstOrNull {
                        it.itemId.toString() == activePlayer.currentMediaItem?.mediaId
                    } ?: return@launch

                val targetBackend = PlayerBackendSelector.selectBackend(configuredBackend, item)
                if (targetBackend != activeBackend) {
                    val newPlayer = ensurePlayerForItem(item)
                    playlistManager.resetLoadedItems(item)
                    items = mutableListOf(item)
                    currentMediaItemIndex = 0
                    newPlayer.setMediaItems(
                        listOf(item.toMediaItem()),
                        0,
                        item.playbackPosition,
                    )
                    newPlayer.prepare()
                    newPlayer.playWhenReady = playWhenReady && !isPausedInBackground
                    return@launch
                }

                val itemTitle =
                    if (item.parentIndexNumber != null && item.indexNumber != null) {
                        if (item.indexNumberEnd == null) {
                            "S${item.parentIndexNumber}:E${item.indexNumber} - ${item.name}"
                        } else {
                            "S${item.parentIndexNumber}:E${item.indexNumber}-${item.indexNumberEnd} - ${item.name}"
                        }
                    } else {
                        item.name
                    }
                _uiState.update {
                    it.copy(
                        currentItemTitle = itemTitle,
                        currentSegment = null,
                        currentChapters = item.chapters,
                        fileLoaded = false,
                    )
                }

                activePlaybackSession =
                    ActivePlaybackSession(
                        itemId = item.itemId,
                        mediaSourceId = item.mediaSourceId,
                        playSessionId = item.playSessionId,
                        playMethod = item.playMethod(),
                        lastPositionMs = item.playbackPosition.coerceAtLeast(0L),
                    )
                repository.postPlaybackStart(
                    itemId = item.itemId,
                    mediaSourceId = item.mediaSourceId,
                    playSessionId = item.playSessionId,
                    playMethod = item.playMethod(),
                )
                if (activePlayer !== _player.value) return@launch

                if (segmentsSkipButton || segmentsAutoSkip) {
                    getSegments(item.itemId)
                    if (activePlayer !== _player.value) return@launch
                }

                if (appPreferences.getValue(appPreferences.playerTrickplay)) {
                    getTrickplay(item)
                    if (activePlayer !== _player.value) return@launch
                }

                playlistManager.setCurrentMediaItemIndex(item.itemId)

                var currentIndex = items.indexOfFirst { it.itemId == item.itemId }
                if (currentIndex < 0) return@launch

                val previousItem = playlistManager.getPreviousPlayerItem()
                if (activePlayer !== _player.value) return@launch
                if (previousItem != null) {
                    val insertIndex = currentIndex.coerceIn(0, items.size)
                    items.add(insertIndex, previousItem)
                    activePlayer.addMediaItem(insertIndex, previousItem.toMediaItem())
                    currentIndex++
                }

                val nextItem = playlistManager.getNextPlayerItem()
                if (activePlayer !== _player.value) return@launch
                if (nextItem != null) {
                    val insertIndex = (currentIndex + 1).coerceIn(0, items.size)
                    items.add(insertIndex, nextItem)
                    activePlayer.addMediaItem(insertIndex, nextItem.toMediaItem())
                }

                Timber.tag("PlayerItems").d(items.map { it.indexNumber }.toString())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e)
            }
        }
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        val currentPlayer = _player.value ?: return
        if (
            !isPausedInBackground &&
                reason != Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM
        ) {
            this.playWhenReady = playWhenReady
        }
        // Report playback stopped for current item and transition to the next one
        if (
            !playWhenReady &&
                reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM &&
                currentPlayer.playbackState == ExoPlayer.STATE_READY
        ) {
            endOfItemJob?.cancel()
            endOfItemJob = viewModelScope.launch {
                val activePlayer = _player.value ?: return@launch
                if (activePlayer !== currentPlayer) return@launch
                val currentItem = getCurrentPlayerItem(activePlayer)
                val mediaId = activePlayer.currentMediaItem?.mediaId
                val position = activePlayer.currentPosition.coerceAtLeast(0L)
                val duration = activePlayer.duration
                val playedPercentage = calculatePlayedPercentage(position, duration)
                try {
                    if (mediaId != null) {
                        val stopItemId = UUID.fromString(mediaId)
                        if (activePlaybackSession?.itemId == stopItemId) {
                            activePlaybackSession = null
                        }
                        if (playedPercentage >= 0 || currentItem?.playSessionId != null) {
                            repository.postPlaybackStop(
                                itemId = stopItemId,
                                positionTicks = position.times(10000),
                                playedPercentage = playedPercentage,
                                mediaSourceId = currentItem?.mediaSourceId,
                                playSessionId = currentItem?.playSessionId,
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e)
                }
                if (
                    activePlayer !== _player.value ||
                        isPausedInBackground ||
                        activePlayer.currentMediaItem?.mediaId != mediaId
                ) {
                    return@launch
                }
                this@PlayerViewModel.playWhenReady = true
                activePlayer.seekToNextMediaItem()
                if (activePlayer === _player.value && !isPausedInBackground) {
                    activePlayer.play()
                }
            }
        }
    }

    override fun onPlaybackStateChanged(state: Int) {
        var stateString = "UNKNOWN_STATE             -"
        when (state) {
            ExoPlayer.STATE_IDLE -> {
                stateString = "ExoPlayer.STATE_IDLE      -"
            }
            ExoPlayer.STATE_BUFFERING -> {
                stateString = "ExoPlayer.STATE_BUFFERING -"
            }
            ExoPlayer.STATE_READY -> {
                stateString = "ExoPlayer.STATE_READY     -"
                snapshotActiveSessionProgress(_player.value)
                _uiState.update { it.copy(fileLoaded = true) }
            }
            ExoPlayer.STATE_ENDED -> {
                stateString = "ExoPlayer.STATE_ENDED     -"
                eventsChannel.trySend(PlayerEvents.NavigateBack)
            }
        }
        Timber.d("Changed player state to $stateString")
    }

    override fun onPlayerError(error: PlaybackException) {
        Timber.tag("PlayerError")
            .w(
                error,
                "Player error code=%d (%s) backend=%s",
                error.errorCode,
                error.errorCodeName,
                activeBackend,
            )
        if (!isRecoverableWithForcedTranscoding(error)) return
        val currentPlayer = _player.value ?: return
        val currentItem = getCurrentPlayerItem(currentPlayer) ?: return
        if (!currentItem.hasServerDefaults) return
        if (!transcodeFallbackAttemptedItemIds.add(currentItem.itemId)) return

        val resumePosition =
            if (currentPlayer.duration != C.TIME_UNSET && currentPlayer.duration > 0L) {
                currentPlayer.currentPosition.coerceAtLeast(0L)
            } else {
                currentPlayer.currentPosition.coerceAtLeast(0L).takeIf { it > 0L }
                    ?: currentItem.playbackPosition.coerceAtLeast(0L)
            }
        Timber.tag("PlayerError")
            .w(
                "Playback error (%s) for item=%s (%s, wasTranscoding=%s); retrying with forced server transcoding at %dms",
                error.errorCodeName,
                currentItem.itemId,
                currentItem.name,
                currentItem.isTranscoding,
                resumePosition,
            )

        snapshotActiveSessionProgress(currentPlayer)
        activePlaybackSession?.let { previousSession ->
            activePlaybackSession = null
            stopPlaybackSessionAsync(previousSession)
        }

        transitionJob?.cancel()
        endOfItemJob?.cancel()
        subtitleDeferFallbackJob?.cancel()
        errorFallbackJob?.cancel()
        errorFallbackJob = viewModelScope.launch {
            val transcodedItem =
                playlistManager.reloadItemForForcedTranscoding(currentItem, resumePosition)
                    ?: return@launch
            if (
                _player.value !== currentPlayer ||
                    currentPlayer.currentMediaItem?.mediaId != currentItem.itemId.toString()
            ) {
                return@launch
            }

            val targetPlayer = ensurePlayerForItem(transcodedItem)
            playlistManager.resetLoadedItems(transcodedItem, isForcedTranscode = true)
            items = mutableListOf(transcodedItem)
            currentMediaItemIndex = 0
            trackResolutionState = null
            clearTrackSelectionOverrides(targetPlayer)
            errorFallbackJob = null
            targetPlayer.setMediaItems(
                listOf(transcodedItem.toMediaItem()),
                0,
                resumePosition,
            )
            targetPlayer.prepare()
            targetPlayer.playWhenReady = playWhenReady && !isPausedInBackground
        }
    }

    private fun isRecoverableWithForcedTranscoding(error: PlaybackException): Boolean {
        return when (error.errorCode) {
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED -> true
            else -> false
        }
    }

    override fun onCleared() {
        super.onCleared()
        Timber.d("Clearing Player ViewModel")
        releasePlayer()
    }

    override fun onTracksChanged(tracks: Tracks) {
        val currentPlayer = _player.value ?: return
        if (tracks.groups.isEmpty()) return

        val currentItem = getCurrentPlayerItem(currentPlayer) ?: return
        val state = getOrCreateTrackResolutionState(currentPlayer, currentItem.itemId)
        if (state.audioResolved && state.subtitleResolved) return

        val scopeKey = currentItem.trackSelectionScopeKey()
        val legacyScopeKey = currentItem.legacyTrackSelectionScopeKey()
        val allAudioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        val audioGroups = allAudioGroups.filter { it.isSupported }
        val allSubtitleGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        val subtitleGroups = allSubtitleGroups.filter { it.isSupported }

        val currentParams = currentPlayer.trackSelectionParameters
        val builder = currentParams.buildUpon()
        var paramsChanged = false

        if (!state.audioResolved && !state.userOverrodeAudio && audioGroups.isNotEmpty()) {
            val rememberedAudio =
                trackSelectionStore.getSelection(scopeKey, C.TRACK_TYPE_AUDIO)
                    ?: trackSelectionStore.getSelection(legacyScopeKey, C.TRACK_TYPE_AUDIO)
            val preferredAudio = appPreferences.getValue(appPreferences.preferredAudioLanguage)
            val resolution =
                TrackSelectionResolver.resolveTrackSelection(
                    trackType = C.TRACK_TYPE_AUDIO,
                    item = currentItem,
                    availableGroups = allAudioGroups,
                    rememberedSelection = rememberedAudio,
                    preferredLanguage = preferredAudio,
                )
            if (resolution != ResolvedTrackSelection.Defer) {
                state.audioResolved = true
                if (
                    applyResolvedTrackSelection(
                        builder = builder,
                        currentParams = currentParams,
                        currentPlayer = currentPlayer,
                        trackType = C.TRACK_TYPE_AUDIO,
                        groups = audioGroups,
                        resolution = resolution,
                    )
                ) {
                    paramsChanged = true
                }
            }
        }

        val hasMediaTracks =
            tracks.groups.any {
                it.type == C.TRACK_TYPE_VIDEO ||
                    it.type == C.TRACK_TYPE_AUDIO ||
                    it.type == C.TRACK_TYPE_TEXT
            }
        if (!state.subtitleResolved && !state.userOverrodeSubtitle && hasMediaTracks) {
            val rememberedSubtitle =
                trackSelectionStore.getSelection(scopeKey, C.TRACK_TYPE_TEXT)
                    ?: trackSelectionStore.getSelection(legacyScopeKey, C.TRACK_TYPE_TEXT)
            val preferredSubtitle =
                appPreferences.getValue(appPreferences.preferredSubtitleLanguage)
            val expectAsyncExternalSubtitles =
                currentPlayer is MPVPlayer && !state.externalSubtitlesSettled
            val resolution =
                TrackSelectionResolver.resolveTrackSelection(
                    trackType = C.TRACK_TYPE_TEXT,
                    item = currentItem,
                    availableGroups = allSubtitleGroups,
                    rememberedSelection = rememberedSubtitle,
                    preferredLanguage = preferredSubtitle,
                    expectAsyncExternalSubtitles = expectAsyncExternalSubtitles,
                )
            if (resolution == ResolvedTrackSelection.Defer) {
                if (expectAsyncExternalSubtitles && subtitleDeferFallbackJob?.isActive != true) {
                    subtitleDeferFallbackJob = viewModelScope.launch {
                        delay(EXTERNAL_SUBTITLE_DEFER_TIMEOUT_MS)
                        if (
                            _player.value === currentPlayer &&
                                trackResolutionState === state &&
                                !state.subtitleResolved
                        ) {
                            state.externalSubtitlesSettled = true
                            onTracksChanged(currentPlayer.currentTracks)
                        }
                    }
                }
            } else {
                subtitleDeferFallbackJob?.cancel()
                subtitleDeferFallbackJob = null
                state.subtitleResolved = true
                if (
                    applyResolvedTrackSelection(
                        builder = builder,
                        currentParams = currentParams,
                        currentPlayer = currentPlayer,
                        trackType = C.TRACK_TYPE_TEXT,
                        groups = subtitleGroups,
                        resolution = resolution,
                    )
                ) {
                    paramsChanged = true
                }
            }
        }

        if (paramsChanged) {
            currentPlayer.trackSelectionParameters = builder.build()
        }
    }

    private fun applyResolvedTrackSelection(
        builder: TrackSelectionParameters.Builder,
        currentParams: TrackSelectionParameters,
        currentPlayer: Player,
        trackType: @C.TrackType Int,
        groups: List<Tracks.Group>,
        resolution: ResolvedTrackSelection,
    ): Boolean {
        return when (resolution) {
            is ResolvedTrackSelection.Select -> {
                val targetGroup = groups.getOrNull(resolution.groupIndex) ?: return false
                val isDisabled = currentParams.disabledTrackTypes.contains(trackType)
                val existingOverride = currentParams.overrides[targetGroup.mediaTrackGroup]
                val needsExplicitPinOnMpv = currentPlayer is MPVPlayer && existingOverride == null
                if (targetGroup.isSelected && !isDisabled && !needsExplicitPinOnMpv) {
                    false
                } else {
                    builder
                        .setOverrideForType(TrackSelectionOverride(targetGroup.mediaTrackGroup, 0))
                        .setTrackTypeDisabled(trackType, false)
                    true
                }
            }
            ResolvedTrackSelection.Disable -> {
                val alreadyDisabled =
                    currentParams.disabledTrackTypes.contains(trackType) &&
                        groups.none { it.isSelected }
                if (alreadyDisabled) {
                    false
                } else {
                    builder.clearOverridesOfType(trackType).setTrackTypeDisabled(trackType, true)
                    true
                }
            }
            ResolvedTrackSelection.Defer,
            ResolvedTrackSelection.KeepDefault -> false
        }
    }

    private fun PlayerItem.legacyTrackSelectionScopeKey(): String = (seriesId ?: itemId).toString()

    private fun PlayerItem.trackSelectionScopeKey(): String {
        val userId = runCatching { repository.getUserId() }.getOrNull()
        val itemKey = legacyTrackSelectionScopeKey()
        return if (userId != null) "${userId}_$itemKey" else itemKey
    }

    private fun PlayerItem.playMethod(): PlayMethod =
        if (isTranscoding) PlayMethod.TRANSCODE else PlayMethod.DIRECT_PLAY

    private fun calculatePlayedPercentage(positionMs: Long, durationMs: Long): Int {
        if (durationMs == C.TIME_UNSET || durationMs <= 0L) return -1
        return ((positionMs.coerceAtLeast(0L) * 100L) / durationMs).toInt().coerceIn(0, 100)
    }

    private fun snapshotActiveSessionProgress(currentPlayer: Player?) {
        val player = currentPlayer ?: return
        val session = activePlaybackSession ?: return
        if (player.currentMediaItem?.mediaId != session.itemId.toString()) return
        val duration = player.duration
        if (duration != C.TIME_UNSET && duration > 0L) {
            session.lastPositionMs = player.currentPosition.coerceAtLeast(0L)
            session.lastDurationMs = duration
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun stopPlaybackSessionAsync(session: ActivePlaybackSession) {
        val playedPercentage =
            calculatePlayedPercentage(session.lastPositionMs, session.lastDurationMs)
        if (playedPercentage < 0 && session.playSessionId == null) return
        GlobalScope.launch {
            try {
                Timber.d("Sending playback stop for previous item %s", session.itemId)
                repository.postPlaybackStop(
                    itemId = session.itemId,
                    positionTicks = session.lastPositionMs.times(10000),
                    playedPercentage = playedPercentage,
                    mediaSourceId = session.mediaSourceId,
                    playSessionId = session.playSessionId,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e)
            }
        }
    }

    private fun getCurrentPlayerItem(currentPlayer: Player): PlayerItem? {
        val mediaId = currentPlayer.currentMediaItem?.mediaId ?: return null
        return items.firstOrNull { it.itemId.toString() == mediaId }
    }

    private fun getOrCreateTrackResolutionState(
        currentPlayer: Player,
        itemId: UUID,
    ): TrackResolutionState {
        val existing = trackResolutionState
        if (existing != null && existing.player === currentPlayer && existing.itemId == itemId) {
            return existing
        }
        subtitleDeferFallbackJob?.cancel()
        subtitleDeferFallbackJob = null
        return TrackResolutionState(player = currentPlayer, itemId = itemId).also {
            trackResolutionState = it
        }
    }

    private fun clearTrackSelectionOverrides(currentPlayer: Player) {
        val params = currentPlayer.trackSelectionParameters
        val hasOverrides =
            params.overrides.keys.any {
                it.type == C.TRACK_TYPE_AUDIO || it.type == C.TRACK_TYPE_TEXT
            }
        val hasDisabled =
            params.disabledTrackTypes.contains(C.TRACK_TYPE_AUDIO) ||
                params.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        if (!hasOverrides && !hasDisabled) return
        currentPlayer.trackSelectionParameters =
            params
                .buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .build()
    }

    fun switchToTrack(trackType: @C.TrackType Int, index: Int) {
        val currentPlayer = _player.value ?: return
        val currentItem = getCurrentPlayerItem(currentPlayer)
        val state = currentItem?.let { getOrCreateTrackResolutionState(currentPlayer, it.itemId) }
        val allTypeGroups = currentPlayer.currentTracks.groups.filter { it.type == trackType }
        val supportedGroups = allTypeGroups.filter { it.isSupported }

        // Index -1 equals disable track
        if (index == -1) {
            if (state != null) {
                when (trackType) {
                    C.TRACK_TYPE_AUDIO -> {
                        state.userOverrodeAudio = true
                        state.audioResolved = true
                    }
                    C.TRACK_TYPE_TEXT -> {
                        state.userOverrodeSubtitle = true
                        state.subtitleResolved = true
                        subtitleDeferFallbackJob?.cancel()
                        subtitleDeferFallbackJob = null
                    }
                }
            }
            currentPlayer.trackSelectionParameters =
                currentPlayer.trackSelectionParameters
                    .buildUpon()
                    .clearOverridesOfType(trackType)
                    .setTrackTypeDisabled(trackType, true)
                    .build()

            if (currentItem != null) {
                trackSelectionStore.saveSelection(
                    scopeKey = currentItem.trackSelectionScopeKey(),
                    trackType = trackType,
                    selection = RememberedTrackSelection(disabled = true),
                )
            }
        } else {
            val selectedGroup = supportedGroups.getOrNull(index) ?: return
            if (state != null) {
                when (trackType) {
                    C.TRACK_TYPE_AUDIO -> {
                        state.userOverrodeAudio = true
                        state.audioResolved = true
                    }
                    C.TRACK_TYPE_TEXT -> {
                        state.userOverrodeSubtitle = true
                        state.subtitleResolved = true
                        subtitleDeferFallbackJob?.cancel()
                        subtitleDeferFallbackJob = null
                    }
                }
            }
            currentPlayer.trackSelectionParameters =
                currentPlayer.trackSelectionParameters
                    .buildUpon()
                    .setOverrideForType(TrackSelectionOverride(selectedGroup.mediaTrackGroup, 0))
                    .setTrackTypeDisabled(trackType, false)
                    .build()

            if (currentItem != null) {
                val remembered =
                    TrackSelectionResolver.createRememberedSelection(
                        trackType = trackType,
                        item = currentItem,
                        availableGroups = allTypeGroups,
                        selectedIndex = index,
                    )
                trackSelectionStore.saveSelection(
                    scopeKey = currentItem.trackSelectionScopeKey(),
                    trackType = trackType,
                    selection = remembered,
                )
            }
        }
    }

    fun selectSpeed(speed: Float) {
        _player.value?.setPlaybackSpeed(speed)
        playbackSpeed = speed
    }

    private suspend fun getSegments(itemId: UUID) {
        try {
            currentMediaItemSegments = repository.getSegments(itemId)
        } catch (e: Exception) {
            currentMediaItemSegments = emptyList()
            Timber.e(e)
        }
    }

    private suspend fun getTrickplay(item: PlayerItem) {
        val trickplayInfo = item.trickplayInfo ?: return
        Timber.d("Trickplay Resolution: ${trickplayInfo.width}")

        withContext(Dispatchers.Default) {
            val maxIndex =
                ceil(
                        trickplayInfo.thumbnailCount
                            .toDouble()
                            .div(trickplayInfo.tileWidth * trickplayInfo.tileHeight),
                    )
                    .toInt()
            val bitmaps = mutableListOf<Bitmap>()

            for (i in 0..maxIndex) {
                repository.getTrickplayData(item.itemId, trickplayInfo.width, i)?.let { byteArray ->
                    val fullBitmap = BitmapFactory.decodeByteArray(byteArray, 0, byteArray.size)
                    for (offsetY in
                        0..<trickplayInfo.height * trickplayInfo.tileHeight step
                            trickplayInfo.height) {
                        for (offsetX in
                            0..<trickplayInfo.width * trickplayInfo.tileWidth step
                                trickplayInfo.width) {
                            val bitmap =
                                Bitmap.createBitmap(
                                    fullBitmap,
                                    offsetX,
                                    offsetY,
                                    trickplayInfo.width,
                                    trickplayInfo.height,
                                )
                            bitmaps.add(bitmap)
                        }
                    }
                }
            }
            _uiState.update {
                it.copy(currentTrickplay = Trickplay(trickplayInfo.interval, bitmaps))
            }
        }
    }

    fun skipSegment(segment: FindroidSegment) {
        val currentPlayer = _player.value ?: return
        if (shouldSkipToNextEpisode(segment)) {
            snapshotActiveSessionProgress(currentPlayer)
            currentPlayer.seekToNextMediaItem()
        } else {
            currentPlayer.seekTo(segment.endTicks)
        }
        _uiState.update { it.copy(currentSegment = null) }
    }

    // Check if the outro segment's end time is within n milliseconds of the player's total duration
    private fun shouldSkipToNextEpisode(segment: FindroidSegment): Boolean {
        val currentPlayer = _player.value ?: return false
        return if (segment.type == FindroidSegmentType.OUTRO && currentPlayer.hasNextMediaItem()) {
            val segmentEndTimeMillis = segment.endTicks
            val playerDurationMillis = currentPlayer.duration
            val thresholdMillis =
                playerDurationMillis -
                    appPreferences.getValue(appPreferences.playerMediaSegmentsNextEpisodeThreshold)

            segmentEndTimeMillis > thresholdMillis
        } else {
            false
        }
    }

    private fun getSkipButtonTextStringId(segment: FindroidSegment): Int {
        return when (shouldSkipToNextEpisode(segment)) {
            true -> R.string.player_controls_next_episode
            false ->
                when (segment.type) {
                    FindroidSegmentType.INTRO -> R.string.player_controls_skip_intro
                    FindroidSegmentType.OUTRO -> R.string.player_controls_skip_outro
                    FindroidSegmentType.RECAP -> R.string.player_controls_skip_recap
                    FindroidSegmentType.COMMERCIAL -> R.string.player_controls_skip_commercial
                    FindroidSegmentType.PREVIEW -> R.string.player_controls_skip_preview
                    else -> R.string.player_controls_skip_unknown
                }
        }
    }

    /**
     * Get chapters of current item
     *
     * @return list of [PlayerChapter]
     */
    private fun getChapters(): List<PlayerChapter> {
        return uiState.value.currentChapters
    }

    /**
     * Get the index of the current chapter
     *
     * @return the index of the current chapter
     */
    private fun getCurrentChapterIndex(): Int? {
        val currentPlayer = _player.value ?: return null
        val chapters = getChapters()

        for (i in chapters.indices.reversed()) {
            if (chapters[i].startPosition < currentPlayer.currentPosition) {
                return i
            }
        }

        return null
    }

    /**
     * Get the index of the next chapter
     *
     * @return the index of the next chapter
     */
    private fun getNextChapterIndex(): Int? {
        val chapters = getChapters()
        val currentChapterIndex = getCurrentChapterIndex() ?: return null

        return minOf(chapters.size - 1, currentChapterIndex + 1)
    }

    /**
     * Get the index of the previous chapter. Only use this for seeking as it will return the
     * current chapter when player position is more than 5 seconds past the start of the chapter
     *
     * @return the index of the previous chapter
     */
    private fun getPreviousChapterIndex(): Int? {
        val currentPlayer = _player.value ?: return null
        val chapters = getChapters()
        val currentChapterIndex = getCurrentChapterIndex() ?: return null

        // Return current chapter when more than 5 seconds past chapter start
        if (currentPlayer.currentPosition > chapters[currentChapterIndex].startPosition + 5000L) {
            return currentChapterIndex
        }

        return maxOf(0, currentChapterIndex - 1)
    }

    fun isLastChapter(): Boolean =
        getChapters().let { chapters -> getCurrentChapterIndex() == chapters.size - 1 }

    /**
     * Seek to chapter
     *
     * @param [chapterIndex] the index of the chapter to seek to
     * @return the [PlayerChapter] which has been sought to
     */
    private fun seekToChapter(chapterIndex: Int): PlayerChapter? {
        return getChapters().getOrNull(chapterIndex)?.also { chapter ->
            _player.value?.seekTo(chapter.startPosition)
        }
    }

    /**
     * Seek to the next chapter
     *
     * @return the [PlayerChapter] which has been sought to
     */
    fun seekToNextChapter(): PlayerChapter? {
        return getNextChapterIndex()?.let { seekToChapter(it) }
    }

    /**
     * Seek to the previous chapter Will seek to start of current chapter if player position is more
     * than 5 seconds past start of chapter
     *
     * @return the [PlayerChapter] which has been sought to
     */
    fun seekToPreviousChapter(): PlayerChapter? {
        return getPreviousChapterIndex()?.let { seekToChapter(it) }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        super.onIsPlayingChanged(isPlaying)
        eventsChannel.trySend(PlayerEvents.IsPlayingChanged(isPlaying))
    }

    companion object {
        private const val EXTERNAL_SUBTITLE_DEFER_TIMEOUT_MS = 2_500L
    }
}

sealed interface PlayerEvents {
    data object NavigateBack : PlayerEvents

    data class IsPlayingChanged(val isPlaying: Boolean) : PlayerEvents
}
