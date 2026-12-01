package com.zaswix.browser.engine

import android.content.Context
import com.zaswix.browser.media.MediaPlaybackService
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.MediaSession

/**
 * GeckoView MediaSession.Delegate syncing web playback metadata and play/pause/stop state
 * with Android's MediaPlaybackService and MediaSessionCompat notification.
 */
class BrowserMediaSessionDelegate(
    private val appContext: Context,
    private val fallbackTitleProvider: () -> String,
    private val isPrivateSession: () -> Boolean,
) : MediaSession.Delegate {

    private var activeMediaSession: MediaSession? = null
    private var title: String = ""
    private var artist: String = ""
    private var album: String = ""
    private var isPlaying: Boolean = false

    override fun onActivated(session: GeckoSession, mediaSession: MediaSession) {
        activeMediaSession = mediaSession
    }

    override fun onDeactivated(session: GeckoSession, mediaSession: MediaSession) {
        if (activeMediaSession === mediaSession) {
            activeMediaSession = null
            isPlaying = false
            MediaPlaybackService.stop(appContext)
        }
    }

    override fun onMetadata(
        session: GeckoSession,
        mediaSession: MediaSession,
        meta: MediaSession.Metadata,
    ) {
        activeMediaSession = mediaSession
        if (isPrivateSession()) {
            title = "Private Media"
            artist = "Zaswix Browser"
            album = ""
        } else {
            title = meta.title?.trim().orEmpty()
            artist = meta.artist?.trim().orEmpty()
            album = meta.album?.trim().orEmpty()
        }
        if (isPlaying) {
            pushUpdate()
        }
    }

    override fun onPlay(session: GeckoSession, mediaSession: MediaSession) {
        activeMediaSession = mediaSession
        isPlaying = true
        pushUpdate()
    }

    override fun onPause(session: GeckoSession, mediaSession: MediaSession) {
        activeMediaSession = mediaSession
        isPlaying = false
        pushUpdate()
    }

    override fun onStop(session: GeckoSession, mediaSession: MediaSession) {
        if (activeMediaSession === mediaSession) {
            isPlaying = false
            MediaPlaybackService.stop(appContext)
        }
    }

    fun pause() {
        if (isPlaying) {
            runCatching { activeMediaSession?.pause() }
        }
    }

    fun release() {
        runCatching { activeMediaSession?.stop() }
        activeMediaSession = null
        isPlaying = false
        MediaPlaybackService.stop(appContext)
    }

    private fun pushUpdate() {
        val resolvedTitle = if (isPrivateSession()) {
            "Private Media"
        } else {
            title.ifBlank { fallbackTitleProvider().ifBlank { "Playing Media" } }
        }
        MediaPlaybackService.syncPlayback(
            context = appContext,
            geckoMediaSession = activeMediaSession,
            title = resolvedTitle,
            artist = if (isPrivateSession()) "Zaswix Browser" else artist,
            album = if (isPrivateSession()) "" else album,
            isPlaying = isPlaying,
        )
    }
}
