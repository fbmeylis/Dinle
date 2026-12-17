package com.fbmeylis.dinle

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast

class MainActivity : BaseActivity() {
    private val refresh: () -> Unit = { renderCard() }
    private var books: List<Book> = emptyList()
    private var importing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        findViewById<View>(R.id.fab).setOnClickListener { pick() }
        findViewById<View>(R.id.btnLang).setOnClickListener { languageSheet() }
        if (savedInstanceState == null) handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        intent ?: return
        val uri: Uri? = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> @Suppress("DEPRECATION") (intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)
            else -> null
        }
        if (uri != null) import(uri)
    }

    override fun onStart() {
        super.onStart()
        Player.listeners.add(refresh)
        render()
    }

    override fun onStop() {
        Player.listeners.remove(refresh)
        super.onStop()
    }

    private fun pick() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(i, 1)
        } catch (e: Exception) {
            Toast.makeText(this, R.string.import_failed, Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1 && resultCode == Activity.RESULT_OK) data?.data?.let { import(it) }
    }

    private fun import(uri: Uri) {
        if (importing) return
        importing = true
        val sheet = Sheet(this).title(getString(R.string.reading_book))
        val bar = ProgressBar(this).apply { isIndeterminate = true }
        sheet.content.addView(bar, LinearLayout.LayoutParams(dp(40), dp(40)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(8)
            bottomMargin = dp(20)
        })
        sheet.show(cancelable = false)
        val app = applicationContext
        Thread {
            var book: Book? = null
            var error = 0
            try {
                book = Importer.import(app, uri)
            } catch (e: ImportException) {
                error = e.messageRes
            } catch (e: Throwable) {
                error = R.string.import_failed
            }
            runOnUiThread {
                importing = false
                sheet.dismiss()
                val b = book
                if (b != null) {
                    render()
                    openBook(b.id)
                } else if (!isFinishing && !isDestroyed) {
                    Sheet(this).title(getString(R.string.import_failed)).note(getString(error)).show()
                }
            }
        }.start()
    }

    private fun openBook(id: String, play: Boolean = false) {
        startActivity(Intent(this, PlayerActivity::class.java).putExtra("id", id).putExtra("play", play))
    }

    private fun render() {
        books = Store.list(this)
        val grid = findViewById<LinearLayout>(R.id.grid)
        val empty = findViewById<View>(R.id.empty)
        val label = findViewById<View>(R.id.libraryLabel)
        grid.removeAllViews()
        empty.visibility = if (books.isEmpty()) View.VISIBLE else View.GONE
        label.visibility = if (books.isEmpty()) View.GONE else View.VISIBLE
        renderCard()

        renderGrid(grid)
    }

    private fun renderCard() {
        val card = findViewById<View>(R.id.continueCard)
        // "pick up where you stopped" card: the book being played, else the last one listened to
        val current = Player.book?.let { pb -> books.firstOrNull { it.id == pb.id }?.let { pb } }
            ?: books.filter { it.lastPlayed > 0 && !it.finished }.maxByOrNull { it.lastPlayed }
        if (current == null) {
            card.visibility = View.GONE
        } else {
            card.visibility = View.VISIBLE
            findViewById<CoverView>(R.id.continueCover).setBook(current.title, current.author)
            findViewById<TextView>(R.id.continueTitle).text = current.title
            findViewById<TextView>(R.id.continueMeta).text = chapterName(this, current, current.chapter)
            findViewById<BarView>(R.id.continueBar).fraction = current.progress()
            val playing = Player.playing && Player.book?.id == current.id
            val play = findViewById<ImageView>(R.id.continuePlay)
            play.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
            play.contentDescription = getString(if (playing) R.string.pause else R.string.play)
            play.setOnClickListener {
                Player.open(this, current.id)
                PlayerService.send(this, PlayerService.TOGGLE)
            }
            card.setOnClickListener { openBook(current.id) }
        }

    }

    private fun renderGrid(grid: LinearLayout) {
        var row: LinearLayout? = null
        books.forEachIndexed { i, b ->
            if (i % 2 == 0) {
                row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                grid.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(20)
                })
            }
            val cell = bookCell(b)
            row?.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (i % 2 == 0) marginEnd = dp(8) else marginStart = dp(8)
            })
        }
        if (books.size % 2 == 1) {
            row?.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = dp(8) })
        }
    }

    private fun bookCell(b: Book): View {
        val cell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val cover = CoverView(this).apply {
            keepRatio = true
            setBook(b.title, b.author)
        }
        cell.addView(cover, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val title = TextView(this).apply {
            text = b.title
            setTextColor(getColor(R.color.ink))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = resources.getFont(R.font.literata_bold)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(10), 0, 0)
        }
        cell.addView(title)
        val state = when {
            b.finished -> getString(R.string.finished)
            b.started -> "${(b.progress() * 100).toInt()}%"
            else -> getString(R.string.new_book)
        }
        val meta = TextView(this).apply {
            text = "${Lang.name(b.lang)}, $state"
            setTextColor(getColor(R.color.mute))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            maxLines = 1
            setPadding(0, dp(2), 0, 0)
        }
        cell.addView(meta)
        cell.setOnClickListener { openBook(b.id) }
        cell.setOnLongClickListener {
            bookSheet(this, b) { render() }
            true
        }
        return cell
    }

    private fun languageSheet() {
        val cur = Prefs.uiLang(this)
        val s = Sheet(this).title(getString(R.string.app_language))
        s.row(getString(R.string.system_default), selected = cur.isEmpty()) { setLanguage("") }
        for (code in Lang.CODES) s.row(Lang.name(code), selected = cur == code) { setLanguage(code) }
        s.show()
    }

    private fun setLanguage(code: String) {
        Prefs.setUiLang(this, code)
        App.createChannels(applicationContext)
        recreate()
    }
}

