package com.fbmeylis.dinle

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Progress of saving a book as audio files. Read on the main thread. */
object Exporter {
    var bookId: String? = null
    var chapter = 0
    var total = 0
    var running = false
    val listeners = ArrayList<() -> Unit>()

    fun changed() {
        listeners.toList().forEach { it() }
    }

    fun folder(b: Book): String = Environment.DIRECTORY_AUDIOBOOKS + "/Dinle/" + safeName(b.title, 60)

    fun safeName(s: String, max: Int): String {
        val t = s.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ").replace(Regex("\\s+"), " ").trim().trim('.')
        return (if (t.length > max) t.substring(0, max).trim() else t).ifBlank { "Book" }
    }

    /** Chapters whose saved audio file still exists. */
    fun existing(c: Context, id: String): Map<Int, String> {
        val all = Store.audio(c, id)
        if (all.isEmpty()) return all
        val ok = HashMap<Int, String>()
        for ((k, v) in all) {
            try {
                c.contentResolver.query(Uri.parse(v), arrayOf(MediaStore.MediaColumns._ID), null, null, null)?.use {
                    if (it.count > 0) ok[k] = v
                }
            } catch (_: Exception) {
            }
        }
        if (ok.size != all.size) Store.setAudio(c, id, ok)
        return ok
    }

    fun deleteAudio(c: Context, id: String) {
        for (v in Store.audio(c, id).values) {
            try {
                c.contentResolver.delete(Uri.parse(v), null, null)
            } catch (_: Exception) {
            }
        }
        Store.setAudio(c, id, emptyMap())
    }
}

