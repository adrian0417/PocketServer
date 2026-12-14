package es.redmidrive.app.experience

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import es.redmidrive.app.DriveFile
import es.redmidrive.app.GalleryRepository
import es.redmidrive.app.MainActivity
import es.redmidrive.app.R
import es.redmidrive.app.settings.Settings
import java.io.File
import kotlin.concurrent.thread

/**
 * Reproductor de música en segundo plano (v1.45.0, bloque D).
 *
 * Servicio foreground tipo mediaPlayback con MediaSession de la
 * plataforma (sin dependencia nueva): notificación con controles,
 * auriculares/botones multimedia, foco de audio y pausa al
 * desconectar auriculares. La cola vive en memoria del proceso
 * ([MusicPlayback]); la credencial nunca viaja en intents: el
 * streaming se resuelve por el repositorio verificado en cada
 * pista, o desde el blob offline verificado si existe.
 */
object MusicPlayback {
    @Volatile var queue: PlayQueue = PlayQueue()
    @Volatile var coverBytes: ByteArray? = null
    @Volatile var localPaths: Map<String, String> = emptyMap()
    @Volatile var listener: ((State) -> Unit)? = null

    data class State(
        val trackId: String?, val playing: Boolean,
        val positionMs: Long, val durationMs: Long,
        val index: Int, val error: String = ""
    )

    @Volatile var state: State = State(null, false, 0, 0, 0)
        private set

    fun publish(next: State) {
        state = next
        listener?.invoke(next)
    }
}

