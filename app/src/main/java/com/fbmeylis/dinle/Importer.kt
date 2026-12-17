package com.fbmeylis.dinle

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.text.Html
import android.util.Xml
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.InputStream
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipFile

class ImportException(val messageRes: Int) : Exception()

/** Turns a PDF, EPUB, FB2, DOCX, HTML or text file into a book in the library. */
object Importer {
    private class Raw(val title: String, val text: String)
    private class Parsed(val title: String, val author: String, val chapters: List<Raw>)

    fun import(ctx: Context, uri: Uri): Book {
        val name = displayName(ctx, uri)
        val tmp = File(ctx.cacheDir, "import-${System.nanoTime()}.bin")
        try {
            val input = try {
                ctx.contentResolver.openInputStream(uri)
            } catch (e: Exception) {
                null
            } ?: throw ImportException(R.string.import_failed)
            input.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
            if (tmp.length() == 0L) throw ImportException(R.string.import_failed)
            val parsed = try {
                parse(ctx, name, tmp)
            } catch (e: ImportException) {
                throw e
            } catch (e: Exception) {
                throw ImportException(R.string.import_failed)
            }
            return finish(ctx, parsed, name)
        } finally {
            tmp.delete()
        }
    }

    private fun displayName(ctx: Context, uri: Uri): String {
        try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.let { if (it.isNotBlank()) return it }
            }
        } catch (_: Exception) {
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "book"
    }

    private fun parse(ctx: Context, name: String, f: File): Parsed {
        val ext = name.substringAfterLast('.', "").lowercase()
        val head = ByteArray(4096)
        val n = f.inputStream().use { it.read(head) }.coerceAtLeast(0)
        val headText = String(head, 0, n, Charsets.ISO_8859_1)
        if (headText.startsWith("%PDF")) return pdf(ctx, f)
        if (headText.startsWith("PK")) {
            ZipFile(f).use { zip ->
                if (zip.getEntry("word/document.xml") != null) return docx(zip)
                if (zip.getEntry("META-INF/container.xml") != null) return epub(zip)
                val fb = zip.entries().asSequence().firstOrNull { it.name.lowercase().endsWith(".fb2") }
                if (fb != null) return zip.getInputStream(fb).use { fb2(it) }
            }
            throw ImportException(R.string.import_unsupported)
        }
        if (ext == "fb2" || headText.contains("<FictionBook")) return f.inputStream().use { fb2(it) }
        if (headText.startsWith("{\\rtf")) throw ImportException(R.string.import_unsupported)
        val utf16 = n >= 2 && ((head[0] == 0xFF.toByte() && head[1] == 0xFE.toByte()) || (head[0] == 0xFE.toByte() && head[1] == 0xFF.toByte()))
        if (!utf16) {
            for (i in 0 until n) if (head[i] == 0.toByte()) throw ImportException(R.string.import_unsupported)
        }
        val text = decode(f.readBytes())
        if (ext == "html" || ext == "htm" || ext == "xhtml" || headText.trimStart().startsWith("<!DOCTYPE html", true) || headText.trimStart().startsWith("<html", true)) {
            val (_, body) = htmlToText(text)
            return Parsed("", "", splitByHeadings(body))
        }
        return Parsed("", "", splitByHeadings(if (hardWrapped(text)) unwrap(text) else text))
    }

    /** True for text files whose paragraphs are broken into short lines of similar length. */
    private fun hardWrapped(text: String): Boolean {
        var lines = 0
        var typical = 0
        var longest = 0
        var start = 0
        val limit = minOf(text.length, 200_000)
        while (start < limit) {
            var end = text.indexOf('\n', start)
            if (end < 0 || end > limit) end = limit
            val len = text.substring(start, end).trim().length
            if (len > 0) {
                lines++
                if (len in 35..100) typical++
                if (len > longest) longest = len
            }
            start = end + 1
        }
        return lines > 20 && longest < 140 && typical * 10 >= lines * 6
    }

    // ---------- plain text ----------

    private fun decode(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte())
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        try {
            return Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
        }
        // Old single-byte files: Russian text is mostly high bytes, Turkish text only a few.
        var high = 0
        var ascii = 0
        val limit = minOf(bytes.size, 200_000)
        for (i in 0 until limit) {
            val v = bytes[i].toInt() and 0xFF
            if (v >= 0xC0) high++ else if ((v in 0x41..0x5A) || (v in 0x61..0x7A)) ascii++
        }
        val cs = if (high > ascii) "windows-1251" else "windows-1254"
        return try {
            String(bytes, Charset.forName(cs))
        } catch (e: Exception) {
            String(bytes, Charsets.ISO_8859_1)
        }
    }

    private val HEAD_A = Regex(
        "^(chapter|part|book|глава|часть|книга|bölüm|kısım|kisim|bap|bölek)\\s+([0-9]{1,3}|[IVXLCDM]{1,7})\\b.{0,60}$",
        RegexOption.IGNORE_CASE
    )
    private val HEAD_B = Regex(
        "^([0-9]{1,3}\\.?|[IVXLCDM]{1,7}\\.?|\\p{L}{3,14})\\s+(bölüm|kısım|bap|bölek|глава|часть)\\.?$",
        RegexOption.IGNORE_CASE
    )

    private fun isHeading(line: String): Boolean =
        line.length in 3..70 && (HEAD_A.matches(line) || HEAD_B.matches(line))

    private fun splitByHeadings(text: String): List<Raw> {
        val out = ArrayList<Raw>()
        var title = ""
        val sb = StringBuilder()
        var found = 0
        for (line in text.split('\n')) {
            val t = line.trim()
            if (isHeading(t)) {
                if (sb.isNotBlank()) out.add(Raw(title, sb.toString()))
                sb.setLength(0)
                title = t
                found++
                sb.append(t).append('\n')
            } else {
                sb.append(line).append('\n')
            }
        }
        if (sb.isNotBlank()) out.add(Raw(title, sb.toString()))
        return if (found < 2) listOf(Raw("", text)) else out
    }

    // ---------- PDF ----------

    private val PAGE_NUMBER = Regex("^[-–— ]*\\d{1,4}[-–— ]*$")

    private fun pdf(ctx: Context, f: File): Parsed {
        PDFBoxResourceLoader.init(ctx.applicationContext)
        val sb = StringBuilder()
        var title = ""
        var author = ""
        PDDocument.load(f, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
            val stripper = PDFTextStripper()
            val pages = doc.numberOfPages
            var p = 1
            while (p <= pages) {
                stripper.startPage = p
                stripper.endPage = minOf(pages, p + 9)
                sb.append(stripper.getText(doc)).append('\n')
                p += 10
            }
            try {
                title = doc.documentInformation?.title?.trim() ?: ""
                author = doc.documentInformation?.author?.trim() ?: ""
            } catch (_: Exception) {
            }
        }
        if (sb.count { it.isLetter() } < 40) throw ImportException(R.string.import_no_text)
        if (title.length < 3 || title.contains("untitled", true) || title.contains("Microsoft Word", true)) title = ""
        return Parsed(title, author, splitByHeadings(unwrap(sb.toString())))
    }

    /** PDF text comes one printed line at a time; this joins the lines back into running text. */
    private fun unwrap(text: String): String {
        val out = StringBuilder(text.length)
        for (line in text.split('\n')) {
            val t = line.trim()
            if (t.isEmpty()) {
                if (out.isNotEmpty() && out[out.length - 1] != '\n') out.append('\n')
                continue
            }
            if (PAGE_NUMBER.matches(t)) continue
            if (isHeading(t)) {
                if (out.isNotEmpty() && out[out.length - 1] != '\n') out.append('\n')
                out.append(t).append('\n')
                continue
            }
            if (out.isNotEmpty() && out[out.length - 1] != '\n') {
                val last = out[out.length - 1]
                if ((last == '-' || last == '\u2010') && out.length > 1 && out[out.length - 2].isLetter() && t[0].isLowerCase()) {
                    out.setLength(out.length - 1)
                } else {
                    out.append(' ')
                }
            }
            out.append(t)
        }
        return out.toString()
    }

    // ---------- EPUB ----------

    private val STRIP_BLOCKS = Regex("(?is)<(head|script|style)\\b[^>]*>.*?</\\1>")
    private val FIRST_HEADING = Regex("(?is)<h[1-3]\\b[^>]*>(.*?)</h[1-3]>")

    private fun htmlToText(html: String): Pair<String, String> {
        val body = STRIP_BLOCKS.replace(html, "")
        val heading = FIRST_HEADING.find(body)?.groupValues?.get(1)?.let {
            Html.fromHtml(it, Html.FROM_HTML_MODE_LEGACY).toString().replace('\n', ' ').trim()
        } ?: ""
        val text = Html.fromHtml(body, Html.FROM_HTML_MODE_LEGACY).toString()
        return Pair(if (heading.length <= 120) heading else "", text)
    }

    private fun attr(xp: XmlPullParser, name: String): String? {
        for (i in 0 until xp.attributeCount) {
            if (xp.getAttributeName(i).substringAfter(':') == name) return xp.getAttributeValue(i)
        }
        return null
    }

    private fun local(xp: XmlPullParser): String = (xp.name ?: "").substringAfter(':')

    private fun resolve(base: String, href: String): String {
        val parts = ArrayList<String>()
        val full = if (base.isEmpty() || href.startsWith("/")) href.trimStart('/') else "$base/$href"
        for (p in full.split('/')) {
            when (p) {
                "", "." -> {}
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                else -> parts.add(p)
            }
        }
        return parts.joinToString("/")
    }

    private fun epub(zip: ZipFile): Parsed {
        val container = zip.getEntry("META-INF/container.xml") ?: throw ImportException(R.string.import_failed)
        val containerXml = zip.getInputStream(container).use { String(it.readBytes(), Charsets.UTF_8) }
        val opfPath = Regex("full-path\\s*=\\s*[\"']([^\"']+)[\"']").find(containerXml)?.groupValues?.get(1)
            ?: throw ImportException(R.string.import_failed)
        val opf = zip.getEntry(opfPath) ?: throw ImportException(R.string.import_failed)
        val base = opfPath.substringBeforeLast('/', "")
        var title = ""
        var author = ""
        val manifest = HashMap<String, String>()
        val spine = ArrayList<String>()
        zip.getInputStream(opf).use { ins ->
            val xp = Xml.newPullParser()
            xp.setInput(ins, null)
            var ev = xp.eventType
            while (ev != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG) {
                    when (local(xp)) {
                        "title" -> if (title.isEmpty()) title = try { xp.nextText().trim() } catch (e: Exception) { "" }
                        "creator" -> if (author.isEmpty()) author = try { xp.nextText().trim() } catch (e: Exception) { "" }
                        "item" -> {
                            val id = attr(xp, "id")
                            val href = attr(xp, "href")
                            if (id != null && href != null) manifest[id] = href
                        }
                        "itemref" -> attr(xp, "idref")?.let { spine.add(it) }
                    }
                }
                ev = xp.next()
            }
        }
        val chapters = ArrayList<Raw>()
        for (idref in spine) {
            val href = manifest[idref] ?: continue
            val clean = href.substringBefore('#')
            val decoded = try {
                URLDecoder.decode(clean.replace("+", "%2B"), "UTF-8")
            } catch (e: Exception) {
                clean
            }
            val entry = zip.getEntry(resolve(base, decoded)) ?: zip.getEntry(resolve(base, clean)) ?: continue
            if (entry.size > 12_000_000) continue
            val html = zip.getInputStream(entry).use { String(it.readBytes(), Charsets.UTF_8) }
            val (heading, text) = htmlToText(html)
            if (text.isBlank()) continue
            chapters.add(Raw(heading, text))
        }
        return Parsed(title, author, chapters)
    }

    // ---------- FB2 ----------

    private fun fb2(ins: InputStream): Parsed {
        val xp = Xml.newPullParser()
        xp.setInput(ins, null)
        val chapters = ArrayList<Raw>()
        var title = ""
        var first = ""
        var last = ""
        var curTitle = ""
        val buf = StringBuilder()
        val titleBuf = StringBuilder()
        var inTitleInfo = false
        var inAuthor = false
        var field = ""
        var bodies = 0
        var skipBody = false
        var inBody = false
        var inTitle = 0
        var inBinary = false

        fun flush() {
            if (buf.isNotBlank()) {
                val text = if (curTitle.isNotBlank()) curTitle + "\n" + buf else buf.toString()
                chapters.add(Raw(curTitle, text))
            }
            buf.setLength(0)
            curTitle = ""
        }

        var ev = xp.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            when (ev) {
                XmlPullParser.START_TAG -> when (val n = local(xp)) {
                    "title-info" -> inTitleInfo = true
                    "author" -> if (inTitleInfo) inAuthor = true
                    "book-title", "first-name", "last-name" -> field = n
                    "body" -> {
                        bodies++
                        inBody = true
                        val nm = attr(xp, "name") ?: ""
                        skipBody = bodies > 1 && (nm == "notes" || nm == "comments" || nm == "footnotes")
                    }
                    "section" -> if (inBody && !skipBody) flush()
                    "title" -> if (inBody && !skipBody) inTitle++
                    "binary" -> inBinary = true
                }
                XmlPullParser.TEXT -> {
                    val t = (xp.text ?: "").replace('\n', ' ').replace('\r', ' ')
                    if (inBinary) {
                        // skip embedded images
                    } else if (inBody) {
                        if (!skipBody) {
                            if (inTitle > 0) titleBuf.append(t) else buf.append(t)
                        }
                    } else if (inTitleInfo) {
                        when (field) {
                            "book-title" -> title += t
                            "first-name" -> if (inAuthor && last.isEmpty()) first += t
                            "last-name" -> if (inAuthor) last += t
                        }
                    }
                }
                XmlPullParser.END_TAG -> when (local(xp)) {
                    "title-info" -> inTitleInfo = false
                    "author" -> inAuthor = false
                    "book-title", "first-name", "last-name" -> field = ""
                    "body" -> { if (!skipBody) flush(); inBody = false }
                    "binary" -> inBinary = false
                    "p", "v", "subtitle", "text-author", "empty-line", "stanza" ->
                        if (inBody && !skipBody) {
                            if (inTitle > 0) titleBuf.append(' ') else buf.append('\n')
                        }
                    "title" -> if (inBody && !skipBody && inTitle > 0) {
                        inTitle--
                        if (inTitle == 0) {
                            curTitle = titleBuf.toString().replace(Regex("\\s+"), " ").trim().take(120)
                            titleBuf.setLength(0)
                        }
                    }
                }
            }
            ev = xp.next()
        }
        flush()
        return Parsed(title.trim(), (first.trim() + " " + last.trim()).trim(), chapters)
    }

    // ---------- DOCX ----------

    private val HEADING_STYLE = Regex("(?i)^(heading|заголовок|başlık|balk|title)\\s*[12]?$")

    private fun docx(zip: ZipFile): Parsed {
        var title = ""
        var author = ""
        zip.getEntry("docProps/core.xml")?.let { e ->
            try {
                val core = zip.getInputStream(e).use { String(it.readBytes(), Charsets.UTF_8) }
                title = Regex("(?s)<dc:title>(.*?)</dc:title>").find(core)?.groupValues?.get(1)?.let { Html.fromHtml(it, Html.FROM_HTML_MODE_LEGACY).toString().trim() } ?: ""
                author = Regex("(?s)<dc:creator>(.*?)</dc:creator>").find(core)?.groupValues?.get(1)?.let { Html.fromHtml(it, Html.FROM_HTML_MODE_LEGACY).toString().trim() } ?: ""
            } catch (_: Exception) {
            }
        }
        val doc = zip.getEntry("word/document.xml") ?: throw ImportException(R.string.import_failed)
        val paras = ArrayList<Pair<Boolean, String>>()
        zip.getInputStream(doc).use { ins ->
            val xp = Xml.newPullParser()
            xp.setInput(ins, null)
            val sb = StringBuilder()
            var heading = false
            var inText = false
            var ev = xp.eventType
            while (ev != XmlPullParser.END_DOCUMENT) {
                when (ev) {
                    XmlPullParser.START_TAG -> when (local(xp)) {
                        "p" -> { sb.setLength(0); heading = false }
                        "pStyle" -> heading = HEADING_STYLE.matches(attr(xp, "val") ?: "")
                        "t" -> inText = true
                        "tab" -> sb.append(' ')
                        "br", "cr" -> sb.append(' ')
                    }
                    XmlPullParser.TEXT -> if (inText) sb.append(xp.text ?: "")
                    XmlPullParser.END_TAG -> when (local(xp)) {
                        "t" -> inText = false
                        "p" -> {
                            val t = sb.toString().trim()
                            if (t.isNotEmpty()) paras.add(Pair(heading && t.length <= 120, t))
                            sb.setLength(0)
                        }
                    }
                }
                ev = xp.next()
            }
        }
        if (title.equals("untitled", true)) title = ""
        if (paras.count { it.first } >= 2) {
            val chapters = ArrayList<Raw>()
            var cur = ""
            val sb = StringBuilder()
            for ((h, t) in paras) {
                if (h) {
                    if (sb.isNotBlank()) chapters.add(Raw(cur, sb.toString()))
                    sb.setLength(0)
                    cur = t
                }
                sb.append(t).append('\n')
            }
            if (sb.isNotBlank()) chapters.add(Raw(cur, sb.toString()))
            return Parsed(title, author, chapters)
        }
        return Parsed(title, author, splitByHeadings(paras.joinToString("\n") { it.second }))
    }

    // ---------- shared ----------

    private fun finish(ctx: Context, parsed: Parsed, fileName: String): Book {
        var list = ArrayList<Pair<String, List<String>>>()
        for (r in parsed.chapters) {
            val s = Lang.sentences(Lang.clean(r.text))
            if (s.isNotEmpty()) list.add(Pair(r.title.replace('\n', ' ').trim().take(120), s))
        }
        if (list.sumOf { c -> c.second.sumOf { it.length } } < 40) throw ImportException(R.string.import_no_text)

        // Fold title pages and other very short pieces into the chapter that follows them.
        val merged = ArrayList<Pair<String, List<String>>>()
        var carryTitle = ""
        var carry: List<String> = emptyList()
        for (c in list) {
            val title = if (carry.isNotEmpty() && carryTitle.isNotEmpty() && c.first.isEmpty()) carryTitle else c.first
            val all = if (carry.isEmpty()) c.second else carry + c.second
            if (all.size < 3 && all.sumOf { it.length } < 200) {
                carry = all
                carryTitle = title
            } else {
                merged.add(Pair(title, all))
                carry = emptyList()
                carryTitle = ""
            }
        }
        if (carry.isNotEmpty()) {
            if (merged.isEmpty()) merged.add(Pair(carryTitle, carry))
            else merged[merged.size - 1] = Pair(merged.last().first, merged.last().second + carry)
        }
        list = merged

        // A book without chapters becomes parts of a comfortable length.
        if (list.size <= 2) {
            val parts = ArrayList<Pair<String, List<String>>>()
            for (c in list) {
                if (c.second.size <= 220) parts.add(c)
                else c.second.chunked(160).forEach { parts.add(Pair("", it)) }
            }
            list = parts
        }

        val sample = StringBuilder()
        loop@ for (c in list) for (s in c.second) {
            sample.append(s).append(' ')
            if (sample.length > 40000) break@loop
        }
        val base = fileName.substringBeforeLast('.', fileName).replace('_', ' ').trim()
        val id = java.lang.Long.toString(System.currentTimeMillis(), 36) + (100..999).random()
        val infos = list.map { c -> ChapterInfo(c.first, c.second.size, c.second.sumOf { it.length }) }
        val book = Book(
            id = id,
            title = parsed.title.replace('\n', ' ').trim().ifBlank { base }.take(160),
            author = parsed.author.replace('\n', ' ').trim().take(120),
            lang = Lang.detect(sample.toString()),
            chapters = infos,
            addedAt = System.currentTimeMillis()
        )
        list.forEachIndexed { i, c -> Store.writeChapter(ctx, id, i, c.second) }
        Store.saveMeta(ctx, book)
        return book
    }
}
