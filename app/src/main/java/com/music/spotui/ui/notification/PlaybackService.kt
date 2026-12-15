package com.music.spotui.ui.notification

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.compose.runtime.snapshotFlow
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.music.spotui.MainActivity
import com.music.spotui.R
import com.music.spotui.data.api.Api
import com.music.spotui.data.api.Response
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.di.CurrentSongState
import com.music.spotui.di.RepeatMode
import com.music.spotui.di.SongPlayer
import com.music.spotui.di.SpotifyWebPlayer
import com.music.spotui.ui.repository.AppRepository
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Hosts a [MediaSession] over the app's single ExoPlayer (owned by [SongPlayer]).
 * This is what surfaces the track in the system notification center / lock screen
 * and routes the notification's transport controls (play/pause/seek/next/prev)
 * back into playback. Next/previous are wired to the in-app queue because our
 * player only ever holds one resolved stream at a time (YouTube URLs are resolved
 * lazily per track), so we advance the queue ourselves rather than via a playlist.
 *
 * It is a [MediaLibraryService] (not just a session service) so Android Auto can
 * browse the library — Liked Songs, Downloads, playlists and albums — and start
 * playback from the car.
 */
@AndroidEntryPoint
class PlaybackService : MediaLibraryService() {

    @Inject
    lateinit var currentSongState: CurrentSongState

    @Inject
    lateinit var repository: AppRepository