class MusicService : Service() {
    private var player: MediaPlayer? = null
    private var session: MediaSession? = null
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    private var repository: GalleryRepository? = null
    private var noisyReceiver: BroadcastReceiver? = null
    private var prepared = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        repository = GalleryRepository(this, Settings(this))
        session = MediaSession(this, "NestStoreMusic").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = play()
                override fun onPause() = pause()
                override fun onSkipToNext() = skip(next = true)
                override fun onSkipToPrevious() = skip(next = false)
                override fun onSeekTo(pos: Long) = seekTo(pos)
                override fun onStop() = stopPlayback()
            })
            isActive = true
        }
        noisyReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action ==
                    AudioManager.ACTION_AUDIO_BECOMING_NOISY
                ) {
                    pause()
                }
            }
        }
        registerReceiver(
            noisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        )
        ensureChannel()
    }

    override fun onStartCommand(
        intent: Intent?, flags: Int, startId: Int
    ): Int {
        when (intent?.action) {
            ACTION_PLAY_QUEUE -> {
                val index = intent.getIntExtra(EXTRA_INDEX, 0)
                MusicPlayback.queue = MusicPlayback.queue.copy(
                    index = index.coerceIn(
                        0, maxOf(0,
                            MusicPlayback.queue.tracks.lastIndex))
                )
                loadCurrent(autoplay = true,
                    startPositionMs = intent.getLongExtra(
                        EXTRA_POSITION, 0))
            }
            ACTION_TOGGLE -> if (player?.isPlaying == true) {
                pause()
            } else {
                play()
            }
            ACTION_NEXT -> skip(next = true)
            ACTION_PREV -> skip(next = false)
            ACTION_SEEK -> seekTo(
                intent.getLongExtra(EXTRA_POSITION, 0))
            ACTION_STOP -> stopPlayback()
            else -> if (MusicPlayback.queue.isEmpty) {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(noisyReceiver) }
        releasePlayer()
        session?.isActive = false
        session?.release()
        abandonFocus()
        super.onDestroy()
    }

    // -- reproducción ---------------------------------------------------
    private fun loadCurrent(autoplay: Boolean, startPositionMs: Long) {
        val track = MusicPlayback.queue.current ?: run {
            stopPlayback(); return
        }
        releasePlayer()
        prepared = false
        publish(playing = false, positionMs = startPositionMs)
        startForeground(NOTIFICATION_ID, notification(track, false))
        thread {
            try {
                val local = MusicPlayback.localPaths[track.file.id]
                    ?.let { File(it) }?.takeIf { it.isFile }
                val newPlayer = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(
                                AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    setWakeMode(
                        this@MusicService,
                        PowerManager.PARTIAL_WAKE_LOCK)
                    if (local != null) {
                        setDataSource(local.absolutePath)
                    } else {
                        val (url, headers) = repository!!
                            .familyStreamTarget(track.file)
                        setDataSource(
                            this@MusicService, Uri.parse(url), headers)
                    }
                    setOnPreparedListener { mp ->
                        prepared = true
                        if (startPositionMs > 0) {
                            mp.seekTo(startPositionMs.toInt())
                        }
                        if (autoplay && requestFocus()) mp.start()
                        updateSession()
                        startForeground(
                            NOTIFICATION_ID,
                            notification(track, mp.isPlaying))
                        publish(mp.isPlaying, mp.currentPosition
                            .toLong())
                    }
                    setOnCompletionListener {
                        val next = MusicPlayback.queue.onCompletion()
                        if (next == null) {
                            pause()
                            publish(false, 0)
                        } else {
                            MusicPlayback.queue =
                                MusicPlayback.queue.copy(index = next)
                            loadCurrent(autoplay = true,
                                startPositionMs = 0)
                        }
                    }
                    setOnErrorListener { _, _, _ ->
                        publish(false, 0,
                            error = "No se pudo reproducir " +
                                track.title)
                        true
                    }
                    prepareAsync()
                }
                player = newPlayer
                reportPlayed(track)
            } catch (e: Exception) {
                publish(false, 0,
                    error = "Sin conexión con NestStore: " +
                        (e.message ?: "error"))
            }
        }
    }

    private fun reportPlayed(track: Track) {
        thread {
            runCatching {
                repository?.blockDPost(
                    mapOf("file_id" to track.file.id,
                        "position_ms" to 0),
                    "music", "played")
            }
        }
    }

    private fun play() {
        val track = MusicPlayback.queue.current ?: return
        val current = player
        if (current == null || !prepared) {
            loadCurrent(autoplay = true, startPositionMs =
                MusicPlayback.state.positionMs)
            return
        }
        if (requestFocus()) {
            current.start()
            updateSession()
            startForeground(NOTIFICATION_ID,
                notification(track, true))
            publish(true, current.currentPosition.toLong())
        }
    }

    private fun pause() {
        val current = player ?: return
        if (current.isPlaying) current.pause()
        updateSession()
        MusicPlayback.queue.current?.let {
            startForeground(NOTIFICATION_ID, notification(it, false))
        }
        publish(false, current.currentPosition.toLong())
    }

    private fun skip(next: Boolean) {
        val queue = MusicPlayback.queue
        val target = if (next) {
            queue.nextIndex()
        } else {
            queue.previousIndex(
                player?.currentPosition?.toLong() ?: 0)
        } ?: return
        if (target == queue.index && !next) {
            seekTo(0)
            return
        }
        MusicPlayback.queue = queue.copy(index = target)
        loadCurrent(autoplay = true, startPositionMs = 0)
    }

    private fun seekTo(positionMs: Long) {
        val current = player ?: return
        if (!prepared) return
        val duration = current.duration.toLong()
        val target = if (duration > 0) {
            positionMs.coerceIn(0, duration)
        } else {
            maxOf(0, positionMs)
        }
        current.seekTo(target.toInt())
        updateSession()
        publish(current.isPlaying, target)
    }

    private fun stopPlayback() {
        releasePlayer()
        publish(false, 0)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun releasePlayer() {
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        prepared = false
    }

    private fun publish(
        playing: Boolean, positionMs: Long, error: String = ""
    ) {
        val queue = MusicPlayback.queue
        MusicPlayback.publish(
            MusicPlayback.State(
                trackId = queue.current?.file?.id,
                playing = playing,
                positionMs = positionMs,
                durationMs = runCatching {
                    player?.duration?.toLong() ?: 0
                }.getOrDefault(0),
                index = queue.index,
                error = error
            )
        )
        updateSession()
    }

    // -- foco de audio ----------------------------------------------------
    private fun requestFocus(): Boolean {
        val manager = audioManager ?: return true
        val request = AudioFocusRequest.Builder(
            AudioManager.AUDIOFOCUS_GAIN
        ).setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
        ).setOnAudioFocusChangeListener { change ->
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> pause()
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                    player?.setVolume(0.3f, 0.3f)
                AudioManager.AUDIOFOCUS_GAIN ->
                    player?.setVolume(1f, 1f)
            }
        }.build()
        focusRequest = request
        return manager.requestAudioFocus(request) ==
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonFocus() {
        focusRequest?.let {
            runCatching { audioManager?.abandonAudioFocusRequest(it) }
        }
    }

    // -- sesión y notificación ---------------------------------------------
    private fun updateSession() {
        val track = MusicPlayback.queue.current ?: return
        val current = player
        val playing = current?.isPlaying == true
        val cover = MusicPlayback.coverBytes?.let {
            runCatching {
                BitmapFactory.decodeByteArray(it, 0, it.size)
            }.getOrNull()
        }
        session?.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE,
                    track.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST,
                    track.artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM,
                    track.album)
                .putLong(MediaMetadata.METADATA_KEY_DURATION,
                    runCatching { current?.duration?.toLong() ?: 0 }
                        .getOrDefault(0))
                .apply {
                    if (cover != null) {
                        putBitmap(
                            MediaMetadata.METADATA_KEY_ALBUM_ART,
                            cover)
                    }
                }
                .build()
        )
        session?.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or
                        PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_SKIP_TO_NEXT or
                        PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                        PlaybackState.ACTION_SEEK_TO or
                        PlaybackState.ACTION_STOP
                )
                .setState(
                    if (playing) PlaybackState.STATE_PLAYING
                    else PlaybackState.STATE_PAUSED,
                    runCatching {
                        current?.currentPosition?.toLong() ?: 0
                    }.getOrDefault(0),
                    if (playing) 1f else 0f
                )
                .build()
        )
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID, "Música NestStore",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Reproducción de música en segundo plano"
            }
        )
    }

    private fun actionIntent(action: String, requestCode: Int):
        PendingIntent {
        val intent = Intent(this, MusicService::class.java)
            .setAction(action)
        return PendingIntent.getService(
            this, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun notification(track: Track, playing: Boolean):
        Notification {
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )
        val cover: Bitmap? = MusicPlayback.coverBytes?.let {
            runCatching {
                BitmapFactory.decodeByteArray(it, 0, it.size)
            }.getOrNull()
        }
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(track.title)
            .setContentText(track.subtitle)
            .setContentIntent(openApp)
            .setOngoing(playing)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(
                Notification.Action.Builder(
                    null, "Anterior",
                    actionIntent(ACTION_PREV, 1)).build())
            .addAction(
                Notification.Action.Builder(
                    null, if (playing) "Pausa" else "Reproducir",
                    actionIntent(ACTION_TOGGLE, 2)).build())
            .addAction(
                Notification.Action.Builder(
                    null, "Siguiente",
                    actionIntent(ACTION_NEXT, 3)).build())
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(session?.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
        if (cover != null) builder.setLargeIcon(cover)
        return builder.build()
    }

    companion object {
        const val ACTION_PLAY_QUEUE = "es.redmidrive.MUSIC_PLAY_QUEUE"
        const val ACTION_TOGGLE = "es.redmidrive.MUSIC_TOGGLE"
        const val ACTION_NEXT = "es.redmidrive.MUSIC_NEXT"
        const val ACTION_PREV = "es.redmidrive.MUSIC_PREV"
        const val ACTION_SEEK = "es.redmidrive.MUSIC_SEEK"
        const val ACTION_STOP = "es.redmidrive.MUSIC_STOP"
        const val EXTRA_INDEX = "index"
        const val EXTRA_POSITION = "position_ms"
        private const val CHANNEL_ID = "neststore_music"
        private const val NOTIFICATION_ID = 4501

        fun startQueue(context: Context, index: Int,
                       positionMs: Long = 0) {
            val intent = Intent(context, MusicService::class.java)
                .setAction(ACTION_PLAY_QUEUE)
                .putExtra(EXTRA_INDEX, index)
                .putExtra(EXTRA_POSITION, positionMs)
            context.startForegroundService(intent)
        }

        fun send(context: Context, action: String,
                 positionMs: Long = 0) {
            val intent = Intent(context, MusicService::class.java)
                .setAction(action)
                .putExtra(EXTRA_POSITION, positionMs)
            // Toggle/next/prev con el servicio vivo; si no lo está,
            // startForegroundService lo crea y actúa igual.
            context.startForegroundService(intent)
        }
    }
}
