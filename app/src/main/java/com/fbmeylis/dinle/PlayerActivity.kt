package com.fbmeylis.dinle

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.TypefaceSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

class PlayerActivity : BaseActivity() {
    private lateinit var bookId: String
    private val refresh: () -> Unit = { render() }
    private val ticker = Handler(Looper.getMainLooper())
    private var shownKey = ""
    private var seeking = false
    private var audioCount = 0
    private val chipValues = HashMap<String, TextView>()

    private lateinit var reading: TextView
    private lateinit var seek: SeekBar
    private lateinit var medium: Typeface

    private val book: Book? get() = Player.book?.takeIf { it.id == bookId }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra("id")
        if (id == null || Player.open(this, id) == null) {
            finish()
            return
        }
        bookId = id
        setContentView(R.layout.activity_player)
        medium = resources.getFont(R.font.literata_medium)
        reading = findViewById(R.id.reading)
        seek = findViewById(R.id.seek)

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnMore).setOnClickListener {
            book?.let { b -> bookSheet(this, b, onDeleted = { finish() }) { shownKey = ""; render() } }
        }
        findViewById<View>(R.id.btnPlay).setOnClickListener { toggle() }
        findViewById<View>(R.id.btnRew).setOnClickListener { Player.step(this, PlayerService.REW) }
        findViewById<View>(R.id.btnFwd).setOnClickListener { Player.step(this, PlayerService.FWD) }
        findViewById<View>(R.id.btnPrevCh).setOnClickListener { Player.step(this, PlayerService.PREV) }
        findViewById<View>(R.id.btnNextCh).setOnClickListener { Player.step(this, PlayerService.NEXT) }
        findViewById<View>(R.id.status).setOnClickListener { voiceSheet() }
        findViewById<View>(R.id.audioRow).setOnClickListener { audioSheet() }

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) showSentence(progress)
            }

            override fun onStartTrackingTouch(s: SeekBar?) {
                seeking = true
            }

            override fun onStopTrackingTouch(s: SeekBar?) {
                seeking = false
                book?.let { Player.goTo(this@PlayerActivity, it.chapter, seek.progress) }
            }
        })

        val chips = findViewById<LinearLayout>(R.id.chips)
        addChip(chips, "speed", R.string.speed) { speedSheet() }
        addChip(chips, "voice", R.string.voice) { voiceSheet() }
        addChip(chips, "timer", R.string.timer) { timerSheet() }
        addChip(chips, "chapters", R.string.chapters) { chaptersSheet() }

        reading.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) fitReading()
        }
        if (savedInstanceState == null && intent.getBooleanExtra("play", false)) toggle()
    }

    /** Opened from the notification there is no library screen underneath, so go there. */
    override fun finish() {
        if (isTaskRoot) {
            try {
                startActivity(Intent(this, MainActivity::class.java))
            } catch (_: Exception) {
            }
        }
        super.finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val id = intent.getStringExtra("id") ?: return
        if (id != bookId && Player.open(this, id) != null) {
            bookId = id
            shownKey = ""
            render()
        }
    }

    override fun onStart() {
        super.onStart()
        if (!::reading.isInitialized) return
        if (Player.book?.id != bookId && Player.open(this, bookId) == null) {
            finish()
            return
        }
        Player.listeners.add(refresh)
        Exporter.listeners.add(refresh)
        audioCount = Store.audio(this, bookId).size
        shownKey = ""
        render()
        ticker.postDelayed(tick, 20000)
    }

    override fun onStop() {
        Player.listeners.remove(refresh)
        Exporter.listeners.remove(refresh)
        ticker.removeCallbacksAndMessages(null)
        super.onStop()
    }

    private val tick = object : Runnable {
        override fun run() {
            renderChips()
            ticker.postDelayed(this, 20000)
        }
    }

    private fun addChip(parent: LinearLayout, key: String, label: Int, onClick: () -> Unit) {
        val chip = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_chip)
            setPadding(dp(4), dp(9), dp(4), dp(9))
            setOnClickListener { onClick() }
        }
        val value = TextView(this).apply {
            setTextColor(getColor(R.color.ink))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = resources.getFont(R.font.golos_bold)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }
        val name = TextView(this).apply {
            setText(label)
            setTextColor(getColor(R.color.mute))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            gravity = Gravity.CENTER
        }
        chip.addView(value)
        chip.addView(name)
        chipValues[key] = value
        parent.addView(chip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(4)
            marginEnd = dp(4)
        })
    }

    private fun toggle() {
        if (Build.VERSION.SDK_INT >= 33 && !Prefs.askedNotifications(this) &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            Prefs.setAskedNotifications(this)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
        }
        PlayerService.send(this, PlayerService.TOGGLE)
    }

    // ---------- drawing the screen ----------

    private fun render() {
        val b = book ?: return
        findViewById<CoverView>(R.id.cover).setBook(b.title, b.author)
        findViewById<TextView>(R.id.title).text = b.title
        val author = findViewById<TextView>(R.id.author)
        author.text = b.author
        author.visibility = if (b.author.isBlank()) View.GONE else View.VISIBLE
        findViewById<TextView>(R.id.chapter).text = chapterName(this, b, b.chapter)

        val play = findViewById<ImageView>(R.id.btnPlay)
        val active = Player.playing || Player.status == Player.Status.LOADING
        play.setImageResource(if (active) R.drawable.ic_pause else R.drawable.ic_play)
        play.contentDescription = getString(if (active) R.string.pause else R.string.play)

        val status = findViewById<TextView>(R.id.status)
        val message = when {
            Player.status == Player.Status.LOADING -> getString(R.string.voice_loading)
            Player.status == Player.Status.NO_VOICE ->
                getString(R.string.voice_none, Lang.name(b.lang)) + "\n" + getString(R.string.voice_none_help)
            Player.status == Player.Status.ERROR -> getString(R.string.voice_error)
            Player.translit -> getString(R.string.voice_tk_short)
            else -> null
        }
        status.visibility = if (message == null) View.GONE else View.VISIBLE
        if (message != null) status.text = message

        val count = Player.sentences.size
        seek.max = maxOf(0, count - 1)
        if (!seeking) {
            seek.progress = b.sentence.coerceIn(0, seek.max)
            showSentence(b.sentence)
        }
        findViewById<TextView>(R.id.percent).text = "${(b.progress() * 100).toInt()}%"
        val left = b.totalChars - b.charsDone()
        val minutes = (left / (850f * Prefs.rate(this))).toInt()
        findViewById<TextView>(R.id.timeLeft).text = when {
            b.finished -> getString(R.string.finished)
            minutes >= 60 -> getString(R.string.time_left_h, minutes / 60, minutes % 60)
            else -> getString(R.string.time_left_min, maxOf(1, minutes))
        }
        renderChips()
        renderAudioRow(b)
    }

    private fun renderChips() {
        val b = book ?: return
        chipValues["speed"]?.text = rateLabel(Prefs.rate(this))
        chipValues["voice"]?.text = Lang.name(b.lang)
        chipValues["timer"]?.text = when {
            Player.sleepChapterEnd -> getString(R.string.timer_chapter_short)
            Player.sleepAt > System.currentTimeMillis() ->
                getString(R.string.timer_min, ((Player.sleepAt - System.currentTimeMillis() + 59_000) / 60_000).toInt())
            else -> getString(R.string.timer_off)
        }
        chipValues["chapters"]?.text = getString(R.string.chapter_of, b.chapter + 1, b.chapters.size)
    }

    private fun rateLabel(r: Float): String {
        val s = String.format(Locale.ROOT, "%.2f", r).trimEnd('0').trimEnd('.')
        return "$s×"
    }

    private fun renderAudioRow(b: Book) {
        val text = findViewById<TextView>(R.id.audioText)
        val icon = findViewById<ImageView>(R.id.audioIcon)
        val exporting = Exporter.running && Exporter.bookId == b.id
        if (exporting) {
            text.text = getString(R.string.saving_audio, maxOf(1, Exporter.chapter), Exporter.total)
            icon.setImageResource(R.drawable.ic_download)
        } else {
            if (Exporter.bookId == b.id) audioCount = Store.audio(this, b.id).size
            if (audioCount > 0) {
                text.text = "${getString(R.string.audio_title)} ${getString(R.string.chapter_of, audioCount, b.chapters.size)}"
                icon.setImageResource(R.drawable.ic_check)
            } else {
                text.text = getString(R.string.save_audio)
                icon.setImageResource(R.drawable.ic_download)
            }
        }
    }

    /** Shows the sentence being read, marked, with a little of what comes before and after. */
    private fun showSentence(index: Int) {
        val b = book ?: return
        val list = Player.sentences
        val key = "${b.chapter}:$index:${list.size}"
        if (key == shownKey) return
        shownKey = key
        val sb = SpannableStringBuilder()
        if (list.isEmpty() || b.finished && !seeking) {
            reading.text = if (b.finished) getString(R.string.finished) else ""
            return
        }
        val i = index.coerceIn(0, list.size - 1)
        if (i > 0) {
            var prev = list[i - 1]
            if (prev.length > 110) {
                val cut = prev.indexOf(' ', prev.length - 110)
                prev = "…" + prev.substring(if (cut > 0) cut else prev.length - 110).trimStart()
            }
            sb.append(prev).append(' ')
        }
        val start = sb.length
        sb.append(list[i])
        val end = sb.length
        var n = i + 1
        while (n < list.size && sb.length - end < 700) {
            sb.append(' ').append(list[n])
            n++
        }
        sb.setSpan(ForegroundColorSpan(getColor(R.color.ink)), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(BackgroundColorSpan(getColor(R.color.mark)), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(TypefaceSpan(medium), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        reading.text = sb
    }

    private fun fitReading() {
        val lh = reading.lineHeight
        if (lh > 0 && reading.height > 0) {
            val lines = maxOf(1, reading.height / lh)
            if (reading.maxLines != lines) reading.maxLines = lines
        }
    }

    // ---------- sheets ----------

    private fun speedSheet() {
        val cur = Prefs.rate(this)
        val s = Sheet(this).title(getString(R.string.speed_title))
        for (r in floatArrayOf(0.7f, 0.85f, 1f, 1.15f, 1.3f, 1.5f, 1.75f, 2f, 2.5f)) {
            s.row(rateLabel(r), selected = Math.abs(cur - r) < 0.01f) { Player.setRate(this, r) }
        }
        s.show()
    }

    private fun timerSheet() {
        val s = Sheet(this).title(getString(R.string.sleep_title))
        val on = Player.sleepChapterEnd || Player.sleepAt > System.currentTimeMillis()
        s.row(getString(R.string.timer_off), selected = !on) { Player.setSleep(0, false) }
        for (m in intArrayOf(10, 20, 30, 45, 60, 90)) s.row(getString(R.string.timer_min, m)) { Player.setSleep(m, false) }
        s.row(getString(R.string.timer_end_chapter), selected = Player.sleepChapterEnd) { Player.setSleep(0, true) }
        s.show()
    }

    private fun chaptersSheet() {
        val b = book ?: return
        val s = Sheet(this).title(getString(R.string.chapters))
        var selectedRow: View? = null
        for (i in b.chapters.indices) {
            s.row(chapterName(this, b, i), selected = i == b.chapter) { Player.goTo(this, i, 0) }
            if (i == b.chapter) selectedRow = s.content.getChildAt(s.content.childCount - 1)
        }
        s.show()
        selectedRow?.let { row ->
            row.post { (s.content.parent as? android.widget.ScrollView)?.scrollTo(0, maxOf(0, row.top - dp(120))) }
        }
    }

    private fun voiceSheet() {
        val b = book ?: return
        val lang = b.lang
        val loading = Sheet(this).title(getString(R.string.voice_title, Lang.name(lang))).note(getString(R.string.voice_loading)).show()
        Voices.listAll(applicationContext, lang) { options ->
            loading.dismiss()
            if (isFinishing || isDestroyed) return@listAll
            val pref = Prefs.voice(this, lang)
            val s = Sheet(this).title(getString(R.string.voice_title, Lang.name(lang)))
            if (options.isNotEmpty() && Player.translit && lang == "tk") s.note(getString(R.string.voice_tk_fallback))
            if (options.isEmpty()) {
                s.note(getString(R.string.voice_none, Lang.name(lang)) + "\n" + getString(if (lang == "tk") R.string.voice_tk_fallback else R.string.voice_none_help))
            } else {
                s.row(getString(R.string.voice_auto), selected = pref == null) { pickVoice(lang, null) }
                val manyEngines = options.map { it.engine }.distinct().size > 1
                options.forEachIndexed { i, o ->
                    val place = o.voice.locale.getDisplayCountry(resources.configuration.locales[0])
                    val label = getString(R.string.voice_n, i + 1) + if (place.isNotBlank()) " ($place)" else ""
                    val parts = ArrayList<String>()
                    if (manyEngines) parts.add(o.engineLabel)
                    parts.add(getString(if (o.voice.isNetworkConnectionRequired) R.string.voice_online else R.string.voice_offline))
                    s.row(label, parts.joinToString(", "), selected = pref == o.key) { pickVoice(lang, o.key) }
                }
            }
            if (lang == "tk" && (options.isEmpty() || Player.translit)) {
                s.row(getString(R.string.voice_get_tk), getString(R.string.voice_get_tk_sub)) { openRhVoice() }
            }
            s.row(getString(R.string.book_language), Lang.name(lang)) { bookLanguageSheet(this, b) { shownKey = ""; render() } }
            s.row(getString(R.string.voice_more), getString(R.string.voice_more_sub)) { openTtsSettings() }
            s.show()
        }
    }

    private fun pickVoice(lang: String, key: String?) {
        Prefs.setVoice(this, lang, key)
        Player.voiceChanged()
        if (!Player.playing) PlayerService.send(this, PlayerService.PLAY)
    }

    private fun openRhVoice() {
        val pkg = "com.github.olga_yakovleva.rhvoice.android"
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://f-droid.org/packages/$pkg/")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {
            }
        }
    }

    private fun openTtsSettings() {
        try {
            startActivity(Intent("com.android.settings.TTS_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            try {
                startActivity(Intent(android.provider.Settings.ACTION_SETTINGS))
            } catch (_: Exception) {
            }
        }
    }

    private fun audioSheet() {
        val b = book ?: return
        val s = Sheet(this).title(getString(R.string.audio_title))
        if (Exporter.running) {
            if (Exporter.bookId == b.id) {
                s.note(getString(R.string.saving_audio, maxOf(1, Exporter.chapter), Exporter.total))
                s.row(getString(R.string.stop_saving), danger = true) { ExportService.cancel(this) }
            } else {
                s.note(getString(R.string.channel_export) + "…")
            }
            s.show()
            return
        }
        val saved = Exporter.existing(this, b.id)
        audioCount = saved.size
        val folder = Exporter.folder(b)
        if (saved.isEmpty()) {
            s.note(getString(R.string.audio_explain))
            s.button(getString(R.string.start_saving)) { startExport(b) }
        } else {
            if (saved.size >= b.chapters.size) {
                s.note(getString(R.string.audio_saved, folder))
            } else {
                s.note(getString(R.string.audio_some, saved.size, b.chapters.size, folder))
                s.row(getString(R.string.start_saving)) { startExport(b) }
            }
            s.row(getString(R.string.share_audio)) { shareAudio(saved) }
            s.row(getString(R.string.delete_audio), danger = true) {
                Exporter.deleteAudio(this, b.id)
                audioCount = 0
                render()
            }
        }
        s.show()
    }

    private fun startExport(b: Book) {
        if (Build.VERSION.SDK_INT >= 33 && !Prefs.askedNotifications(this) &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            Prefs.setAskedNotifications(this)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
        }
        ExportService.start(this, b.id)
    }

    private fun shareAudio(saved: Map<Int, String>) {
        val uris = ArrayList<Uri>(saved.toSortedMap().values.map { Uri.parse(it) })
        if (uris.isEmpty()) return
        val i = Intent(Intent.ACTION_SEND_MULTIPLE).setType("audio/*")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(Intent.createChooser(i, getString(R.string.share_audio)))
        } catch (e: Exception) {
            Toast.makeText(this, R.string.export_failed, Toast.LENGTH_LONG).show()
        }
    }
}
