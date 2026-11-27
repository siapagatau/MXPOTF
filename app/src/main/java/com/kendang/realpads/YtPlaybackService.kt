package com.kendang.realpads

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

// Pemutar YOUTUBE di latar belakang (seperti pemutar musik lain).
// Saat app ditinggalkan (Home / app lain) dan mode YOUTUBE sedang nyala, service foreground ini dijalankan:
//   - menjaga proses tetap hidup supaya WebView YouTube terus memutar suara (tidak berhenti),
//   - menampilkan notifikasi media (judul video, bilah durasi yang bisa digeser, tombol Mundur 10 dtk / Putar-Jeda / Maju 10 dtk / Tutup)
//     + MediaSession (tombol headset / layar kunci).
// Begitu app dibuka lagi, service dihentikan dan notifikasinya hilang. Tidak menyentuh jalur audio mic / native sama sekali.
class YtPlaybackService : Service() {

    companion object {
        private const val CHANNEL_ID = "yt_playback_channel"
        private const val NOTIF_ID = 1003
        const val ACTION_TOGGLE = "com.kendang.realpads.action.YT_TOGGLE"
        const val ACTION_CLOSE = "com.kendang.realpads.action.YT_CLOSE"
        const val ACTION_REWIND = "com.kendang.realpads.action.YT_REWIND"
        const val ACTION_FORWARD = "com.kendang.realpads.action.YT_FORWARD"
        /** Lompatan tombol Mundur / Maju (detik). */
        private const val SKIP_SEC = 10.0

        @Volatile private var instance: YtPlaybackService? = null
        private val main = Handler(Looper.getMainLooper())

        val running: Boolean get() = instance != null

        fun start(context: Context) {
            if (instance != null) return
            runCatching {
                ContextCompat.startForegroundService(context.applicationContext, Intent(context.applicationContext, YtPlaybackService::class.java))
            }
        }

        fun stop(context: Context) {
            context.applicationContext.stopService(Intent(context.applicationContext, YtPlaybackService::class.java))
        }

        /** Judul / status putar berubah -> perbarui notifikasi (aman dipanggil dari thread mana pun). */
        fun notifyChanged() {
            if (instance == null) return
            main.post { instance?.refresh() }
        }

        /** Posisi putar dilaporkan tiap detik: hanya sinkronkan bilah geser bila posisi melompat (aman dari thread mana pun). */
        fun notifyTime() {
            if (instance == null) return
            main.post { instance?.syncPositionIfJumped() }
        }
    }

    private var session: MediaSession? = null

