package com.fbmeylis.dinle

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
fun Context.dpf(v: Float): Float = v * resources.displayMetrics.density

open class BaseActivity : Activity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(L.wrap(newBase))
    }
}

/** Thin progress line. */
class BarView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    var fraction = 0f
        set(v) {
            field = v.coerceIn(0f, 1f)
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val r = height / 2f
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        paint.color = context.getColor(R.color.chip)
        canvas.drawRoundRect(rect, r, r, paint)
        if (fraction > 0f) {
            rect.right = maxOf(height.toFloat(), width * fraction)
            paint.color = context.getColor(R.color.saf)
            canvas.drawRoundRect(rect, r, r, paint)
        }
    }
}

/** Shows a generated book cover with rounded corners and a soft shadow. */
class CoverView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private var cover: CoverDrawable? = null

    /** When true the height follows the width at a 2:3 book ratio. */
    var keepRatio = false

    init {
        val radius = ctx.dpf(7f)
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
        clipToOutline = true
        elevation = ctx.dpf(5f)
    }

    private var shown = ""

    fun setBook(title: String, author: String) {
        val key = title + "\u0000" + author
        if (key == shown) return
        shown = key
        cover = CoverDrawable(title, author, resources.getFont(R.font.literata_bold), resources.getFont(R.font.golos_medium))
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (keepRatio) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            setMeasuredDimension(w, w * 3 / 2)
        } else {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    override fun onDraw(canvas: Canvas) {
        cover?.let {
            it.setBounds(0, 0, width, height)
            it.draw(canvas)
        }
    }
}

/**
 * A cover drawn from the book's title: a field colour, a toothed border and one of three
 * medallions in the manner of Turkmen carpet göls. The same title always gets the same cover.
 */
