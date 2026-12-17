package com.fbmeylis.dinle

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.res.Configuration
import java.util.Locale

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        createChannels(this)
    }

    companion object {
        const val CH_PLAYBACK = "playback"
        const val CH_EXPORT = "export"

        fun createChannels(ctx: Context) {
            val l = L.wrap(ctx)
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(
                NotificationChannel(CH_PLAYBACK, l.getString(R.string.channel_playback), NotificationManager.IMPORTANCE_LOW)
                    .apply { setShowBadge(false) }
            )
            nm.createNotificationChannel(
                NotificationChannel(CH_EXPORT, l.getString(R.string.channel_export), NotificationManager.IMPORTANCE_LOW)
                    .apply { setShowBadge(false) }
            )
        }
    }
}

/** Small settings store. */
object Prefs {
    private fun sp(c: Context) = c.applicationContext.getSharedPreferences("dinle", Context.MODE_PRIVATE)

    fun uiLang(c: Context): String = sp(c).getString("ui_lang", "") ?: ""
    fun setUiLang(c: Context, v: String) = sp(c).edit().putString("ui_lang", v).apply()

    fun rate(c: Context): Float = sp(c).getFloat("rate", 1f)
    fun setRate(c: Context, v: Float) = sp(c).edit().putFloat("rate", v).apply()

    /** Saved voice for a book language, as "enginePackage|voiceName"; null means automatic. */
    fun voice(c: Context, lang: String): String? = sp(c).getString("voice_$lang", null)
    fun setVoice(c: Context, lang: String, v: String?) {
        val e = sp(c).edit()
        if (v == null) e.remove("voice_$lang") else e.putString("voice_$lang", v)
        e.apply()
    }

    fun lastBook(c: Context): String? = sp(c).getString("last_book", null)
    fun setLastBook(c: Context, id: String?) = sp(c).edit().putString("last_book", id).apply()

    fun askedNotifications(c: Context): Boolean = sp(c).getBoolean("asked_notif", false)
    fun setAskedNotifications(c: Context) = sp(c).edit().putBoolean("asked_notif", true).apply()
}

/** Interface language chosen inside the app (Turkmen is rarely offered as a phone language). */
object L {
    fun wrap(base: Context): Context {
        val code = Prefs.uiLang(base)
        if (code.isEmpty()) return base
        val cfg = Configuration(base.resources.configuration)
        cfg.setLocale(Locale(code))
        return base.createConfigurationContext(cfg)
    }
}