    // Posisi yang terakhir dikirim ke MediaSession (untuk mendeteksi lompatan akibat geser).
    private var syncedPosMs = 0L
    private var syncedAtMs = 0L
    private var syncedPlaying = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Pemutar YouTube", NotificationManager.IMPORTANCE_LOW))
        session = MediaSession(this, "MixjosYoutube").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { YtWeb.play() }
                override fun onPause() { YtWeb.pause() }
                override fun onStop() { closeAll() }
                override fun onSeekTo(pos: Long) { seekFromUser(pos / 1000.0) }
                override fun onRewind() { YtWeb.seekBy(-SKIP_SEC); updateSessionAndRefreshSoon() }
                override fun onFastForward() { YtWeb.seekBy(SKIP_SEC); updateSessionAndRefreshSoon() }
                override fun onCustomAction(action: String, extras: Bundle?) {
                    when (action) {
                        ACTION_REWIND -> { YtWeb.seekBy(-SKIP_SEC); updateSessionAndRefreshSoon() }
                        ACTION_FORWARD -> { YtWeb.seekBy(SKIP_SEC); updateSessionAndRefreshSoon() }
                    }
                }
            })
            isActive = true
        }
        ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        updateSession()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE -> YtWeb.togglePlay()
            ACTION_CLOSE -> closeAll()
            ACTION_REWIND -> { YtWeb.seekBy(-SKIP_SEC); updateSessionAndRefreshSoon() }
            ACTION_FORWARD -> { YtWeb.seekBy(SKIP_SEC); updateSessionAndRefreshSoon() }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        instance = null
        session?.run { isActive = false; release() }
        session = null
        super.onDestroy()
    }

    // Tombol Tutup: video dijeda dan notifikasi dihilangkan.
    private fun closeAll() {
        YtWeb.pause()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun refresh() {
        if (instance == null) return
        updateSession()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
    }

    // Geser dari bilah notifikasi: pindahkan video, lalu langsung tampilkan posisi baru (tanpa menunggu laporan halaman).
    private fun seekFromUser(sec: Double) {
        YtWeb.seekTo(sec)
        updateSession()
    }

    private fun updateSessionAndRefreshSoon() {
        updateSession()
        refresh()
    }

    // Posisi hasil laporan halaman melenceng > 1,5 dtk dari perkiraan -> video digeser (di halaman / tempat lain): sinkronkan bilahnya.
    private fun syncPositionIfJumped() {
        if (instance == null) return
        val now = System.currentTimeMillis()
        val predicted = syncedPosMs + if (syncedPlaying) now - syncedAtMs else 0L
        val actual = (YtWeb.lastTime * 1000).toLong()
        if (Math.abs(actual - predicted) > 1500L) updateSession()
    }

    private fun updateSession() {
        val s = session ?: return
        val playing = YtWeb.lastPlaying
        val durMs = (YtWeb.lastDuration * 1000).toLong()
        val posMs = (YtWeb.lastTime * 1000).toLong().coerceAtLeast(0L)
        val seekable = durMs > 0L
        // Durasi -1 = tidak diketahui (siaran langsung / belum dimuat): tanpa bilah geser.
        s.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, YtWeb.title.ifEmpty { "YouTube" })
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "YouTube")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, if (seekable) durMs else -1L)
                .build()
        )
        var actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP
        if (seekable) actions = actions or PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_REWIND or PlaybackState.ACTION_FAST_FORWARD
        val pb = PlaybackState.Builder()
            .setActions(actions)
            .setState(
                if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                posMs,
                if (playing) 1f else 0f
            )
        if (seekable) {
            // Tombol Mundur / Maju 10 dtk untuk kontrol media Android 13+ (yang membaca aksi dari sesi, bukan dari notifikasi).
            pb.addCustomAction(ACTION_REWIND, "Mundur 10 detik", android.R.drawable.ic_media_rew)
            pb.addCustomAction(ACTION_FORWARD, "Maju 10 detik", android.R.drawable.ic_media_ff)
        }
        s.setPlaybackState(pb.build())
        syncedPosMs = posMs
        syncedAtMs = System.currentTimeMillis()
        syncedPlaying = playing
    }

    // 83.0 -> "1:23", 3725.0 -> "1:02:05"
    private fun fmt(sec: Double): String {
        val t = sec.toLong().coerceAtLeast(0L)
        val h = t / 3600; val m = (t % 3600) / 60; val x = t % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, x) else String.format("%d:%02d", m, x)
    }

    private fun action(act: String, req: Int): PendingIntent =
        PendingIntent.getService(
            this, req, Intent(this, YtPlaybackService::class.java).apply { action = act },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun buildNotification(): Notification {
        val playing = YtWeb.lastPlaying
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val seekable = YtWeb.lastDuration > 0.0
        val rewind = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_media_rew),
            "Mundur 10 detik",
            action(ACTION_REWIND, 12)
        ).build()
        val toggle = Notification.Action.Builder(
            Icon.createWithResource(this, if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play),
            if (playing) "Jeda" else "Putar",
            action(ACTION_TOGGLE, 10)
        ).build()
        val forward = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_media_ff),
            "Maju 10 detik",
            action(ACTION_FORWARD, 13)
        ).build()
        val close = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            "Tutup",
            action(ACTION_CLOSE, 11)
        ).build()
        val b = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(YtWeb.title.ifEmpty { "YouTube" })
            .setContentText(if (seekable) "Durasi " + fmt(YtWeb.lastDuration) else getString(R.string.app_name))
            .setContentIntent(open)
            .setOngoing(playing)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
        // Video biasa: Mundur, Putar/Jeda, Maju, Tutup (tiga pertama tampil ringkas). Siaran langsung / belum dimuat: Putar/Jeda, Tutup.
        if (seekable) {
            b.addAction(rewind).addAction(toggle).addAction(forward).addAction(close)
        } else {
            b.addAction(toggle).addAction(close)
        }
        val compact = if (seekable) intArrayOf(0, 1, 2) else intArrayOf(0, 1)
        session?.let { b.setStyle(Notification.MediaStyle().setMediaSession(it.sessionToken).setShowActionsInCompactView(*compact)) }
        return b.build()
    }
}
