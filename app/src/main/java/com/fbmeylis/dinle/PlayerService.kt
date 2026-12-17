package com.fbmeylis.dinle

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener

/** What is loaded in the player right now. Changed and read on the main thread only. */
object Player {
    enum class Status { IDLE, LOADING, NO_VOICE, ERROR }

    var book: Book? = null
    var sentences: List<String> = emptyList()
    var playing = false
    var status = Status.IDLE
    var translit = false

    /** Sleep timer: clock time to stop at, or stop when the chapter ends. */
    var sleepAt = 0L
    var sleepChapterEnd = false

    var service: PlayerService? = null
    val listeners = ArrayList<() -> Unit>()

    fun changed() {
        listeners.toList().forEach { it() }
    }

    fun open(c: Context, id: String): Book? {
        book?.let { if (it.id == id) return it }
        service?.pause()
        val b = Store.load(c, id) ?: return null
        book = b
        sentences = Store.sentences(c, id, b.chapter)
        status = Status.IDLE
        translit = false
        Prefs.setLastBook(c, id)
        changed()
        return b
    }

    fun close(c: Context, id: String) {
        if (book?.id != id) return
        service?.pause()
        book = null
        sentences = emptyList()
        if (Prefs.lastBook(c) == id) Prefs.setLastBook(c, null)
        changed()
    }

    fun goTo(c: Context, chapter: Int, sentence: Int) {
        val b = book ?: return
        val ch = chapter.coerceIn(0, b.chapters.size - 1)
        if (ch != b.chapter || sentences.isEmpty()) {
            b.chapter = ch
            sentences = Store.sentences(c, b.id, ch)
        }
        b.sentence = sentence.coerceIn(0, maxOf(0, sentences.size - 1))
        Store.savePos(c, b)
        service?.positionChanged()
        changed()
    }

    /** Moves one sentence or one chapter; works whether or not the reading service is running. */
    fun step(c: Context, action: String) {
        val b = book ?: return
        when (action) {
            PlayerService.REW -> if (b.sentence > 0) goTo(c, b.chapter, minOf(b.sentence, sentences.size) - 1)
            else if (b.chapter > 0) {
                goTo(c, b.chapter - 1, 0)
                goTo(c, b.chapter, sentences.size - 1)
            }
            PlayerService.FWD -> if (b.sentence + 1 < sentences.size) goTo(c, b.chapter, b.sentence + 1)
            else if (b.chapter + 1 < b.chapters.size) goTo(c, b.chapter + 1, 0)
            PlayerService.PREV -> if (b.sentence > 2 || b.chapter == 0) goTo(c, b.chapter, 0) else goTo(c, b.chapter - 1, 0)
            PlayerService.NEXT -> if (b.chapter + 1 < b.chapters.size) goTo(c, b.chapter + 1, 0)
        }
    }

    fun setRate(c: Context, rate: Float) {
        Prefs.setRate(c, rate)
        service?.rateChanged()
        changed()
    }

    /** Call after the book language or the chosen voice changed. */
    fun voiceChanged() {
        status = Status.IDLE
        translit = false
        service?.voiceChanged()
        changed()
    }

    fun setSleep(minutes: Int, chapterEnd: Boolean) {
        sleepAt = if (minutes > 0) System.currentTimeMillis() + minutes * 60_000L else 0L
        sleepChapterEnd = chapterEnd
        changed()
    }
}

