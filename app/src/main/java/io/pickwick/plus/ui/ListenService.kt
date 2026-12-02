package io.pickwick.plus.ui

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.ui.PlayerNotificationManager

/**
 * The service half of playback: runs for the whole playback session (started
 * from attachSources while the activity is still in front — a foreground
 * start is always allowed and lands immediately, where the old start-at-onStop
 * dance raced the Android 12+ background-start grace window and got the app
 * killed by the FGS watchdog). While the player isn't in front — screen off,
 * or another app on top — being a foreground service is what keeps the
 * process (and so the audio) alive.
 *
 * The player itself stays owned by [PlayerActivity], which survives its own
 * onStop; the service adopts it through the static handoff below. Single
 * ownership is deliberate: two players would mean two decoders and two
 * positions to reconcile, and returning to the activity would have to hand
 * playback back. Here, coming back is a no-op for the player — only the
 * notification goes away.
 *
 * The media notification puts a pause button on the lock screen, and the
 * [MediaSession] behind it routes headset buttons too.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class ListenService : Service() {

    companion object {
        /** Set by PlayerActivity right before start(); cleared in its onDestroy. */
        var player: ExoPlayer? = null
        var title: String = ""

        private const val NOTIFICATION_ID = 41
        private const val CHANNEL_ID = "listening"

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context, Intent(context, ListenService::class.java)
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ListenService::class.java))
        }

        /**
         * Synchronous counterpart to [stop]: stopService's teardown runs on the
         * service's own schedule, which can land after the caller has already
         * released the player. Called from PlayerActivity.onDestroy right
         * before player.release() so the notification/session let go of the
         * player first, deterministically, instead of racing the release.
         */
        fun detachNow() {
            liveInstance?.let { service ->
                service.notifications?.setPlayer(null)
                service.notifications = null
                service.session?.release()
                service.session = null
            }
        }

        private var liveInstance: ListenService? = null

        /**
         * Whether a service instance is currently alive. Used by
         * PlayerActivity to repair-start only when it's actually gone
         * (notification swiped while paused, or a failed start) instead of
         * re-sending startForegroundService on every lifecycle flip.
         */
        val running: Boolean get() = liveInstance != null
    }

    private var session: MediaSession? = null
    private var notifications: PlayerNotificationManager? = null

    /** Brings the app's existing task (player on top) to the front. */
    private fun taskToFrontIntent(): PendingIntent? =
        packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(
                this, 0, it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        liveInstance = this
        val channel = NotificationChannel(
            CHANNEL_ID, "Playing in background", NotificationManager.IMPORTANCE_LOW
        ).apply { description = "Audio continues while the screen is off" }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val exo = player
        if (exo == null) {
            // Restarted by the system with no live player to adopt — nothing to do.
            stopSelf()
            return START_NOT_STICKY
        }
        // Foreground immediately (the post-start window is short and an ANR
        // here kills playback); a bare notification first, replaced in place —
        // same id — by PlayerNotificationManager's media-style one below.
        // Every startForegroundService() expects a matching startForeground(),
        // so this stays unconditional; the invalidate() below repairs the
        // re-entry case.
        //
        // Guarded because Android 12+ can refuse it: the screen-off path
        // (power button) drops the app out of the foreground-start-allowed
        // state immediately, and the activity's onStop — which requested this
        // start — can be delivered after the grace window has closed. The
        // refusal lands *here*, as ForegroundServiceStartNotAllowedException
        // out of startForeground, not at the startForegroundService call the
        // activity wrapped in runCatching — uncaught it takes down the whole
        // app mid-playback. Degrade instead: no notification/lock-screen
        // controls this time, audio keeps running on the activity-owned
        // player for as long as the process is kept alive.
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID,
                NotificationCompat.Builder(this, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_media_play)
                    .setContentTitle(title.ifBlank { "Playing" })
                    .setContentIntent(taskToFrontIntent())
                    .setOnlyAlertOnce(true)
                    .build(),
                if (Build.VERSION.SDK_INT >= 29)
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
            )
        } catch (e: IllegalStateException) {
            android.util.Log.w("PickwickPlus", "foreground start refused", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (session != null) {
            // Re-entry (PlayerActivity starts the service both from onStop
            // mid-resolve and again from attachSources): the bootstrap
            // notification above just replaced PNM's media-style one, which
            // would cost the lock-screen controls until the next player event.
            // Ask PNM to repost immediately instead.
            notifications?.invalidate()
        }
        if (session == null) {
            // setId: media3 requires process-unique session IDs, and CarService
            // holds one too. Both defaulting to "" crashed the app the moment
            // the system bound CarService (media-app indexing) while this
            // session was live — device crash log 2026-08-28.
            val s = MediaSession.Builder(this, exo).setId("listen").build()
            session = s
            notifications = PlayerNotificationManager.Builder(this, NOTIFICATION_ID, CHANNEL_ID)
                .setMediaDescriptionAdapter(object :
                    PlayerNotificationManager.MediaDescriptionAdapter {
                    override fun getCurrentContentTitle(player: Player): CharSequence =
                        title.ifBlank { "Pickwick+" }

                    // Tap-through: the package's launch intent brings the
                    // existing task to the front as-is — PlayerActivity is on
                    // top of it, so the playing video reappears. (Not a direct
                    // PlayerActivity intent: that would stack a second player
                    // and restart playback.) Needs MainActivity to be
                    // singleTop, not singleTask — a singleTask launch clears
                    // the activities above it, killing the player.
                    override fun createCurrentContentIntent(player: Player): PendingIntent? =
                        taskToFrontIntent()

                    override fun getCurrentContentText(player: Player): CharSequence? = null

                    override fun getCurrentLargeIcon(
                        player: Player,
                        callback: PlayerNotificationManager.BitmapCallback
                    ): Bitmap? = null
                })
                // Swiping the notification away means "done". On Android 14+
                // the swipe is possible DURING playback (not just paused, as
                // the pre-14 behavior assumed) — pause first, or the audio
                // would keep running with no controls and no foreground
                // service until the system killed the background process
                // mid-sentence.
                .setNotificationListener(object : PlayerNotificationManager.NotificationListener {
                    override fun onNotificationCancelled(
                        notificationId: Int,
                        dismissedByUser: Boolean
                    ) {
                        if (dismissedByUser) player?.pause()
                        stopSelf()
                    }
                })
                .build()
                .apply {
                    // The compat token is the bridge PlayerNotificationManager
                    // (media3-ui) still speaks; media3-session builds it.
                    setMediaSessionToken(s.sessionCompatToken)
                    // One video, no queue: pause is the only decision the lock
                    // screen needs to offer.
                    setUseNextAction(false)
                    setUsePreviousAction(false)
                    setUseStopAction(false)
                    setSmallIcon(android.R.drawable.ic_media_play)
                    setPlayer(exo)
                }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (liveInstance === this) liveInstance = null
        notifications?.setPlayer(null)
        notifications = null
        session?.release()
        session = null
        super.onDestroy()
    }
}
