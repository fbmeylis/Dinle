package com.fbmeylis.dinle

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class ChapterInfo(val title: String, val sentences: Int, val chars: Int)

class Book(
    val id: String,
    var title: String,
    var author: String,
    var lang: String,
    val chapters: List<ChapterInfo>,
    val addedAt: Long,
    var chapter: Int = 0,
    var sentence: Int = 0,
    var lastPlayed: Long = 0
) {
    val totalChars: Int get() = chapters.sumOf { it.chars }.coerceAtLeast(1)

    val finished: Boolean
        get() = chapters.isNotEmpty() && chapter >= chapters.size - 1 && sentence >= chapters.last().sentences

    val started: Boolean get() = lastPlayed > 0 || chapter > 0 || sentence > 0

    /** Characters already read, estimated from the sentence position. */
    fun charsDone(): Int {
        var done = 0
        for (i in 0 until chapter.coerceAtMost(chapters.size)) done += chapters[i].chars
        val cur = chapters.getOrNull(chapter) ?: return done
        if (cur.sentences > 0) done += (cur.chars.toLong() * sentence.coerceIn(0, cur.sentences) / cur.sentences).toInt()
        return done
    }

    fun progress(): Float = if (finished) 1f else (charsDone().toFloat() / totalChars).coerceIn(0f, 1f)

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("title", title); put("author", author); put("lang", lang); put("addedAt", addedAt)
        put("chapters", JSONArray().also { arr ->
            chapters.forEach { arr.put(JSONObject().put("t", it.title).put("s", it.sentences).put("c", it.chars)) }
        })
    }

    companion object {
        fun fromJson(o: JSONObject): Book {
            val arr = o.getJSONArray("chapters")
            val list = ArrayList<ChapterInfo>(arr.length())
            for (i in 0 until arr.length()) {
                val c = arr.getJSONObject(i)
                list.add(ChapterInfo(c.optString("t"), c.optInt("s"), c.optInt("c")))
            }
            return Book(o.getString("id"), o.optString("title"), o.optString("author"), o.optString("lang", "en"), list, o.optLong("addedAt"))
        }
    }
}

/** The library on disk: one folder per book with its text, reading position and saved audio list. */
object Store {
    private fun root(c: Context) = File(c.filesDir, "books")
    fun dir(c: Context, id: String) = File(root(c), id)

    fun list(c: Context): List<Book> {
        val dirs = root(c).listFiles() ?: return emptyList()
        return dirs.mapNotNull { load(c, it.name) }
            .sortedByDescending { maxOf(it.lastPlayed, it.addedAt) }
    }

    fun load(c: Context, id: String): Book? {
        return try {
            val d = dir(c, id)
            val b = Book.fromJson(JSONObject(File(d, "meta.json").readText()))
            val pos = File(d, "pos")
            if (pos.exists()) {
                val p = pos.readText().trim().split(",")
                b.chapter = p.getOrNull(0)?.toIntOrNull() ?: 0
                b.sentence = p.getOrNull(1)?.toIntOrNull() ?: 0
                b.lastPlayed = p.getOrNull(2)?.toLongOrNull() ?: 0
            }
            if (b.chapters.isEmpty()) return null
            b.chapter = b.chapter.coerceIn(0, b.chapters.size - 1)
            b
        } catch (e: Exception) {
            null
        }
    }

    private fun writeAtomic(f: File, text: String) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) {
            f.writeText(text)
            tmp.delete()
        }
    }

    fun saveMeta(c: Context, b: Book) {
        val d = dir(c, b.id)
        d.mkdirs()
        writeAtomic(File(d, "meta.json"), b.toJson().toString())
    }

    fun savePos(c: Context, b: Book) {
        try {
            writeAtomic(File(dir(c, b.id), "pos"), "${b.chapter},${b.sentence},${b.lastPlayed}")
        } catch (_: Exception) {
        }
    }

    fun writeChapter(c: Context, id: String, index: Int, sentences: List<String>) {
        val d = dir(c, id)
        d.mkdirs()
        File(d, "c$index.txt").writeText(sentences.joinToString("\n"))
    }

    fun sentences(c: Context, id: String, chapter: Int): List<String> = try {
        File(dir(c, id), "c$chapter.txt").readLines().filter { it.isNotBlank() }
    } catch (e: Exception) {
        emptyList()
    }

    fun delete(c: Context, id: String) {
        dir(c, id).deleteRecursively()
    }

    /** Saved audio files of a book: chapter index to content URI. */
    @Synchronized
    fun audio(c: Context, id: String): Map<Int, String> = try {
        val o = JSONObject(File(dir(c, id), "audio.json").readText())
        val m = HashMap<Int, String>()
        o.keys().forEach { k -> k.toIntOrNull()?.let { m[it] = o.getString(k) } }
        m
    } catch (e: Exception) {
        emptyMap()
    }

    @Synchronized
    fun setAudio(c: Context, id: String, map: Map<Int, String>) {
        try {
            val o = JSONObject()
            map.forEach { (k, v) -> o.put(k.toString(), v) }
            writeAtomic(File(dir(c, id), "audio.json"), o.toString())
        } catch (_: Exception) {
        }
    }
}