class CoverDrawable(
    private val title: String,
    private val author: String,
    private val serif: Typeface,
    private val sans: Typeface
) : Drawable() {
    companion object {
        private fun p(vararg hex: String) = IntArray(hex.size) { Color.parseColor(hex[it]) }

        // field, motif A, motif B, accent, lettering
        private val PALETTES = arrayOf(
            p("#8E1B2D", "#F1E6D0", "#1E2A5E", "#E3A62B", "#F8F0DE"),
            p("#1E2A5E", "#F1E6D0", "#A3162E", "#E3A62B", "#F8F0DE"),
            p("#D9982A", "#1B1D2A", "#8E1B2D", "#F6EBD2", "#1B1D2A"),
            p("#1F5E4A", "#F1E6D0", "#D9982A", "#8E1B2D", "#F8F0DE"),
            p("#EDE3CE", "#8E1B2D", "#1E2A5E", "#D9982A", "#1B1D2A"),
            p("#1B1D2A", "#D9982A", "#A3162E", "#F1E6D0", "#F8F0DE")
        )
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val hash: Int = run {
        var h = 7
        for (ch in title) h = h * 31 + ch.code
        h and 0x7FFFFFFF
    }

    private fun poly(c: Canvas, color: Int, vararg pts: Float) {
        path.rewind()
        path.moveTo(pts[0], pts[1])
        var i = 2
        while (i < pts.size) {
            path.lineTo(pts[i], pts[i + 1])
            i += 2
        }
        path.close()
        paint.color = color
        c.drawPath(path, paint)
    }

    private fun diamond(c: Canvas, x: Float, y: Float, rx: Float, ry: Float, color: Int) =
        poly(c, color, x, y - ry, x + rx, y, x, y + ry, x - rx, y)

    private fun golPath(cx: Float, cy: Float, rx: Float, ry: Float): Path {
        val a = 0.42f
        val out = Path()
        out.moveTo(cx - rx * a, cy - ry)
        out.lineTo(cx + rx * a, cy - ry)
        out.lineTo(cx + rx, cy - ry * a)
        out.lineTo(cx + rx, cy + ry * a)
        out.lineTo(cx + rx * a, cy + ry)
        out.lineTo(cx - rx * a, cy + ry)
        out.lineTo(cx - rx, cy + ry * a)
        out.lineTo(cx - rx, cy - ry * a)
        out.close()
        return out
    }

    override fun draw(c: Canvas) {
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        if (w <= 0f || h <= 0f) return
        val u = w / 100f
        val pal = PALETTES[hash % PALETTES.size]
        val variant = (hash shr 3) % 3
        c.save()
        c.translate(bounds.left.toFloat(), bounds.top.toFloat())
        paint.style = Paint.Style.FILL
        paint.color = pal[0]
        c.drawRect(0f, 0f, w, h, paint)

        // toothed bands at top and bottom
        val n = 12
        val tw = (w - 12 * u) / n
        for (i in 0 until n) {
            val x = 6 * u + i * tw
            val col = if (i % 2 == 1) pal[2] else pal[1]
            poly(c, col, x, 10 * u, x + tw / 2, 6 * u, x + tw, 10 * u)
            poly(c, col, x, h - 10 * u, x + tw / 2, h - 6 * u, x + tw, h - 10 * u)
        }
        paint.color = pal[1]
        c.drawRect(6 * u, 10.6f * u, w - 6 * u, 11.3f * u, paint)
        c.drawRect(6 * u, h - 11.3f * u, w - 6 * u, h - 10.6f * u, paint)

        val cx = 50 * u
        val cy = h * 0.36f
        val r = 27 * u
        val ry = r * 0.82f
        when (variant) {
            0 -> {
                paint.color = pal[1]
                c.drawPath(golPath(cx, cy, r, ry), paint)
                paint.color = pal[0]
                c.drawPath(golPath(cx, cy, r * 0.86f, ry * 0.86f), paint)
                c.save()
                c.clipPath(golPath(cx, cy, r * 0.78f, ry * 0.78f))
                paint.color = pal[1]
                c.drawRect(cx - r, cy - ry, cx, cy, paint)
                c.drawRect(cx, cy, cx + r, cy + ry, paint)
                paint.color = pal[2]
                c.drawRect(cx, cy - ry, cx + r, cy, paint)
                c.drawRect(cx - r, cy, cx, cy + ry, paint)
                c.restore()
                diamond(c, cx, cy, r * 0.36f, ry * 0.42f, pal[0])
                diamond(c, cx, cy, r * 0.2f, ry * 0.24f, pal[3])
                diamond(c, cx - r * 1.28f, cy, r * 0.13f, r * 0.2f, pal[3])
                diamond(c, cx + r * 1.28f, cy, r * 0.13f, r * 0.2f, pal[3])
            }
            1 -> {
                val cols = intArrayOf(pal[1], pal[2], pal[0], pal[3], pal[0])
                val steps = floatArrayOf(1f, 0.78f, 0.56f, 0.34f, 0.14f)
                for (i in steps.indices) diamond(c, cx, cy, r * 1.05f * steps[i], r * 1.15f * steps[i], cols[i])
                for (dx in intArrayOf(-1, 1)) for (dy in intArrayOf(-1, 1))
                    diamond(c, cx + dx * r * 0.95f, cy + dy * r * 0.98f, r * 0.14f, r * 0.17f, pal[3])
            }
            else -> {
                for (row in -2..2) for (q in -2..2) {
                    val k = Math.abs(row) + Math.abs(q)
                    if (k > 2) continue
                    val col = when (k) { 0 -> pal[3]; 1 -> pal[1]; else -> pal[2] }
                    diamond(c, cx + q * r * 0.52f, cy + row * r * 0.56f, r * 0.24f, r * 0.26f, col)
                }
            }
        }

        // title, wrapped to at most three lines
        paint.color = pal[4]
        paint.typeface = serif
        var size = 9.2f * u
        paint.textSize = size
        val maxW = 80 * u
        val words = title.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val longest = words.maxOfOrNull { paint.measureText(it) } ?: 0f
        if (longest > maxW) {
            size = maxOf(5.2f * u, size * maxW / longest)
            paint.textSize = size
        }
        val lines = ArrayList<String>()
        var cur = ""
        for (word in words) {
            val t = if (cur.isEmpty()) word else "$cur $word"
            if (cur.isNotEmpty() && paint.measureText(t) > maxW) {
                lines.add(cur)
                cur = word
            } else {
                cur = t
            }
        }
        if (cur.isNotEmpty()) lines.add(cur)
        var y = h * 0.68f
        for (i in 0 until minOf(3, lines.size)) {
            var line = lines[i]
            if (i == 2 && lines.size > 3) line = line.trimEnd('.', ',') + "…"
            while (line.length > 2 && paint.measureText(line) > maxW + 4 * u) line = line.dropLast(2) + "…"
            c.drawText(line, 10 * u, y, paint)
            y += size * 1.18f
        }
        if (author.isNotBlank()) {
            paint.typeface = sans
            paint.textSize = 4.8f * u
            paint.alpha = 205
            var a = author
            while (a.length > 2 && paint.measureText(a) > maxW) a = a.dropLast(2) + "…"
            c.drawText(a, 10 * u, h - 15 * u, paint)
            paint.alpha = 255
        }
        c.restore()
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}

/** Scroll area that never grows beyond a share of the screen, for long sheets. */
class CappedScrollView(ctx: Context, private val maxHeight: Int) : ScrollView(ctx) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST))
    }
}