    private var mediaSession: MediaLibrarySession? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // Android Auto browse cache: mediaId → track, and mediaId → the list it was
    // browsed from (so playing a track queues its whole playlist/album).
    private val trackById = java.util.concurrent.ConcurrentHashMap<String, SongsModel>()
    private val queueByTrackId = java.util.concurrent.ConcurrentHashMap<String, List<SongsModel>>()
    private val searchCache = java.util.concurrent.ConcurrentHashMap<String, List<SongsModel>>()
    private var webPlayer: WebMediaPlayer? = null
    private var showingWeb = false

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            currentSongState.updateBufferingState(playbackState == Player.STATE_BUFFERING)
            if (playbackState == Player.STATE_READY && (SongPlayer.exoPlayer?.playWhenReady == true)) {
                SongPlayer.releaseWakeLock()
            }
            if (playbackState == Player.STATE_ENDED) {
                if (SongPlayer.isCrossfadeActive()) {
                    // Ignore the old player's STATE_ENDED event during an active crossfade.
                    // The crossfade routine itself handles the transition and promotes the new player.
                    return
                }
                SongPlayer.acquireWakeLock(applicationContext, "spotui:advance", 60_000L)
                when (currentSongState.repeat.value) {
                    RepeatMode.ONE -> {
                        val p = SongPlayer.exoPlayer
                        if (p != null) {
                            p.seekTo(0)
                            p.play()
                        } else {
                            val queue = currentSongState.queue.value
                            if (queue.isNotEmpty()) {
                                val curId = currentSongState.songId.value
                                val cur = queue.indexOfFirst { it.id == curId }
                                    .takeIf { it >= 0 }
                                    ?: queue.indexOfFirst { it.url == currentSongState.songUrl.value }.takeIf { it >= 0 }
                                    ?: currentSongState.songIndex.value.coerceIn(0, queue.size - 1)
                                val song = queue[cur]
                                SongPlayer.playSong(song.url, applicationContext, "song/${song.id}")
                            } else {
                                SongPlayer.releaseWakeLock("spotui:advance")
                            }
                        }
                    }

                    RepeatMode.ALL -> {
                        advance(forward = true)
                    }

                    RepeatMode.OFF -> {
                        val queue = currentSongState.queue.value
                        if (queue.isNotEmpty()) {
                            val curId = currentSongState.songId.value
                            val cur = queue.indexOfFirst { it.id == curId }
                                .takeIf { it >= 0 }
                                ?: queue.indexOfFirst { it.url == currentSongState.songUrl.value }.takeIf { it >= 0 }
                                ?: currentSongState.songIndex.value.coerceIn(0, queue.size - 1)
                            if (cur < queue.size - 1) {
                                advance(forward = true)
                            } else {
                                SongPlayer.releaseWakeLock("spotui:advance")
                            }
                        } else {
                            SongPlayer.releaseWakeLock("spotui:advance")
                        }
                    }
                }
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            // Mirror ExoPlayer's real play/pause state into the in-app UI so the
            // on-screen play button stays in sync when the notification controls are used.
            // Ignore transient stops/pauses from the outgoing player during an active crossfade.
            if (SongPlayer.isCrossfadeActive()) return
            if (isPlaying) {
                SongPlayer.releaseWakeLock()
            }
            if (!showingWeb) currentSongState.updatePlayingState(isPlaying)
        }

        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            android.util.Log.e(
                "PlaybackService",
                "Player error during playback: ${error.message}",
                error
            )
            SongPlayer.acquireWakeLock(applicationContext, "spotui:error_advance", 60_000L)
            val queue = currentSongState.queue.value
            val curId = currentSongState.songId.value
            val cur = queue.indexOfFirst { it.id == curId }
            if (cur >= 0) {
                SongPlayer.invalidateResolvedStream(queue[cur].url)
            }
            advance(forward = true)
        }
    }

    override fun onCreate() {
        super.onCreate()
        SongPlayer.ensureCreated(this)

        // Order notification buttons: [repeat | prev | play/pause | next | close]
        val notificationProvider = object : DefaultMediaNotificationProvider(this) {
            init {
                setSmallIcon(R.drawable.ic_spotui_notification)
            }

            override fun getMediaButtons(
                session: MediaSession,
                playerCommands: Player.Commands,
                customLayout: ImmutableList<CommandButton>,
                showPauseButton: Boolean
            ): ImmutableList<CommandButton> {
                val base =
                    super.getMediaButtons(session, playerCommands, customLayout, showPauseButton)
                android.util.Log.d(
                    "PlaybackService",
                    "getMediaButtons: playerCommands=$playerCommands"
                )
                android.util.Log.d(
                    "PlaybackService",
                    "getMediaButtons: baseButtons size=${base.size}"
                )
                for (b in base) {
                    android.util.Log.d(
                        "PlaybackService",
                        "getMediaButtons: button displayName=${b.displayName}, customAction=${b.sessionCommand?.customAction}, playerCommand=${b.playerCommand}"
                    )
                }
                // Notifications fit five actions: like, previous, play/pause, next,
                // close. Repeat stays in the app (and in Android 13+ / Auto controls).
                val likeBtn = base.find { it.sessionCommand?.customAction == "ACTION_LIKE" }
                val closeBtn = base.find { it.sessionCommand?.customAction == "ACTION_CLOSE" }
                val transport = base.filter {
                    it.sessionCommand?.customAction != "ACTION_LIKE" &&
                            it.sessionCommand?.customAction != "ACTION_REPEAT" &&
                            it.sessionCommand?.customAction != "ACTION_CLOSE" &&
                            it.sessionCommand?.customAction != "ACTION_NONE"
                }
                return ImmutableList.builder<CommandButton>()
                    .apply { likeBtn?.let { add(it) } }
                    .addAll(transport)
                    .apply { closeBtn?.let { add(it) } }
                    .build()
            }
        }
        setMediaNotificationProvider(notificationProvider)

        // Let the player advance the in-app queue itself during a crossfade.
        SongPlayer.bindState(currentSongState)
        SongPlayer.ensureCreated(this)
        val base = SongPlayer.exoPlayer ?: return
        base.addListener(playerListener)
        base.addListener(com.music.spotui.di.PlaybackDiagnostics.listener)

        // Tapping the notification opens the app (back on the Now Playing screen).
        val activityIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val sessionActivity = PendingIntent.getActivity(
            this, 0, activityIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        webPlayer = WebMediaPlayer(mainLooper, currentSongState) { forward -> advance(forward) }

        mediaSession = MediaLibrarySession.Builder(this, wrap(base), LibraryCallback())
            .setSessionActivity(sessionActivity)
            .build()


        // When a crossfade promotes a new ExoPlayer instance, re-bind the session to it
        // (runs on the main thread; setPlayer is the supported way to swap a session's player).
        SongPlayer.onPlayerCreated = { newPlayer ->
            if (!showingWeb) mediaSession?.player = wrap(newPlayer)
            newPlayer.addListener(playerListener)
            newPlayer.addListener(com.music.spotui.di.PlaybackDiagnostics.listener)
        }
        SongPlayer.onPlayerSwapped = { newPlayer ->
            if (!showingWeb) mediaSession?.player = wrap(newPlayer)
            newPlayer.addListener(playerListener)
            newPlayer.addListener(com.music.spotui.di.PlaybackDiagnostics.listener)
        }

        // Keep the notification's repeat icon in sync whenever the repeat mode
        // changes from ANY source (full-screen UI, notification button, etc.).
        serviceScope.launch {
            // Also refresh on track changes and in-app likes, so the heart is right.
            snapshotFlow {
                Triple(
                    currentSongState.repeat.value,
                    currentSongState.songId.value,
                    currentSongState.likeState.value,
                )
            }
                .distinctUntilChanged()
                .collect { (mode, _, _) ->
                    mediaSession?.setCustomLayout(buildCustomLayout(mode))
                }
        }

        // "Isola musicale" while music plays with the app in the background: on
        // Android 16+ with Live Updates a status-bar chip next to the clock (covers
        // nothing), otherwise the floating pill. After a pause it stays 30 s.
        serviceScope.launch {
            snapshotFlow {
                listOf(
                    com.music.spotui.ui.island.MusicIsland.enabled.value,
                    com.music.spotui.ui.island.AppVisibility.inForeground.value,
                    currentSongState.playingState.value,
                    currentSongState.coverUri.value,
                    currentSongState.songId.value != 0,
                    currentSongState.title.value,
                    currentSongState.singer.value,
                )
            }
                .distinctUntilChanged()
                .collectLatest { s ->
                    val enabled = s[0] as Boolean
                    val foreground = s[1] as Boolean
                    val playing = s[2] as Boolean
                    val cover = s[3] as String
                    val hasSong = s[4] as Boolean
                    val title = s[5] as String
                    val artist = s[6] as String
                    val ctx = this@PlaybackService
                    val island = com.music.spotui.ui.island.MusicIsland
                    val chip = com.music.spotui.ui.island.NowPlayingChip
                    val wanted = enabled && !foreground && hasSong
                    if (chip.supported(ctx)) {
                        island.hide(ctx)
                        when {
                            wanted && playing -> chip.update(ctx, true, title, artist)
                            wanted -> {
                                kotlinx.coroutines.delay(30_000L)
                                chip.update(ctx, false, title, artist)
                            }
                            else -> chip.update(ctx, false, title, artist)
                        }
                        return@collectLatest
                    }
                    chip.update(ctx, false, title, artist)
                    when {
                        wanted && playing -> island.render(ctx, true, cover, true)
                        wanted && island.isShowing -> {
                            island.render(ctx, true, cover, false)
                            kotlinx.coroutines.delay(30_000L)
                            island.hide(ctx)
                        }
                        else -> island.hide(ctx)
                    }
                }
        }

        // As the hidden web player streams, keep the notification in sync and swap
        // the session between the web player (during web playback) and the ExoPlayer.
        SpotifyWebPlayer.onStateChanged = {
            syncSessionPlayer()
            if (showingWeb) {
                webPlayer?.refresh()
                // Reflect the web player's real play/pause state into the in-app UI
                // so the on-screen icon matches after the notification's pause.
                currentSongState.updatePlayingState(SpotifyWebPlayer.isPlaying)
            }
        }

        // Register a receiver for legacy music control broadcasts used by
        // automation apps (MacroDroid, Tasker, etc.).
        val musicFilter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_BUTTON)
            addAction("com.android.music.musicservicecommand")
            addAction("com.android.music.play")
            addAction("com.android.music.pause")
            addAction("com.android.music.next")
            addAction("com.android.music.previous")
            addAction("com.android.music.togglepause")
            addAction("com.android.music.stop")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(mediaControlReceiver, musicFilter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(mediaControlReceiver, musicFilter)
        }
        // Diagnostics: what the player is doing once the screen goes off.
        val screenFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenReceiver, screenFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenReceiver, screenFilter)
        }
    }

    private var screenCheckJob: kotlinx.coroutines.Job? = null

    /** Logs the player's state at screen off, 15 s and 1 min later, and at screen on. */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val diag = com.music.spotui.di.PlaybackDiagnostics
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    if (SongPlayer.exoPlayer?.playWhenReady != true) return
                    diag.log("📴 Schermo spento — ${playerSnapshot()}")
                    screenCheckJob?.cancel()
                    screenCheckJob = serviceScope.launch {
                        kotlinx.coroutines.delay(15_000L)
                        diag.log("📴 15 s dopo — ${playerSnapshot()}")
                        kotlinx.coroutines.delay(45_000L)
                        diag.log("📴 1 min dopo — ${playerSnapshot()}")
                    }
                }
                Intent.ACTION_SCREEN_ON -> {
                    val wasWatching = screenCheckJob != null
                    screenCheckJob?.cancel()
                    screenCheckJob = null
                    if (wasWatching) diag.log("📱 Schermo acceso — ${playerSnapshot()}")
                }
            }
        }
    }

    /** One-line picture of the player: playing or not, waiting for data, position, buffer, system audio. */
    private fun playerSnapshot(): String {
        val p = SongPlayer.exoPlayer ?: return "nessun player"
        val what = when {
            p.isPlaying -> "sta suonando"
            p.playWhenReady -> "dovrebbe suonare ma non suona"
            else -> "in pausa"
        }
        val state = when (p.playbackState) {
            Player.STATE_READY -> "pronto"
            Player.STATE_BUFFERING -> "in attesa di dati"
            Player.STATE_ENDED -> "brano finito"
            else -> "fermo"
        }
        val pos = p.currentPosition
        val buffered = ((p.bufferedPosition - pos).coerceAtLeast(0L)) / 1000
        val audioOut = runCatching {
            (getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager).isMusicActive
        }.getOrNull()
        val sys = when (audioOut) { true -> "sì"; false -> "NO"; null -> "?" }
        return "$what, $state, a %d:%02d, buffer ${buffered}s, volume ${(p.volume * 100).toInt()}%%, audio di sistema attivo: $sys"
            .format(pos / 60000, (pos / 1000) % 60)
    }

    /** Point the media session at whichever engine is currently producing audio. */
    private fun syncSessionPlayer() {
        val wantWeb = SongPlayer.webPlaybackActive()
        if (wantWeb == showingWeb) return
        showingWeb = wantWeb
        val session = mediaSession ?: return
        session.player = if (wantWeb) {
            webPlayer ?: return
        } else {
            wrap(SongPlayer.exoPlayer ?: return)
        }
    }

    /**
     * Receives legacy music control broadcasts from automation apps (MacroDroid,
     * Tasker) that use the "com.android.music.musicservicecommand" pattern or
     * direct action intents to control media playback.
     */
    private val mediaControlReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            android.util.Log.d(
                "PlaybackService",
                "BroadcastReceiver: action=${intent.action} extras=${intent.extras?.keySet()}"
            )
            when (intent.action) {
                Intent.ACTION_MEDIA_BUTTON -> {
                    val keyEvent = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    android.util.Log.d(
                        "PlaybackService",
                        "BroadcastReceiver: ACTION_MEDIA_BUTTON keyCode=${keyEvent?.keyCode}"
                    )
                    if (keyEvent != null && keyEvent.action == KeyEvent.ACTION_DOWN) {
                        when (keyEvent.keyCode) {
                            KeyEvent.KEYCODE_MEDIA_NEXT -> SongPlayer.next(context)
                            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> SongPlayer.previous(context)
                            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> SongPlayer.togglePlay()
                            KeyEvent.KEYCODE_MEDIA_PLAY -> SongPlayer.play()
                            KeyEvent.KEYCODE_MEDIA_PAUSE -> SongPlayer.pause()
                            KeyEvent.KEYCODE_MEDIA_STOP -> SongPlayer.pause()
                        }
                    }
                    if (isOrderedBroadcast) abortBroadcast()
                }

                "com.android.music.musicservicecommand" -> {
                    when (intent.getStringExtra("command")) {
                        "play" -> SongPlayer.play()
                        "pause" -> SongPlayer.pause()
                        "togglepause", "toggle" -> SongPlayer.togglePlay()
                        "next" -> SongPlayer.next(context)
                        "previous" -> SongPlayer.previous(context)
                        "stop" -> SongPlayer.pause()
                    }
                }

                "com.android.music.play" -> SongPlayer.play()
                "com.android.music.pause" -> SongPlayer.pause()
                "com.android.music.next" -> SongPlayer.next(context)
                "com.android.music.previous" -> SongPlayer.previous(context)
                "com.android.music.togglepause" -> SongPlayer.togglePlay()
                "com.android.music.stop" -> SongPlayer.pause()
            }
        }
    }

    private var activeForwardingPlayer: ForwardingPlayer? = null

    private fun wrap(base: Player): ForwardingPlayer {
        return object : ForwardingPlayer(base) {
            override fun getAvailableCommands(): Player.Commands =
                super.getAvailableCommands().buildUpon()
                    .add(COMMAND_SEEK_TO_NEXT)
                    .add(COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .add(COMMAND_SEEK_TO_PREVIOUS)
                    .add(COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    .add(COMMAND_PLAY_PAUSE)
                    .add(COMMAND_SET_REPEAT_MODE)
                    .build()

            override fun isCommandAvailable(command: Int): Boolean = when (command) {
                COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                COMMAND_SEEK_TO_PREVIOUS, COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                COMMAND_PLAY_PAUSE, COMMAND_SET_REPEAT_MODE -> true

                else -> super.isCommandAvailable(command)
            }

            override fun getRepeatMode(): Int = when (currentSongState.repeat.value) {
                RepeatMode.OFF -> Player.REPEAT_MODE_OFF
                RepeatMode.ONE -> Player.REPEAT_MODE_ONE
                RepeatMode.ALL -> Player.REPEAT_MODE_ALL
            }

            override fun setRepeatMode(repeatMode: Int) {
                val mode = when (repeatMode) {
                    Player.REPEAT_MODE_ONE -> RepeatMode.ONE
                    Player.REPEAT_MODE_ALL -> RepeatMode.ALL
                    else -> RepeatMode.OFF
                }
                currentSongState.updateRepeatState(mode)
                // Always ensure the underlying ExoPlayer repeatMode stays REPEAT_MODE_OFF.
                // Spotui manages single-track / all-track looping at the queue & PlaybackService level.
                // If ExoPlayer itself is set to REPEAT_MODE_ONE or REPEAT_MODE_ALL on a single-item
                // timeline, ExoPlayer silently loops the single item internally and NEVER emits STATE_ENDED.
                base.repeatMode = Player.REPEAT_MODE_OFF
            }

            override fun play() {
                SongPlayer.play()
            }

            override fun pause() {
                SongPlayer.pause()
            }

            override fun hasNextMediaItem() = true
            override fun hasPreviousMediaItem() = true
            override fun seekToNext() = advance(forward = true)
            override fun seekToNextMediaItem() = advance(forward = true)
            override fun seekToPrevious() = advance(forward = false)
            override fun seekToPreviousMediaItem() = advance(forward = false)
        }.also { activeForwardingPlayer = it }
    }

    /** Advance the in-app queue one step in the given direction and start it. */
    private fun advance(forward: Boolean) {
        if (forward) SongPlayer.next(applicationContext) else SongPlayer.previous(applicationContext)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        mediaSession

    // ── Android Auto browse tree ──────────────────────────────────────────

    private companion object {
        const val ROOT = "root"
        const val NODE_LIKED = "liked"
        const val NODE_DOWNLOADS = "downloads"
        const val NODE_PLAYLISTS = "playlists"
        const val NODE_ALBUMS = "albums"
        const val NODE_RECENT = "recent"

        /** Most recent distinct tracks shown under "Ascoltati di recente" in the car. */
        private const val RECENT_LIMIT = 50

        // Android Auto content-style hints (androidx.media MediaConstants values):
        // playlists/albums as a cover grid, tracks as a list.
        private const val CONTENT_STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED"
        // Without this root hint Android Auto hides the search button entirely.
        private const val SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED"
        private const val CONTENT_STYLE_BROWSABLE_HINT = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
        private const val CONTENT_STYLE_PLAYABLE_HINT = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
        private const val CONTENT_STYLE_LIST = 1
        private const val CONTENT_STYLE_GRID = 2
    }

    /**
     * Builds the notification custom layout: [repeat button | close button].
     * The repeat button icon reflects the current [mode].
     */
    private fun buildCustomLayout(mode: RepeatMode): ImmutableList<CommandButton> {
        val repeatIconRes = when (mode) {
            RepeatMode.OFF -> R.drawable.ic_repeat_off  // slashed arrows = disabled
            RepeatMode.ONE -> R.drawable.ic_repeat_one  // arrows + "1"
            RepeatMode.ALL -> R.drawable.ic_repeat      // plain arrows = loop all
        }
        val repeatLabel = when (mode) {
            RepeatMode.OFF -> "Ripeti disattivato"
            RepeatMode.ONE -> "Ripeti brano"
            RepeatMode.ALL -> "Ripeti tutto"
        }
        val repeatButton = CommandButton.Builder()
            .setDisplayName(repeatLabel)
            .setSessionCommand(SessionCommand("ACTION_REPEAT", Bundle.EMPTY))
            .setIconResId(repeatIconRes)
            .build()

        val closeButton = CommandButton.Builder()
            .setDisplayName("Chiudi")
            .setSessionCommand(SessionCommand("ACTION_CLOSE", Bundle.EMPTY))
            .setIconResId(R.drawable.ic_close)
            .build()

        val liked = isCurrentSongLiked()
        val likeButton = CommandButton.Builder()
            .setDisplayName(if (liked) "Rimuovi da Brani che ti piacciono" else "Mi piace")
            .setSessionCommand(SessionCommand("ACTION_LIKE", Bundle.EMPTY))
            .setIconResId(if (liked) R.drawable.ic_heart_filled else R.drawable.ic_heart_outline)
            .build()

        // Like first: Android 13+ media controls and Android Auto show the first
        // custom actions of this list next to the transport buttons.
        return ImmutableList.of(likeButton, repeatButton, closeButton)
    }

    private fun isCurrentSongLiked(): Boolean {
        val id = currentSongState.songId.value
        return id != 0 && com.music.spotui.data.preferences.isSongLiked(applicationContext, id.toString())
    }

    /**
     * "Mi piace" from the notification / Android Auto: same as the heart in the
     * player — saves locally, mirrors to the Spotify account, refreshes the button.
     */
    private fun toggleLikeCurrentSong() {
        val id = currentSongState.songId.value
        if (id == 0) return
        val ctx = applicationContext
        val nowLiked = !com.music.spotui.data.preferences.isSongLiked(ctx, id.toString())
        if (nowLiked) com.music.spotui.data.preferences.addLikedSongId(ctx, id.toString())
        else com.music.spotui.data.preferences.removeLikedSongId(ctx, id.toString())
        currentSongState.likeState.value = nowLiked
        val spotifyId = currentSongState.queue.value.firstOrNull { it.id == id }?.spotifyTrackId.orEmpty()
        com.music.spotui.data.api.SpotifySync.setTrackSaved(ctx, spotifyId, nowLiked)
        mediaSession?.setCustomLayout(buildCustomLayout(currentSongState.repeat.value))
    }

    private inner class LibraryCallback : MediaLibrarySession.Callback {

        /**
         * Intercept media button events at the earliest point — BEFORE the session
         * checks command availability or calls onPlayerCommandRequest. This ensures
         * next/previous work even when MacroDroid dispatches a key event without
         * being a connected MediaController.
         */
        override fun onMediaButtonEvent(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            intent: Intent,
        ): Boolean {
            val keyEvent = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
            android.util.Log.d(
                "PlaybackService",
                "onMediaButtonEvent: keyEvent=$keyEvent action=${intent.action}"
            )
            if (keyEvent == null) {
                android.util.Log.w(
                    "PlaybackService",
                    "onMediaButtonEvent: no KeyEvent in intent extras=${intent.extras?.keySet()}"
                )
                return false
            }
            android.util.Log.d(
                "PlaybackService",
                "onMediaButtonEvent: keyCode=${keyEvent.keyCode} action=${keyEvent.action}"
            )
            if (keyEvent.action != KeyEvent.ACTION_DOWN) return false
            when (keyEvent.keyCode) {
                KeyEvent.KEYCODE_MEDIA_NEXT -> {
                    android.util.Log.d(
                        "PlaybackService",
                        "onMediaButtonEvent: handling KEYCODE_MEDIA_NEXT"
                    )
                    SongPlayer.next(applicationContext)
                    return true
                }

                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                    android.util.Log.d(
                        "PlaybackService",
                        "onMediaButtonEvent: handling KEYCODE_MEDIA_PREVIOUS"
                    )
                    SongPlayer.previous(applicationContext)
                    return true
                }

                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    android.util.Log.d(
                        "PlaybackService",
                        "onMediaButtonEvent: KEYCODE_MEDIA_PLAY_PAUSE (not intercepting)"
                    )
                }
            }
            return false
        }

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            val baseResult = super.onConnect(session, controller)
            val sessionCommands = baseResult.availableSessionCommands.buildUpon()
                .add(SessionCommand("ACTION_CLOSE", Bundle.EMPTY))
                .add(SessionCommand("ACTION_REPEAT", Bundle.EMPTY))
                .add(SessionCommand("ACTION_LIKE", Bundle.EMPTY))
                .build()

            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(sessionCommands)
                .setAvailablePlayerCommands(baseResult.availablePlayerCommands)
                .setCustomLayout(buildCustomLayout(currentSongState.repeat.value))
                .build()
        }


        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                "ACTION_LIKE" -> {
                    toggleLikeCurrentSong()
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }

                "ACTION_CLOSE" -> {
                    // exit the player and kill the process directly to terminate the app cleanly
                    SongPlayer.pause()
                    android.os.Process.killProcess(android.os.Process.myPid())
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }

                "ACTION_REPEAT" -> {
                    // Cycle OFF → ALL → ONE → OFF (matches full-screen UI)
                    val next = when (currentSongState.repeat.value) {
                        RepeatMode.OFF -> RepeatMode.ALL
                        RepeatMode.ALL -> RepeatMode.ONE
                        RepeatMode.ONE -> RepeatMode.OFF
                    }
                    currentSongState.updateRepeatState(next)
                    // Update the custom layout so the notification icon reflects the new mode
                    val newLayout = buildCustomLayout(next)
                    mediaSession?.setCustomLayout(newLayout)
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
            }
            return super.onCustomCommand(session, controller, customCommand, args)
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(
                LibraryResult.ofItem(
                    folder(ROOT, "SplashBeat"),
                    LibraryParams.Builder()
                        .setExtras(Bundle().apply {
                            putBoolean(CONTENT_STYLE_SUPPORTED, true)
                            putBoolean(SEARCH_SUPPORTED, true)
                            putInt(CONTENT_STYLE_BROWSABLE_HINT, CONTENT_STYLE_GRID)
                            putInt(CONTENT_STYLE_PLAYABLE_HINT, CONTENT_STYLE_LIST)
                        })
                        .build(),
                ),
            )

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = future {
            LibraryResult.ofItemList(ImmutableList.copyOf(childrenOf(parentId)), params)
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> = Futures.immediateFuture(
            trackById[mediaId]?.let { LibraryResult.ofItem(playable(it), null) }
                ?: LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE),
        )

        // A browsed track was tapped in the car: queue the list it came from and
        // play through our own engine (streams are resolved lazily per track, so
        // we never hand the session a playlist of URIs).
        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val requested = mediaItems.getOrNull(startIndex) ?: mediaItems.firstOrNull()
            val song = requested?.let { trackById[it.mediaId] }
            if (song != null) {
                val queue = queueByTrackId[requested.mediaId] ?: listOf(song)
                currentSongState.updateQueue(queue)
                val idx = queue.indexOfFirst { it.id == song.id }.coerceAtLeast(0)
                currentSongState.updateSongState(
                    song.coverUri, song.title, song.singer, true,
                    song.id, idx, song.album,
                )
                SongPlayer.playSong(song.url, applicationContext, "song/${song.id}")
            } else if (requested != null) {
                // Voice request from the car ("Ok Google, play <x> on Spotui"): the item
                // carries only a search query. An empty query means "play something".
                playFromVoice(requested.requestMetadata.searchQuery.orEmpty().trim())
            }
            return Futures.immediateFuture(
                MediaSession.MediaItemsWithStartPosition(emptyList(), C.INDEX_UNSET, C.TIME_UNSET),
            )
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> = future {
            val songs = searchForCar(query)
            // Always answer, even with zero results or after an error: Android Auto
            // waits for this notification and otherwise spins forever.
            session.notifySearchResultChanged(browser, query, songs.size, params)
            LibraryResult.ofVoid()
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = future {
            // Results normally come from onSearch; search here too if they're missing.
            val songs = searchCache[query] ?: searchForCar(query)
            LibraryResult.ofItemList(ImmutableList.copyOf(songs.map { playable(it) }), params)
        }
    }

    /** Song search for the car, cached per query and registered so taps can play. */
    private suspend fun searchForCar(query: String): List<SongsModel> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        searchCache[q]?.let { return it }
        val songs = try {
            lastSuccess(repository.searchSongs(q)).orEmpty()
        } catch (e: Exception) {
            android.util.Log.e("PlaybackService", "Error in car search for query: $q", e)
            emptyList()
        }
        if (songs.isNotEmpty()) {
            searchCache[q] = songs
            searchCache[query] = songs
            registerTracks("search/$q", songs)
        }
        return songs
    }

    private suspend fun childrenOf(parentId: String): List<MediaItem> = try {
        // Enforce a strict fallback timeout for Android Auto responsiveness
        kotlinx.coroutines.withTimeoutOrNull(8000) {
            when {
                // Android Auto shows the root's children as tabs (up to four), so
                // Downloads lives at the top of the Playlist tab instead.
                parentId == ROOT -> listOf(
                    folder(
                        NODE_RECENT,
                        "Ascoltati di recente",
                        mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED
                    ),
                    folder(
                        NODE_LIKED,
                        "Brani che ti piacciono",
                        mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS
                    ),
                    folder(
                        NODE_PLAYLISTS,
                        "Playlist",
                        mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS
                    ),
                    folder(
                        NODE_ALBUMS,
                        "Album",
                        mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS
                    ),
                )

                parentId == NODE_RECENT ->
                    registerTracks(NODE_RECENT, recentSongs())

                parentId == NODE_LIKED ->
                    registerTracks(
                        NODE_LIKED,
                        lastSuccess(repository.provideLikedSongs()).orEmpty()
                    )

                parentId == NODE_DOWNLOADS ->
                    registerTracks(
                        NODE_DOWNLOADS,
                        com.music.spotui.data.preferences.getDownloadedSongs(applicationContext),
                    )

                parentId == NODE_PLAYLISTS ->
                    listOf(
                        folder(
                            NODE_DOWNLOADS,
                            "Download",
                            mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS
                        )
                    ) + libraryEntries().filter {
                        it.isPlaylist && it.spotifyId != Api.LIKED_SONGS_ID && it.spotifyId != Api.DOWNLOADS_ID
                    }.map {
                        folder(
                            "playlist/${it.spotifyId}",
                            it.name,
                            it.coverUri,
                            mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS
                        )
                    }

                parentId == NODE_ALBUMS ->
                    libraryEntries().filter { !it.isPlaylist }.map {
                        folder(
                            "album/${android.net.Uri.encode(it.name)}/${android.net.Uri.encode(it.artists)}",
                            it.name,
                            it.coverUri,
                            mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS
                        )
                    }

                parentId.startsWith("playlist/") -> {
                    val songs =
                        lastSuccess(repository.providePlaylistSongs(parentId.removePrefix("playlist/")))
                    registerTracks(parentId, songs.orEmpty())
                }

                parentId.startsWith("album/") -> {
                    val parts = parentId.removePrefix("album/").split('/')
                    val name = android.net.Uri.decode(parts.getOrElse(0) { "" })
                    val artist = android.net.Uri.decode(parts.getOrElse(1) { "" })
                    registerTracks(
                        parentId,
                        lastSuccess(repository.provideAlbumSongs(name, artist)).orEmpty()
                    )
                }

                else -> emptyList()
            }
        } ?: emptyList()
    } catch (e: Exception) {
        android.util.Log.e("PlaybackService", "Error retrieving children for $parentId", e)
        emptyList()
    }

    /** Distinct tracks from the listening history, newest first, as playable songs. */
    private fun recentSongs(): List<SongsModel> =
        com.music.spotui.data.preferences.getListeningHistory(applicationContext)
            .sortedByDescending { it.ts }
            .filter { it.url.isNotBlank() }
            .distinctBy { it.songId }
            .take(RECENT_LIMIT)
            .map { SongsModel(it.songId, it.title, it.album, it.singer, it.image, it.url) }

    /**
     * Plays the result of a voice search from the car. A blank query plays the
     * recent tracks (or Liked Songs), so "play music on Spotui" does something.
     */
    private fun playFromVoice(query: String) {
        serviceScope.launch {
            val songs = try {
                if (query.isBlank()) {
                    recentSongs().ifEmpty { lastSuccess(repository.provideLikedSongs()).orEmpty() }
                } else {
                    lastSuccess(repository.searchSongs(query)).orEmpty()
                }
            } catch (e: Exception) {
                android.util.Log.e("PlaybackService", "Voice search failed for: $query", e)
                emptyList()
            }
            val first = songs.firstOrNull() ?: run {
                android.util.Log.w("PlaybackService", "Voice search found nothing for: $query")
                return@launch
            }
            // serviceScope runs on the main thread, like the browse callbacks.
            registerTracks("voice/$query", songs)
            currentSongState.updateQueue(songs)
            currentSongState.updateSongState(
                first.coverUri, first.title, first.singer, true,
                first.id, 0, first.album,
            )
            SongPlayer.playSong(first.url, applicationContext, "song/${first.id}")
        }
    }

    private suspend fun libraryEntries() =
        lastSuccess(repository.provideLibrary()).orEmpty()

    /** Runs a paged/cached response flow to completion and keeps the final data. */
    private suspend fun <T> lastSuccess(flow: Flow<Response<T>>): T? {
        var result: T? = null
        try {
            // Android Auto requires quick responses to avoid infinite loading screens.
            // An 8000ms timeout ensures we never hang the media browser thread.
            kotlinx.coroutines.withTimeoutOrNull(8000) {
                flow.collect { response ->
                    if (response is Response.Success) {
                        result = response.data
                        // Found a success emission (cached or fresh). Cancel immediately to return fast.
                        throw kotlinx.coroutines.CancellationException("Success received")
                    } else if (response is Response.Error) {
                        throw kotlinx.coroutines.CancellationException("Error received")
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Expected cancellation to stop collecting
        } catch (e: Exception) {
            android.util.Log.e("PlaybackService", "Error in lastSuccess flow collection", e)
        }
        return result
    }

    private fun registerTracks(parentId: String, songs: List<SongsModel>): List<MediaItem> {
        songs.forEach { song ->
            trackById["song/${song.id}"] = song
            queueByTrackId["song/${song.id}"] = songs
        }
        return songs.map { playable(it) }
    }

    private fun folder(
        id: String,
        title: String,
        coverUri: String = "",
        mediaType: Int = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED
    ): MediaItem {
        val builder = MediaMetadata.Builder()
            .setTitle(title)
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .setMediaType(mediaType)
        if (coverUri.isNotBlank()) {
            com.music.spotui.util.ArtworkHelper.attachArtwork(
                builder, this, coverUri, id.removePrefix("song/").removePrefix("playlist/").removePrefix("album/")
            )
        }
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(builder.build())
            .build()
    }

    private fun playable(song: SongsModel): MediaItem {
        val builder = MediaMetadata.Builder()
            .setTitle(song.title)
            .setArtist(song.singer)
            .setAlbumTitle(song.album)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
        com.music.spotui.util.ArtworkHelper.attachArtwork(
            builder, this, song.coverUri, song.id.toString(), song.url
        )
        return MediaItem.Builder()
            .setMediaId("song/${song.id}")
            .setMediaMetadata(builder.build())
            .build()
    }

    private fun <T> future(block: suspend () -> T): ListenableFuture<T> {
        val f = SettableFuture.create<T>()
        serviceScope.launch {
            try {
                f.set(block())
            } catch (e: Exception) {
                f.setException(e)
            }
        }
        return f
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Stop playback + tear the service down when the app is swiped away.
        com.music.spotui.di.PlaybackDiagnostics.log("✕ App chiusa dalle app recenti: musica fermata (comportamento previsto)")
        SongPlayer.pause()
        stopSelf()
    }

    override fun onDestroy() {
        com.music.spotui.di.PlaybackDiagnostics.log("⏹ Servizio di riproduzione chiuso")
        com.music.spotui.di.PlaybackDiagnostics.setPlaying(false)
        com.music.spotui.ui.island.MusicIsland.hide(this)
        com.music.spotui.ui.island.NowPlayingChip.update(this, false, "", "")
        serviceScope.cancel()
        runCatching { unregisterReceiver(mediaControlReceiver) }
        runCatching { unregisterReceiver(screenReceiver) }
        screenCheckJob?.cancel()
        SongPlayer.exoPlayer?.removeListener(playerListener)
        SongPlayer.exoPlayer?.removeListener(com.music.spotui.di.PlaybackDiagnostics.listener)
        SongPlayer.onPlayerSwapped = null
        SpotifyWebPlayer.onStateChanged = null
        webPlayer?.release()
        webPlayer = null
        searchCache.clear()
        mediaSession?.release()
        mediaSession = null
        super.onDestroy()
    }
}