/** Reads the loaded book aloud, sentence by sentence, and keeps going with the screen off. */
class PlayerService : Service() {
    companion object {
        const val PLAY = "com.fbmeylis.dinle.PLAY"
        const val PAUSE = "com.fbmeylis.dinle.PAUSE"
        const val TOGGLE = "com.fbmeylis.dinle.TOGGLE"
        const val REW = "com.fbmeylis.dinle.REW"
        const val FWD = "com.fbmeylis.dinle.FWD"
        const val PREV = "com.fbmeylis.dinle.PREV"
        const val NEXT = "com.fbmeylis.dinle.NEXT"
        private const val NOTIF_ID = 1

        fun send(c: Context, action: String) {
            try {
                c.startForegroundService(Intent(c, PlayerService::class.java).setAction(action))
            } catch (_: Exception) {
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var resolved: Resolved? = null
    private var resolvedKey = ""
    private var resolveToken = 0
    private var token = 0
    private var queued = -1
    private var wantPlay = false
    private var errors = 0
    private var resumeOnFocus = false
    private var hasFocus = false
    private var foreground = false

    private lateinit var session: MediaSession
    private lateinit var audio: AudioManager
    private lateinit var focusRequest: AudioFocusRequest
    private var wakeLock: PowerManager.WakeLock? = null
    private var coverFor = ""
    private var coverBitmap: Bitmap? = null

    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            if (Player.playing || wantPlay) pause()
        }
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                resumeOnFocus = false
                hasFocus = false
                pause()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                val was = Player.playing || wantPlay
                pause(true)
                hasFocus = false
                resumeOnFocus = was
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasFocus = true
                if (resumeOnFocus) {
                    resumeOnFocus = false
                    play()
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Player.service = this
        audio = getSystemService(AudioManager::class.java)
        focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener(focusListener, main)
            .build()
        wakeLock = getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dinle:playback")
            ?.apply { setReferenceCounted(false) }
        session = MediaSession(this, "Dinle")
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() = play()
            override fun onPause() { pause() }
            override fun onStop() { pause() }
            override fun onSkipToNext() = step(FWD)
            override fun onSkipToPrevious() = step(REW)
            override fun onFastForward() = step(FWD)
            override fun onRewind() = step(REW)
        })
        session.isActive = true
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(noisy, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(noisy, filter)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Player.book == null) Prefs.lastBook(this)?.let { Player.open(this, it) }
        goForeground()
        if (Player.book == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
            stopSelf()
            return START_NOT_STICKY
        }
        val action = intent?.action
        when (action) {
            PLAY -> play()
            PAUSE -> pause()
            TOGGLE -> if (Player.playing || wantPlay) pause() else play()
            REW, FWD, PREV, NEXT -> step(action ?: "")
        }
        if (!Player.playing && !wantPlay) leaveForeground()
        return START_NOT_STICKY
    }

    private fun step(action: String) = Player.step(this, action)

    fun play() {
        val b = Player.book ?: return
        if (b.finished || Player.sentences.isEmpty() || b.sentence >= Player.sentences.size) {
            if (b.finished) Player.goTo(this, 0, 0) else Player.goTo(this, b.chapter, b.sentence)
        }
        if (Player.sentences.isEmpty()) return
        if (!hasFocus) {
            hasFocus = audio.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            if (!hasFocus) return
        }
        wantPlay = true
        goForeground()
        ensureVoice { ok ->
            if (!wantPlay) return@ensureVoice
            if (!ok) {
                wantPlay = false
                Player.playing = false
                Player.status = Player.Status.NO_VOICE
                update()
                leaveForeground()
                return@ensureVoice
            }
            Player.status = Player.Status.IDLE
            Player.playing = true
            errors = 0
            try { wakeLock?.acquire(6 * 60 * 60 * 1000L) } catch (_: Exception) {}
            speakCurrent()
            update()
        }
    }

    fun pause(keepFocus: Boolean = false) {
        wantPlay = false
        resumeOnFocus = false
        token++
        try { resolved?.tts?.stop() } catch (_: Exception) {}
        val was = Player.playing
        Player.playing = false
        if (Player.status == Player.Status.LOADING) Player.status = Player.Status.IDLE
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        Player.book?.let { if (was) Store.savePos(this, it) }
        if (!keepFocus && hasFocus) {
            try { audio.abandonAudioFocusRequest(focusRequest) } catch (_: Exception) {}
            hasFocus = false
        }
        update()
        leaveForeground()
    }

    fun positionChanged() {
        if (Player.playing) speakCurrent()
        update()
    }

    fun rateChanged() {
        try { resolved?.tts?.setSpeechRate(Prefs.rate(this)) } catch (_: Exception) {}
        if (Player.playing) speakCurrent()
    }

    fun voiceChanged() {
        val was = Player.playing || wantPlay
        pause()
        dropVoice()
        if (was) play()
    }

    private fun dropVoice() {
        resolveToken++
        try { resolved?.tts?.shutdown() } catch (_: Exception) {}
        resolved = null
        resolvedKey = ""
    }