/** A panel that slides up from the bottom of the screen with a title and tappable rows. */
class Sheet(private val act: Activity) {
    val dialog = Dialog(act, R.style.Theme_Dinle_Sheet)
    val content = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
    private val frame = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundResource(R.drawable.bg_sheet)
        setPadding(act.dp(12), act.dp(10), act.dp(12), act.dp(18))
    }

    init {
        val handle = View(act).apply { setBackgroundResource(R.drawable.bg_handle) }
        frame.addView(handle, LinearLayout.LayoutParams(act.dp(40), act.dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = act.dp(10)
        })
        val scroll = CappedScrollView(act, (act.resources.displayMetrics.heightPixels * 0.72f).toInt())
        scroll.isVerticalScrollBarEnabled = false
        scroll.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        frame.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        dialog.setContentView(frame)
        dialog.setCanceledOnTouchOutside(true)
    }

    private fun text(s: CharSequence, sp: Float, color: Int, font: Int): TextView = TextView(act).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(act.getColor(color))
        typeface = act.resources.getFont(font)
    }

    fun title(s: CharSequence): Sheet {
        val t = text(s, 20f, R.color.ink, R.font.literata_bold)
        t.setPadding(act.dp(12), act.dp(4), act.dp(12), act.dp(10))
        content.addView(t)
        return this
    }

    fun note(s: CharSequence): Sheet {
        val t = text(s, 14f, R.color.mute, R.font.golos_medium)
        t.setLineSpacing(0f, 1.25f)
        t.setPadding(act.dp(12), 0, act.dp(12), act.dp(12))
        content.addView(t)
        return this
    }

    fun row(label: CharSequence, sub: CharSequence? = null, selected: Boolean = false, danger: Boolean = false, onClick: () -> Unit): Sheet {
        val row = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(if (selected) R.drawable.bg_row_sel else R.drawable.bg_row)
            setPadding(act.dp(14), act.dp(12), act.dp(12), act.dp(12))
            minimumHeight = act.dp(52)
        }
        val col = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        col.addView(text(label, 16f, if (danger) R.color.pri else R.color.ink, if (selected) R.font.golos_bold else R.font.golos_medium))
        if (!sub.isNullOrEmpty()) {
            val st = text(sub, 13f, R.color.mute, R.font.golos_medium)
            st.setPadding(0, act.dp(2), 0, 0)
            col.addView(st)
        }
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (selected) {
            val check = ImageView(act).apply {
                setImageResource(R.drawable.ic_check)
                setColorFilter(act.getColor(R.color.pri))
            }
            row.addView(check, LinearLayout.LayoutParams(act.dp(22), act.dp(22)))
        }
        row.setOnClickListener {
            dialog.dismiss()
            onClick()
        }
        content.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = act.dp(2)
        })
        return this
    }

    fun button(label: CharSequence, onClick: () -> Unit): Sheet {
        val b = text(label, 15f, R.color.onpri, R.font.golos_bold)
        b.gravity = Gravity.CENTER
        b.setBackgroundResource(R.drawable.bg_pri_pill)
        b.setOnClickListener {
            dialog.dismiss()
            onClick()
        }
        content.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, act.dp(52)).apply {
            topMargin = act.dp(8)
            leftMargin = act.dp(8)
            rightMargin = act.dp(8)
        })
        return this
    }

    fun view(v: View): Sheet {
        content.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = act.dp(8)
            rightMargin = act.dp(8)
            bottomMargin = act.dp(8)
        })
        return this
    }

    fun show(cancelable: Boolean = true): Sheet {
        if (act.isFinishing || act.isDestroyed) return this
        dialog.setCancelable(cancelable)
        dialog.setCanceledOnTouchOutside(cancelable)
        dialog.show()
        dialog.window?.let { w ->
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            w.setGravity(Gravity.BOTTOM)
        }
        return this
    }

    fun dismiss() {
        try {
            if (dialog.isShowing) dialog.dismiss()
        } catch (_: Exception) {
        }
    }
}
