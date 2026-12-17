package com.fbmeylis.dinle

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice

/** A speech engine that is ready to read one language. */
class Resolved(
    val tts: TextToSpeech,
    val engine: String,
    val voice: Voice?,
    /** True when Turkmen text is being read by a Turkish voice. */
    val translit: Boolean
)

class VoiceOption(val engine: String, val engineLabel: String, val voice: Voice) {
    val key: String get() = "$engine|${voice.name}"
}

/** Finds the phone's installed speech engines and their voices. */
object Voices {
    private val main = Handler(Looper.getMainLooper())

    /** Installed speech engines as (package, label), the phone's default engine first. */
    fun engines(c: Context): List<Pair<String, String>> {
        val pm = c.packageManager
        val def = try {
            Settings.Secure.getString(c.contentResolver, "tts_default_synth") ?: ""
        } catch (e: Exception) {
            ""
        }
        return try {
            pm.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0)
                .map { Pair(it.serviceInfo.packageName, it.loadLabel(pm).toString()) }
                .distinctBy { it.first }
                .sortedByDescending { it.first == def }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Installed voices of one engine for a language, best first: offline before online, then quality. */
    fun matching(tts: TextToSpeech, lang: String): List<Voice> {
        val target = Lang.iso3(Lang.locale(lang))
        val all = try {
            tts.voices
        } catch (e: Exception) {
            null
        } ?: return emptyList()
        return all.filter { v ->
            try {
                Lang.iso3(v.locale) == target && v.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) != true
            } catch (e: Exception) {
                false
            }
        }.sortedWith(
            compareBy<Voice>(
                { it.isNetworkConnectionRequired },
                { if (it.locale.country.equals(Lang.locale(lang).country, true)) 0 else 1 },
                { -it.quality },
                { it.name }
            )
        )
    }

    private fun open(c: Context, engine: String, cb: (TextToSpeech?) -> Unit) {
        var done = false
        var ref: TextToSpeech? = null
        val t = try {
            TextToSpeech(c.applicationContext, { status ->
                main.post {
                    if (!done) {
                        done = true
                        val inst = ref
                        if (inst != null && status == TextToSpeech.SUCCESS) {
                            cb(inst)
                        } else {
                            try { inst?.shutdown() } catch (_: Exception) {}
                            cb(null)
                        }
                    }
                }
            }, engine)
        } catch (e: Exception) {
            null
        }
        ref = t
        if (t == null) {
            main.post { if (!done) { done = true; cb(null) } }
            return
        }
        main.postDelayed({
            if (!done) {
                done = true
                try { t.shutdown() } catch (_: Exception) {}
                cb(null)
            }
        }, 10000)
    }

    /**
     * Opens an engine that can read [lang]. Tries the saved voice first, then every installed
     * engine. For Turkmen with no Turkmen voice anywhere, falls back to a Turkish voice.
     * The callback always runs on the main thread.
     */
    fun resolve(c: Context, lang: String, pref: String?, cb: (Resolved?) -> Unit) {
        val prefEngine = pref?.substringBefore('|') ?: ""
        val prefVoice = pref?.substringAfter('|', "") ?: ""
        val order = LinkedHashSet<String>()
        if (prefEngine.isNotEmpty()) order.add(prefEngine)
        engines(c).forEach { order.add(it.first) }
        tryEngine(c, order.toList(), 0, lang, prefVoice, false, cb)
    }

    private fun tryEngine(
        c: Context, list: List<String>, i: Int, lang: String, prefVoice: String, translit: Boolean, cb: (Resolved?) -> Unit
    ) {
        if (i >= list.size) {
            if (lang == "tk" && !translit) tryEngine(c, list, 0, "tr", "", true, cb) else cb(null)
            return
        }
        open(c, list[i]) { tts ->
            if (tts == null) {
                tryEngine(c, list, i + 1, lang, prefVoice, translit, cb)
                return@open
            }
            val voices = matching(tts, lang)
            if (prefVoice.isEmpty()) {
                // Automatic: take the engine's own default voice for the language when it works offline.
                val own = try {
                    if (tts.setLanguage(Lang.locale(lang)) >= TextToSpeech.LANG_AVAILABLE) tts.voice else null
                } catch (e: Exception) {
                    null
                }
                if (own != null && !own.isNetworkConnectionRequired && voices.any { it.name == own.name }) {
                    cb(Resolved(tts, list[i], own, translit))
                    return@open
                }
            }
            val chosen = voices.firstOrNull { it.name == prefVoice } ?: voices.firstOrNull()
            var ok = false
            if (chosen != null) {
                ok = try {
                    tts.setVoice(chosen) == TextToSpeech.SUCCESS
                } catch (e: Exception) {
                    false
                }
            }
            if (ok) {
                cb(Resolved(tts, list[i], chosen, translit))
                return@open
            }
            val loc = Lang.locale(lang)
            val avail = try {
                tts.isLanguageAvailable(loc) >= TextToSpeech.LANG_AVAILABLE && tts.setLanguage(loc) >= TextToSpeech.LANG_AVAILABLE
            } catch (e: Exception) {
                false
            }
            if (avail) {
                cb(Resolved(tts, list[i], null, translit))
            } else {
                try { tts.shutdown() } catch (_: Exception) {}
                tryEngine(c, list, i + 1, lang, prefVoice, translit, cb)
            }
        }
    }

    /** Lists every installed voice for a language across all engines. Callback on the main thread. */
    fun listAll(c: Context, lang: String, cb: (List<VoiceOption>) -> Unit) {
        val engines = engines(c)
        val out = ArrayList<VoiceOption>()
        fun step(i: Int) {
            if (i >= engines.size) {
                cb(out)
                return
            }
            open(c, engines[i].first) { tts ->
                if (tts != null) {
                    matching(tts, lang).forEach { out.add(VoiceOption(engines[i].first, engines[i].second, it)) }
                    try { tts.shutdown() } catch (_: Exception) {}
                }
                step(i + 1)
            }
        }
        step(0)
    }
}