    private fun ensureVoice(cb: (Boolean) -> Unit) {
        val b = Player.book ?: return cb(false)
        val pref = Prefs.voice(this, b.lang)
        val key = "${b.lang}|$pref"
        val cur = resolved
        if (cur != null && key == resolvedKey) return cb(true)
        dropVoice()
        Player.status = Player.Status.LOADING
        Player.changed()
        val my = ++resolveToken
        Voices.resolve(this, b.lang, pref) { r ->
            if (my != resolveToken) {
                try { r?.tts?.shutdown() } catch (_: Exception) {}
                return@resolve
            }
            if (r == null) {
                cb(false)
                return@resolve
            }
            resolved = r
            resolvedKey = key
            Player.translit = r.translit
            try {
                r.tts.setAudioAttributes(attrs)
                r.tts.setSpeechRate(Prefs.rate(this))
                r.tts.setOnUtteranceProgressListener(listener)
            } catch (_: Exception) {
            }
            cb(true)
        }
    }

    private val listener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            main.post { started(utteranceId) }
        }

        override fun onDone(utteranceId: String?) {
            main.post { finished(utteranceId, false) }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            main.post { finished(utteranceId, true) }
        }
    }

    /** Sentence index of an utterance that belongs to the current run, or -1 for a stale one. */
    private fun indexOf(id: String?): Int {
        val parts = id?.split(':') ?: return -1
        if (parts.size != 2 || parts[0] != token.toString()) return -1
        return parts[1].toIntOrNull() ?: -1
    }

    /**
     * Hands the next sentence to the voice. Sentences are queued ahead of the one being
     * spoken, so the voice runs on without a gap between them.
     */
    private fun enqueue(mode: Int): Boolean {
        val r = resolved ?: return false
        val i = queued + 1
        val raw = Player.sentences.getOrNull(i) ?: return false
        val text = if (r.translit) Lang.tkToTr(raw) else raw
        val rc = try {
            r.tts.speak(text, mode, Bundle(), "$token:$i")
        } catch (e: Exception) {
            TextToSpeech.ERROR
        }
        if (rc != TextToSpeech.SUCCESS) return false
        queued = i
        return true
    }

    /** Starts reading at the current position, dropping anything queued before. */
    private fun speakCurrent() {
        val b = Player.book ?: return
        if (resolved == null) return
        if (b.sentence >= Player.sentences.size) return nextChapter()
        token++
        queued = b.sentence - 1
        if (!enqueue(TextToSpeech.QUEUE_FLUSH)) {
            val id = "$token:${b.sentence}"
            main.postDelayed({ finished(id, true) }, 300)
            return
        }
        enqueue(TextToSpeech.QUEUE_ADD)
    }

    private fun started(id: String?) {
        val i = indexOf(id)
        val b = Player.book ?: return
        if (i < 0 || !Player.playing) return
        if (b.sentence != i) {
            b.sentence = i
            b.lastPlayed = System.currentTimeMillis()
            Store.savePos(this, b)
            Player.changed()
        }
        while (queued < i + 2 && enqueue(TextToSpeech.QUEUE_ADD)) {
            // keep two sentences waiting behind the one being spoken
        }
    }

    private fun finished(id: String?, error: Boolean) {
        val i = indexOf(id)
        val b = Player.book ?: return
        if (i < 0 || !Player.playing) return
        if (error) {
            errors++
            if (errors >= 4) {
                pause()
                dropVoice()
                Player.status = Player.Status.ERROR
                Player.changed()
                return
            }
        } else {
            errors = 0
        }
        b.lastPlayed = System.currentTimeMillis()
        if (i + 1 >= Player.sentences.size) {
            nextChapter()
            return
        }
        if (Player.sleepAt > 0 && System.currentTimeMillis() >= Player.sleepAt) {
            Player.sleepAt = 0
            b.sentence = i + 1
            Store.savePos(this, b)
            pause()
            return
        }
        if (queued <= i) {
            // nothing is waiting in the voice's queue, so start the next sentence directly
            b.sentence = i + 1
            Store.savePos(this, b)
            Player.changed()
            speakCurrent()
        }
    }

    private fun nextChapter() {
        val b = Player.book ?: return
        if (b.chapter + 1 < b.chapters.size) {
            b.chapter++
            b.sentence = 0
            Player.sentences = Store.sentences(this, b.id, b.chapter)
            Store.savePos(this, b)
            if (Player.sleepChapterEnd || (Player.sleepAt > 0 && System.currentTimeMillis() >= Player.sleepAt)) {
                Player.sleepChapterEnd = false
                Player.sleepAt = 0
                pause()
                return
            }
            try { wakeLock?.acquire(6 * 60 * 60 * 1000L) } catch (_: Exception) {}
            update()
            speakCurrent()
        } else {
            b.sentence = Player.sentences.size
            Player.sleepChapterEnd = false
            Store.savePos(this, b)
            pause()
        }
    }

    // ---------- notification and media session ----------

    private fun goForeground() {
        try {
            startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            foreground = true
        } catch (_: Exception) {
        }
    }

    private fun leaveForeground() {
        if (foreground) {
            stopForeground(STOP_FOREGROUND_DETACH)
            foreground = false
        }
    }

    private fun update() {
        val b = Player.book
        val state = if (Player.playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                        PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND or PlaybackState.ACTION_STOP
                )
                .setState(state, PlaybackState.PLAYBACK_POSITION_UNKNOWN, if (Player.playing) Prefs.rate(this) else 0f)
                .build()
        )
        if (b != null) {
            session.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, b.title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, chapterLabel(b))
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, b.author)
                    .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, cover(b))
                    .build()
            )
            try {
                getSystemService(android.app.NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification())
            } catch (_: Exception) {
            }
        }
        Player.changed()
    }

    private fun chapterLabel(b: Book): String {
        val t = b.chapters.getOrNull(b.chapter)?.title ?: ""
        return t.ifBlank { L.wrap(this).getString(R.string.part_n, b.chapter + 1) }
    }

    private fun cover(b: Book): Bitmap {
        coverBitmap?.let { if (coverFor == b.id + b.title) return it }
        val bmp = Bitmap.createBitmap(400, 600, Bitmap.Config.ARGB_8888)
        val d = CoverDrawable(b.title, b.author, resources.getFont(R.font.literata_bold), resources.getFont(R.font.golos_medium))
        d.setBounds(0, 0, 400, 600)
        d.draw(Canvas(bmp))
        coverBitmap = bmp
        coverFor = b.id + b.title
        return bmp
    }

    private fun action(icon: Int, label: Int, action: String): Notification.Action {
        val pi = PendingIntent.getForegroundService(
            this, action.hashCode(), Intent(this, PlayerService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Action.Builder(Icon.createWithResource(this, icon), L.wrap(this).getString(label), pi).build()
    }

    private fun buildNotification(): Notification {
        val b = Player.book
        val open = Intent(this, if (b != null) PlayerActivity::class.java else MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (b != null) open.putExtra("id", b.id)
        val content = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val nb = Notification.Builder(this, App.CH_PLAYBACK)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(b?.title ?: getString(R.string.app_name))
            .setContentText(if (b != null) chapterLabel(b) else "")
            .setContentIntent(content)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setOngoing(Player.playing)
        if (b != null) {
            nb.setLargeIcon(cover(b))
            nb.addAction(action(R.drawable.ic_rew, R.string.prev_sentence, REW))
            if (Player.playing || wantPlay) nb.addAction(action(R.drawable.ic_pause, R.string.pause, PAUSE))
            else nb.addAction(action(R.drawable.ic_play, R.string.play, PLAY))
            nb.addAction(action(R.drawable.ic_fwd, R.string.next_sentence, FWD))
            nb.style = Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1, 2)
        }
        return nb.build()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!Player.playing && !wantPlay) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        wantPlay = false
        token++
        Player.playing = false
        Player.book?.let { Store.savePos(this, it) }
        dropVoice()
        try { unregisterReceiver(noisy) } catch (_: Exception) {}
        try { audio.abandonAudioFocusRequest(focusRequest) } catch (_: Exception) {}
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        session.isActive = false
        session.release()
        if (Player.service === this) Player.service = null
        Player.changed()
        super.onDestroy()
    }
}
