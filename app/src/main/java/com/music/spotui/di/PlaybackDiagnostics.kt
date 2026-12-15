package com.music.spotui.di

import android.content.Context
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Why playback stopped: a small log of playback events (pauses with Android's
 * reason, background/foreground, errors, the service or app being shut down) saved
 * on the device so it survives the app being killed. Shown in "Informazioni sullo
 * stream" and included in "Copia log".
 */
object PlaybackDiagnostics {
    private const val PREFS = "playback_diagnostics"
    private const val KEY_LINES = "lines"
    private const val KEY_WAS_PLAYING = "was_playing"
    private const val MAX_LINES = 40

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val appContext: Context get() = com.music.spotui.MyApplication.instance

    @Synchronized
    fun log(message: String) {
        val time = SimpleDateFormat("dd/MM HH:mm:ss", Locale.ITALY).format(Date())
        val p = prefs(appContext)
        val lines = p.getString(KEY_LINES, "").orEmpty().split('\n').filter { it.isNotBlank() }
        val updated = (lines + "[$time] $message").takeLast(MAX_LINES)
        p.edit().putString(KEY_LINES, updated.joinToString("\n")).apply()
    }

    fun lines(): List<String> =
        prefs(appContext).getString(KEY_LINES, "").orEmpty().split('\n').filter { it.isNotBlank() }

    /** Remembers whether music was playing, to spot the system killing the app mid-song. */
    fun setPlaying(playing: Boolean) {
        prefs(appContext).edit().putBoolean(KEY_WAS_PLAYING, playing).apply()
    }

    /** Called at app start: if music was playing when the process died, say so. */
    fun onAppStart(context: Context) {
        val p = prefs(context)
        if (p.getBoolean(KEY_WAS_PLAYING, false)) {
            log("⚠ SplashBeat è stata chiusa dal sistema mentre suonava (probabile risparmio batteria)")
            p.edit().putBoolean(KEY_WAS_PLAYING, false).apply()
        }
        log("App avviata")
    }

    /** Which part of the app asked for a pause (first frames inside the app's code). */
    fun caller(): String =
        Thread.currentThread().stackTrace
            .drop(3)
            .firstOrNull {
                it.className.startsWith("com.music.spotui") &&
                    !it.className.contains("PlaybackDiagnostics") &&
                    !it.methodName.equals("pause")
            }
            ?.let { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
            ?: "comandi di sistema (notifica, cuffie, auto o tasto)"

    /** Player events worth knowing when music stops by itself. */
    val listener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (playWhenReady) return
            val why = when (reason) {
                Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST -> "comando di pausa (tasto, notifica o app)"
                Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "un'altra app o il sistema ha preso l'audio"
                Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "cuffie o Bluetooth scollegati"
                Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "comando remoto (auto, smartwatch, altro dispositivo)"
                Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> "fine del brano"
                Player.PLAY_WHEN_READY_CHANGE_REASON_SUPPRESSED_TOO_LONG -> "audio bloccato troppo a lungo dal sistema"
                else -> "motivo $reason"
            }
            log("⏸ Pausa: $why")
        }

        override fun onPlaybackSuppressionReasonChanged(reason: Int) {
            val why = when (reason) {
                Player.PLAYBACK_SUPPRESSION_REASON_NONE -> return
                Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS -> "audio interrotto per poco (notifica, chiamata, navigatore)"
                Player.PLAYBACK_SUPPRESSION_REASON_UNSUITABLE_AUDIO_OUTPUT -> "uscita audio non adatta"
                else -> "motivo $reason"
            }
            log("🔇 Audio sospeso: $why")
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            setPlaying(isPlaying)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_IDLE -> log("⏹ Player fermo (nessun brano caricato)")
                Player.STATE_ENDED -> log("⏹ Coda terminata")
                else -> Unit
            }
        }

        private var waitingSince = 0L

        // Waiting for data while it should play (and how long it took to resume):
        // tells a network stall apart from a pause.
        override fun onEvents(player: Player, events: Player.Events) {
            if (!events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED)) return
            when (player.playbackState) {
                Player.STATE_BUFFERING -> if (player.playWhenReady && player.currentPosition >= 500L) {
                    waitingSince = System.currentTimeMillis()
                    val pos = player.currentPosition
                    log("⏳ In attesa di dati a %d:%02d".format(pos / 60000, (pos / 1000) % 60))
                }
                Player.STATE_READY -> if (waitingSince > 0L) {
                    val secs = (System.currentTimeMillis() - waitingSince) / 1000
                    waitingSince = 0L
                    log("▶ Dati arrivati, riparte dopo ${secs}s")
                }
                else -> waitingSince = 0L
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            log("✗ Errore di riproduzione: ${error.errorCodeName} ${error.message.orEmpty()}".trim())
        }
    }
}