/** Renders every chapter of a book to an audio file in the phone's Audiobooks folder. */
class ExportService : Service() {
    companion object {
        const val START = "com.fbmeylis.dinle.EXPORT_START"
        const val CANCEL = "com.fbmeylis.dinle.EXPORT_CANCEL"
        private const val NOTIF_ID = 2
        private const val DONE_ID = 3

        fun start(c: Context, bookId: String) {
            try {
                c.startForegroundService(Intent(c, ExportService::class.java).setAction(START).putExtra("id", bookId))
            } catch (_: Exception) {
            }
        }

        fun cancel(c: Context) {
            try {
                c.startService(Intent(c, ExportService::class.java).setAction(CANCEL))
            } catch (_: Exception) {
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var cancelled = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var title = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == CANCEL) {
            cancelled = true
            if (!Exporter.running) stopSelf()
            return START_NOT_STICKY
        }
        try {
            startForeground(NOTIF_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (_: Exception) {
        }
        val id = intent?.getStringExtra("id")
        val book = if (id != null && !Exporter.running) Store.load(this, id) else null
        if (book == null) {
            if (!Exporter.running) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        cancelled = false
        title = book.title
        Exporter.bookId = book.id
        Exporter.total = book.chapters.size
        Exporter.chapter = 0
        Exporter.running = true
        Exporter.changed()
        updateNotification()
        wakeLock = getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dinle:export")
            ?.apply { setReferenceCounted(false) }
        try { wakeLock?.acquire(8 * 60 * 60 * 1000L) } catch (_: Exception) {}
        Voices.resolve(this, book.lang, Prefs.voice(this, book.lang)) { r ->
            if (r == null) {
                done(false)
            } else {
                Thread {
                    val ok = try {
                        work(book, r)
                    } catch (e: Throwable) {
                        false
                    }
                    try { r.tts.shutdown() } catch (_: Exception) {}
                    main.post { done(ok) }
                }.start()
            }
        }
        return START_NOT_STICKY
    }

    private fun done(ok: Boolean) {
        Exporter.running = false
        Exporter.changed()
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (!cancelled) {
            val l = L.wrap(this)
            val n = Notification.Builder(this, App.CH_EXPORT)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(l.getString(if (ok) R.string.export_done else R.string.export_failed))
                .setContentText(title)
                .setAutoCancel(true)
                .setContentIntent(openIntent())
                .build()
            try { getSystemService(NotificationManager::class.java)?.notify(DONE_ID, n) } catch (_: Exception) {}
        }
        stopSelf()
    }

    private fun openIntent(): PendingIntent {
        val i = Intent(this, PlayerActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        Exporter.bookId?.let { i.putExtra("id", it) }
        return PendingIntent.getActivity(this, 1, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun notification(): Notification {
        val l = L.wrap(this)
        val stop = PendingIntent.getService(
            this, 2, Intent(this, ExportService::class.java).setAction(CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = if (Exporter.total > 0) l.getString(R.string.saving_audio, maxOf(1, Exporter.chapter), Exporter.total)
        else l.getString(R.string.channel_export)
        return Notification.Builder(this, App.CH_EXPORT)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title.ifBlank { l.getString(R.string.app_name) })
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(maxOf(1, Exporter.total), Exporter.chapter, Exporter.total == 0)
            .setContentIntent(openIntent())
            .addAction(Notification.Action.Builder(null, l.getString(R.string.stop_saving), stop).build())
            .build()
    }

    private fun updateNotification() {
        try { getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, notification()) } catch (_: Exception) {}
    }

    /** Runs on a worker thread. Returns false when nothing could be saved. */
    private fun work(b: Book, r: Resolved): Boolean {
        val results = LinkedBlockingQueue<Pair<String, Boolean>>()
        r.tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) {
                results.offer(Pair(utteranceId ?: "", true))
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                results.offer(Pair(utteranceId ?: "", false))
            }
        })
        r.tts.setSpeechRate(1f)
        val dir = File(cacheDir, "export")
        dir.deleteRecursively()
        dir.mkdirs()
        val saved = HashMap(Exporter.existing(this, b.id))
        var counter = 0
        var failedChapters = 0
        var forceWav = false
        val partName = L.wrap(this)

        for (ch in b.chapters.indices) {
            if (cancelled) break
            main.post {
                Exporter.chapter = ch + 1
                Exporter.changed()
                updateNotification()
            }
            if (saved.containsKey(ch)) continue
            val sentences = Store.sentences(this, b.id, ch)
            if (sentences.isEmpty()) continue
            val chunks = ArrayList<String>()
            val sb = StringBuilder()
            for (s in sentences) {
                if (sb.isNotEmpty() && sb.length + s.length > 900) {
                    chunks.add(sb.toString())
                    sb.setLength(0)
                }
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(s)
            }
            if (sb.isNotEmpty()) chunks.add(sb.toString())

            var attempt = 0
            var outFile: File? = null
            while (attempt < 2 && outFile == null && !cancelled) {
                attempt++
                val wavMode = forceWav
                val target = File(dir, if (wavMode) "out.wav" else "out.m4a")
                target.delete()
                var sink: AudioSink? = null
                var broken = false
                var wrote = false
                try {
                    for (chunk in chunks) {
                        if (cancelled) break
                        val wav = File(dir, "chunk.wav")
                        wav.delete()
                        val id = "x${++counter}"
                        val text = if (r.translit) Lang.tkToTr(chunk) else chunk
                        if (r.tts.synthesizeToFile(text, Bundle(), wav, id) != TextToSpeech.SUCCESS) continue
                        var ok = false
                        val deadline = System.currentTimeMillis() + 180_000
                        while (System.currentTimeMillis() < deadline && !cancelled) {
                            val res = results.poll(500, TimeUnit.MILLISECONDS) ?: continue
                            if (res.first == id) {
                                ok = res.second
                                break
                            }
                        }
                        if (!ok) continue
                        val pcm = Wav.read(wav) ?: continue
                        if (sink == null) {
                            sink = if (wavMode) WavSink(target, pcm.rate, pcm.channels) else M4aSink(target, pcm.rate, pcm.channels)
                        }
                        sink.write(pcm)
                        wrote = true
                    }
                    if (cancelled || !wrote) {
                        sink?.abort()
                    } else {
                        sink?.finish()
                        outFile = target
                    }
                } catch (e: Throwable) {
                    try { sink?.abort() } catch (_: Throwable) {}
                    broken = true
                }
                if (cancelled) try { r.tts.stop() } catch (_: Exception) {}
                if (broken && !wavMode) forceWav = true else if (outFile == null) break
            }
            val f = outFile
            if (f == null) {
                if (!cancelled) failedChapters++
                continue
            }
            val chapterTitle = b.chapters[ch].title.ifBlank { partName.getString(R.string.part_n, ch + 1) }
            val ext = if (f.name.endsWith(".wav")) "wav" else "m4a"
            val display = String.format(java.util.Locale.ROOT, "%03d %s.%s", ch + 1, Exporter.safeName(chapterTitle, 70), ext)
            val uri = publish(f, display, if (ext == "wav") "audio/x-wav" else "audio/mp4", Exporter.folder(b))
            f.delete()
            if (uri == null) {
                failedChapters++
                continue
            }
            saved[ch] = uri.toString()
            Store.setAudio(this, b.id, saved)
            main.post { Exporter.changed() }
        }
        dir.deleteRecursively()
        return saved.isNotEmpty() && failedChapters < b.chapters.size
    }

    private fun publish(f: File, name: String, mime: String, folder: String): Uri? {
        val cr = contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = try {
            cr.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
        } catch (e: Exception) {
            null
        } ?: return null
        return try {
            val out = cr.openOutputStream(uri) ?: throw IllegalStateException("no stream")
            out.use { o -> f.inputStream().use { it.copyTo(o) } }
            val fin = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            cr.update(uri, fin, null, null)
            uri
        } catch (e: Exception) {
            try { cr.delete(uri, null, null) } catch (_: Exception) {}
            null
        }
    }

    override fun onDestroy() {
        cancelled = true
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        super.onDestroy()
    }
}