fun chapterName(c: Context, b: Book, index: Int): String {
    val t = b.chapters.getOrNull(index)?.title ?: ""
    return t.ifBlank { c.getString(R.string.part_n, index + 1) }
}

/** Rename, language and delete options for a book; used from the library and the player. */
fun bookSheet(act: Activity, b: Book, onDeleted: (() -> Unit)? = null, onChanged: () -> Unit) {
    Sheet(act).title(b.title)
        .row(act.getString(R.string.rename)) { renameSheet(act, b, onChanged) }
        .row(act.getString(R.string.book_language), Lang.name(b.lang)) { bookLanguageSheet(act, b, onChanged) }
        .row(act.getString(R.string.delete_book), danger = true) {
            Sheet(act).title(act.getString(R.string.delete_confirm, b.title))
                .row(act.getString(R.string.delete), danger = true) {
                    Player.close(act, b.id)
                    Exporter.deleteAudio(act, b.id)
                    Store.delete(act, b.id)
                    (onDeleted ?: onChanged)()
                }
                .row(act.getString(R.string.cancel)) {}
                .show()
        }
        .show()
}

fun bookLanguageSheet(act: Activity, b: Book, onChanged: () -> Unit) {
    val s = Sheet(act).title(act.getString(R.string.book_language))
    for (code in Lang.CODES) s.row(Lang.name(code), selected = b.lang == code) {
        if (b.lang != code) {
            b.lang = code
            Store.saveMeta(act, b)
            Player.book?.let { pb ->
                if (pb.id == b.id) {
                    pb.lang = code
                    Player.voiceChanged()
                }
            }
            onChanged()
        }
    }
    s.show()
}

private fun renameSheet(act: Activity, b: Book, onChanged: () -> Unit) {
    fun field(value: String, hint: Int): EditText = EditText(act).apply {
        setText(value)
        setHint(hint)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        setSingleLine(true)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setTextColor(act.getColor(R.color.ink))
        setHintTextColor(act.getColor(R.color.mute))
        setBackgroundResource(R.drawable.bg_field)
        setPadding(act.dp(14), act.dp(12), act.dp(14), act.dp(12))
    }
    val title = field(b.title, R.string.title_hint)
    val author = field(b.author, R.string.author_hint)
    val s = Sheet(act).title(act.getString(R.string.rename)).view(title).view(author)
    s.button(act.getString(R.string.save)) {
        val t = title.text.toString().trim()
        if (t.isNotEmpty()) {
            b.title = t
            b.author = author.text.toString().trim()
            Store.saveMeta(act, b)
            Player.book?.let { pb ->
                if (pb.id == b.id && pb !== b) {
                    pb.title = b.title
                    pb.author = b.author
                }
            }
            onChanged()
        }
    }
    s.show()
    s.dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
}
