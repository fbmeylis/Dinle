package com.fbmeylis.dinle

import java.util.Locale

/** Language detection for the four supported book languages, and text preparation for speech. */
object Lang {
    val CODES = listOf("tk", "tr", "en", "ru")

    fun name(code: String): String = when (code) {
        "tk" -> "Türkmençe"
        "tr" -> "Türkçe"
        "ru" -> "Русский"
        else -> "English"
    }

    fun locale(code: String): Locale = when (code) {
        "tk" -> Locale("tk", "TM")
        "tr" -> Locale("tr", "TR")
        "ru" -> Locale("ru", "RU")
        else -> Locale("en", "US")
    }

    fun iso3(l: Locale): String = try {
        l.isO3Language.lowercase(Locale.ROOT)
    } catch (e: Exception) {
        l.language.lowercase(Locale.ROOT)
    }

    /** Picks tk, tr, en or ru from the letters the text uses. */
    fun detect(text: String): String {
        val s = if (text.length > 40000) text.substring(0, 40000) else text
        var cyr = 0
        var lat = 0
        var tkCyr = 0
        var tk = 0
        var tr = 0
        for (ch in s) {
            when {
                ch in 'А'..'я' || ch == 'ё' || ch == 'Ё' -> cyr++
                ch in "әҗңөүӘҖҢӨҮ" -> { cyr++; tkCyr++ }
                ch in 'a'..'z' || ch in 'A'..'Z' -> lat++
                ch in "äňýžÄŇÝŽ" -> { lat++; tk++ }
                ch in "ığİĞ" -> { lat++; tr++ }
                ch in "şçöüŞÇÖÜ" -> lat++
            }
        }
        if (cyr > lat) return if (tkCyr * 100 > cyr) "tk" else "ru"
        if (lat == 0) return "en"
        val tkShare = tk * 1000 / lat
        val trShare = tr * 1000 / lat
        return when {
            tkShare >= 4 && tkShare >= trShare -> "tk"
            trShare >= 4 -> "tr"
            else -> "en"
        }
    }

    /**
     * Rewrites Turkmen Latin text in Turkish spelling so that a Turkish voice
     * pronounces it as closely as it can (used only when no Turkmen voice exists).
     */
    fun tkToTr(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            sb.append(
                when (ch) {
                    'j' -> 'c'; 'J' -> 'C'
                    'ž' -> 'j'; 'Ž' -> 'J'
                    'y' -> 'ı'; 'Y' -> 'I'
                    'ý' -> 'y'; 'Ý' -> 'Y'
                    'ä' -> 'e'; 'Ä' -> 'E'
                    'ň' -> 'n'; 'Ň' -> 'N'
                    'w' -> 'v'; 'W' -> 'V'
                    else -> ch
                }
            )
        }
        return sb.toString()
    }

    private val FOOTNOTE = Regex("\\[\\d{1,3}\\]")
    private val SPACES = Regex("[ \\t\\u00A0\\u2000-\\u200B\\u3000]+")

    /** Removes characters a voice should not read and normalises spacing; keeps line breaks. */
    fun clean(raw: String): String {
        val t = raw.replace("\r\n", "\n").replace('\r', '\n')
            .replace("\u00AD", "").replace("\uFFFC", "").replace("\uFEFF", "")
        return SPACES.replace(FOOTNOTE.replace(t, ""), " ")
    }

    private const val CLOSERS = "\"'»”’)]"
    private const val OPENERS = "\"'«“‘„—–-(["
    private val ABBR = setOf(
        "mr", "mrs", "ms", "dr", "st", "vs", "etc", "prof", "jr", "sr", "no", "vol", "fig",
        "г", "гг", "ул", "им", "см", "стр", "т", "д", "п", "др", "проф", "тыс", "руб", "св",
        "bkz", "vb", "vd", "sn", "doç", "av", "yy", "ş", "ýyl", "ý", "m"
    )

    private fun isAbbrev(p: String, dot: Int): Boolean {
        var ws = dot
        while (ws > 0 && p[ws - 1].isLetter()) ws--
        val word = p.substring(ws, dot)
        if (word.isEmpty()) return false
        if (word.length == 1) return true
        return word.lowercase(Locale.ROOT) in ABBR
    }

    /** Splits text into sentences short enough for a speech engine to read one at a time. */
    fun sentences(text: String): List<String> {
        val out = ArrayList<String>()
        for (para in text.split('\n')) {
            val p = para.trim()
            if (p.isEmpty()) continue
            var start = 0
            var i = 0
            while (i < p.length) {
                val ch = p[i]
                if (ch == '.' || ch == '!' || ch == '?' || ch == '…') {
                    var j = i + 1
                    while (j < p.length && (p[j] == '.' || p[j] == '!' || p[j] == '?' || p[j] == '…' || p[j] in CLOSERS)) j++
                    if (j >= p.length) break
                    if (p[j].isWhitespace()) {
                        var k = j
                        while (k < p.length && p[k].isWhitespace()) k++
                        if (k < p.length) {
                            val n = p[k]
                            val starts = n.isUpperCase() || n.isDigit() || n in OPENERS
                            if (starts && !(ch == '.' && j == i + 1 && isAbbrev(p, i))) {
                                add(out, p.substring(start, j))
                                start = k
                                i = k
                                continue
                            }
                        }
                    }
                    i = j
                    continue
                }
                i++
            }
            add(out, p.substring(start))
        }
        return out
    }

    private const val MAX_LEN = 320

    private fun add(out: MutableList<String>, raw: String) {
        var s = raw.trim()
        if (s.none { it.isLetterOrDigit() }) return
        while (s.length > MAX_LEN) {
            var cut = -1
            for (mark in arrayOf("; ", ": ", ", ", " — ", " – ", " ")) {
                cut = s.lastIndexOf(mark, MAX_LEN - 40)
                if (cut > 60) {
                    cut += if (mark == " ") 0 else mark.length - 1
                    break
                }
                cut = -1
            }
            if (cut <= 0) cut = MAX_LEN - 40
            val head = s.substring(0, cut).trim()
            if (head.any { it.isLetterOrDigit() }) out.add(head)
            s = s.substring(cut).trim()
        }
        if (s.any { it.isLetterOrDigit() }) out.add(s)
    }
}
