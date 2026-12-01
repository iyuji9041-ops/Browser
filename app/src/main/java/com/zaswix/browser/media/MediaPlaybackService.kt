package com.zaswix.browser.media

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat.MediaStyle
import com.zaswix.browser.MainActivity
import com.zaswix.browser.R
import org.mozilla.geckoview.MediaSession
import java.lang.ref.WeakReference

/**
 * Foreground media playback service keeping web audio alive in the background
 * with an Android MediaSessionCompat notification and transport controls.
 */
class MediaPlaybackService : Service() {

    private lateinit var mediaSessionCompat: MediaSessionCompat
    private var currentTitle: String = ""
    private var currentArtist: String = ""
    private var currentAlbum: String = ""
    private var isPlaying: Boolean = false
    private var isForegroundActive: Boolean = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        mediaSessionCompat = MediaSessionCompat(this, "ZaswixMediaSession").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    activeGeckoMediaSession?.get()?.play()
                }

                override fun onPause() {
                    activeGeckoMediaSession?.get()?.pause()
                }

                override fun onStop() {
                    activeGeckoMediaSession?.get()?.stop()
                    stopPlaybackService()
                }
            })
            isActive = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_UPDATE -> {
                val startedAsForeground = intent.getBooleanExtra(EXTRA_STARTED_FOREGROUND, false)
                currentTitle = intent.getStringExtra(EXTRA_TITLE)
                    ?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.media_default_title)
                currentArtist = intent.getStringExtra(EXTRA_ARTIST).orEmpty()
                currentAlbum = intent.getStringExtra(EXTRA_ALBUM).orEmpty()
                isPlaying = intent.getBooleanExtra(EXTRA_IS_PLAYING, false)
                updateSessionAndNotification(mustCallStartForeground = startedAsForeground)
            }

            ACTION_PLAY -> {
                activeGeckoMediaSession?.get()?.play()
            }

            ACTION_PAUSE -> {
                activeGeckoMediaSession?.get()?.pause()
            }

            ACTION_STOP -> {
                activeGeckoMediaSession?.get()?.stop()
                stopPlaybackService()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Stop media playback and tear down notification cleanly when the user swipes Zaswix from recents.
        runCatching { activeGeckoMediaSession?.get()?.stop() }
        activeGeckoMediaSession = null
        stopPlaybackService()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        isForegroundActive = false
        mediaSessionCompat.isActive = false
        mediaSessionCompat.release()
        super.onDestroy()
    }

    private fun updateSessionAndNotification(mustCallStartForeground: Boolean = false) {
        val metadata = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, currentTitle)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, currentArtist.ifBlank { getString(R.string.app_name) })
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, currentAlbum)
            .build()
        mediaSessionCompat.setMetadata(metadata)

        val playbackState = PlaybackStateCompat.Builder()
            .setActions(
                PlaybackStateCompat.ACTION_PLAY or
                    PlaybackStateCompat.ACTION_PAUSE or
                    PlaybackStateCompat.ACTION_PLAY_PAUSE or
                    PlaybackStateCompat.ACTION_STOP,
            )
            .setState(
                if (isPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN,
                if (isPlaying) 1.0f else 0.0f,
            )
            .build()
        mediaSessionCompat.setPlaybackState(playbackState)

        val notification = buildMediaNotification()
        if (isPlaying || (mustCallStartForeground && !isForegroundActive)) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                isForegroundActive = true
            }
            if (!isPlaying && isForegroundActive) {
                stopForeground(STOP_FOREGROUND_DETACH)
                isForegroundActive = false
            }
        } else {
            if (isForegroundActive) {
                stopForeground(STOP_FOREGROUND_DETACH)
                isForegroundActive = false
            }
            runCatching {
                NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification)
            }
        }
    }

    private fun buildMediaNotification(): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val toggleAction = if (isPlaying) {
            NotificationCompat.Action(
                android.R.drawable.ic_media_pause,
                getString(R.string.media_action_pause),
                serviceActionIntent(ACTION_PAUSE, 1),
            )
        } else {
            NotificationCompat.Action(
                android.R.drawable.ic_media_play,
                getString(R.string.media_action_play),
                serviceActionIntent(ACTION_PLAY, 2),
            )
        }

        val stopAction = NotificationCompat.Action(
            android.R.drawable.ic_menu_close_clear_cancel,
            getString(R.string.media_action_stop),
            serviceActionIntent(ACTION_STOP, 3),
        )

        val smallIconRes = if (isPlaying) {
            android.R.drawable.ic_media_play
        } else {
            android.R.drawable.ic_media_pause
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(smallIconRes)
            .setContentTitle(currentTitle)
            .setContentText(currentArtist.ifBlank { getString(R.string.app_name) })
            .setContentIntent(contentPendingIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setOngoing(isPlaying)
            .addAction(toggleAction)
            .addAction(stopAction)
            .setStyle(
                MediaStyle()
                    .setMediaSession(mediaSessionCompat.sessionToken)
                    .setShowActionsInCompactView(0, 1),
            )
            .build()
    }

    private fun serviceActionIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, MediaPlaybackService::class.java).apply {
            this.action = action
        }
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun stopPlaybackService() {
        isForegroundActive = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID)
        stopSelf()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.media_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.media_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        private const val CHANNEL_ID = "zaswix_media_playback"
        private const val NOTIFICATION_ID = 4102

        private const val ACTION_UPDATE = "com.zaswix.browser.media.ACTION_UPDATE"
        private const val ACTION_PLAY = "com.zaswix.browser.media.ACTION_PLAY"
        private const val ACTION_PAUSE = "com.zaswix.browser.media.ACTION_PAUSE"
        private const val ACTION_STOP = "com.zaswix.browser.media.ACTION_STOP"

        private const val EXTRA_TITLE = "extra_title"
        private const val EXTRA_ARTIST = "extra_artist"
        private const val EXTRA_ALBUM = "extra_album"
        private const val EXTRA_IS_PLAYING = "extra_is_playing"
        private const val EXTRA_STARTED_FOREGROUND = "extra_started_foreground"

        @Volatile
        private var activeGeckoMediaSession: WeakReference<MediaSession>? = null

        fun syncPlayback(
            context: Context,
            geckoMediaSession: MediaSession?,
            title: String,
            artist: String,
            album: String,
            isPlaying: Boolean,
        ) {
            activeGeckoMediaSession = geckoMediaSession?.let { WeakReference(it) }
            val intent = Intent(context, MediaPlaybackService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_ARTIST, artist)
                putExtra(EXTRA_ALBUM, album)
                putExtra(EXTRA_IS_PLAYING, isPlaying)
                putExtra(EXTRA_STARTED_FOREGROUND, isPlaying)
            }
            runCatching {
                if (isPlaying) {
                    ContextCompat.startForegroundService(context, intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun stop(context: Context) {
            activeGeckoMediaSession = null
            runCatching {
                context.stopService(Intent(context, MediaPlaybackService::class.java))
            }
        }
    }
}
