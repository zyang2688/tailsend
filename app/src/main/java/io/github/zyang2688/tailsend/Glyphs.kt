package io.github.zyang2688.tailsend

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.min

// 隔空投送风格的设备头像（规格见 docs/bubble-style.md，Mac 和平板一致）。

/** 设备图标：key 存在 Nick.icon 里，"" = 自动。 */
val ICONS = listOf("" to "自动", "tablet" to "平板", "phone" to "手机", "laptop" to "笔记本", "desktop" to "台式机", "server" to "服务器", "web" to "网页")

/** 自动猜图标：看 LocalSend 的 deviceType、型号和名字。 */
fun guessIcon(type: String, model: String, name: String): String {
    val s = "$model $name".lowercase()
    return when {
        type == "web" -> "web"
        type == "headless" || type == "server" -> "server"
        Regex("ipad|matepad|tablet|\\bpad\\b|\\btab\\b").containsMatchIn(s) -> "tablet"
        Regex("macbook|laptop|notebook|thinkpad|matebook|\\bxps\\b").containsMatchIn(s) -> "laptop"
        Regex("imac|mac mini|mac studio|mac pro|desktop").containsMatchIn(s) -> "desktop"
        type == "mobile" || Regex("iphone|phone|android|pixel|galaxy").containsMatchIn(s) -> "phone"
        type == "desktop" -> if (s.contains("mac")) "laptop" else "desktop"
        else -> "laptop"
    }
}

fun Context.isNight() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

/** 圆面、图标的颜色（跟随深浅色）。 */
class DiscColors(night: Boolean) {
    val top = if (night) 0xFF4D4D4D.toInt() else 0xFFFCFCFC.toInt()
    val bottom = if (night) 0xFF2E2E2E.toInt() else 0xFFE0E0E0.toInt()
    val opacity = if (night) 0.96f else 0.97f
    val stroke = if (night) 0x2EFFFFFF else 0x1A000000
    val shadow = if (night) 0x59000000 else 0x2E000000
    val glyph = if (night) 0xFFEBEBEB.toInt() else 0xFF4D4D4D.toInt()
    val track = if (night) 0x2EFFFFFF else 0x1A000000
    val name = if (night) 0xFFFFFFFF.toInt() else 0xFF1C1C1E.toInt()
}

/** 线条风格的设备图标，24×24 的格子里画，屏幕部分 18% 填充。 */
object Glyph {
    private val rect = RectF()
    private val path = Path()
    private val seg = Path()

    fun draw(c: Canvas, kind: String, cx: Float, cy: Float, size: Float, color: Int, p: Paint) {
        val s = size / 24f
        c.save()
        c.translate(cx - size / 2, cy - size / 2)
        c.scale(s, s)
        p.shader = null
        p.clearShadowLayer()
        p.strokeWidth = 1.6f
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        fun fill(l: Float, t: Float, r: Float, b: Float, rad: Float) {
            p.style = Paint.Style.FILL; p.color = alpha(color, 0.18f * (color ushr 24) / 255f)
            rect.set(l, t, r, b); c.drawRoundRect(rect, rad, rad, p)
        }
        fun box(l: Float, t: Float, r: Float, b: Float, rad: Float) {
            p.style = Paint.Style.STROKE; p.color = color
            rect.set(l, t, r, b); c.drawRoundRect(rect, rad, rad, p)
        }
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) {
            p.style = Paint.Style.STROKE; p.color = color
            c.drawLine(x1, y1, x2, y2, p)
        }
        fun dot(x: Float, y: Float) { p.style = Paint.Style.FILL; p.color = color; c.drawCircle(x, y, 1.1f, p) }
        when (kind) {
            "tablet" -> { fill(5.8f, 4.3f, 18.2f, 17.4f, 0.8f); box(3.8f, 2.4f, 20.2f, 21.6f, 2.6f); line(10.8f, 19.4f, 13.2f, 19.4f) }
            "phone" -> { fill(8.4f, 4.3f, 15.6f, 17.9f, 0.8f); box(6.5f, 2f, 17.5f, 22f, 2.8f); line(11f, 19.9f, 13f, 19.9f) }
            "laptop" -> { fill(5.6f, 6.2f, 18.4f, 14.4f, 0.6f); box(3.8f, 4.4f, 20.2f, 16.2f, 1.6f); box(1.6f, 18.2f, 22.4f, 19.6f, 0.7f) }
            "desktop" -> { fill(4.4f, 5f, 19.6f, 13.8f, 0.6f); box(2.6f, 3.2f, 21.4f, 15.6f, 1.6f); line(12f, 15.8f, 12f, 19.6f); line(8.4f, 20.2f, 15.6f, 20.2f) }
            "server" -> {
                fill(3.4f, 3.6f, 20.6f, 10.6f, 1.8f); box(3.4f, 3.6f, 20.6f, 10.6f, 1.8f)
                fill(3.4f, 13.4f, 20.6f, 20.4f, 1.8f); box(3.4f, 13.4f, 20.6f, 20.4f, 1.8f)
                dot(7f, 7.1f); dot(7f, 16.9f); line(11f, 7.1f, 17f, 7.1f); line(11f, 16.9f, 17f, 16.9f)
            }
            else -> { // 网页：地球
                p.style = Paint.Style.FILL; p.color = alpha(color, 0.18f * (color ushr 24) / 255f); c.drawCircle(12f, 12f, 9.4f, p)
                p.style = Paint.Style.STROKE; p.color = color; c.drawCircle(12f, 12f, 9.4f, p)
                rect.set(8f, 2.6f, 16f, 21.4f); c.drawOval(rect, p)
                line(2.8f, 12f, 21.2f, 12f); line(4.4f, 7.4f, 19.6f, 7.4f); line(4.4f, 16.6f, 19.6f, 16.6f)
            }
        }
        c.restore()
    }

    /** 对勾：t 是画出来的进度 0..1。 */
    fun check(c: Canvas, cx: Float, cy: Float, size: Float, t: Float, color: Int, p: Paint) {
        if (t <= 0f) return
        val s = size / 24f
        c.save()
        c.translate(cx - size / 2, cy - size / 2)
        c.scale(s, s)
        path.reset(); path.moveTo(6.2f, 12.6f); path.lineTo(10.2f, 16.6f); path.lineTo(17.8f, 8f)
        val m = PathMeasure(path, false)
        seg.reset(); m.getSegment(0f, m.length * t.coerceAtMost(1f), seg, true)
        p.shader = null; p.clearShadowLayer()
        p.style = Paint.Style.STROKE; p.strokeWidth = 2.4f; p.strokeCap = Paint.Cap.ROUND; p.strokeJoin = Paint.Join.ROUND; p.color = color
        c.drawPath(seg, p)
        c.restore()
    }

    /** 渐变圆面 + 细描边 + 阴影。opacity 已含离线变淡。 */
    fun disc(c: Canvas, k: DiscColors, cx: Float, cy: Float, r: Float, opacity: Float, shadowBlur: Float, shadowDy: Float, p: Paint) {
        p.style = Paint.Style.FILL
        p.color = 0xFFFFFFFF.toInt()
        p.shader = LinearGradient(0f, cy - r, 0f, cy + r, k.top, k.bottom, Shader.TileMode.CLAMP)
        p.alpha = (255 * k.opacity * opacity).toInt()
        if (shadowBlur > 0f) p.setShadowLayer(shadowBlur, 0f, shadowDy, alpha(k.shadow, (k.shadow ushr 24) / 255f * opacity)) else p.clearShadowLayer()
        c.drawCircle(cx, cy, r, p)
        p.shader = null
        p.clearShadowLayer()
    }
}

/** 列表里的设备头像：和球一样的圆面和图标，小一号。 */
class DeviceAvatar(context: Context, var kind: String, var dim: Boolean = false) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val k = DiscColors(context.isNight())
        val r = min(width, height) / 2f - 2.5f * d
        val cx = width / 2f
        val cy = height / 2f - 0.5f * d
        val op = if (dim) 0.5f else 1f
        Glyph.disc(canvas, k, cx, cy, r, op, 3f * d, 1f * d, p)
        p.style = Paint.Style.STROKE; p.strokeWidth = maxOf(1f, 0.5f * d); p.color = alpha(k.stroke, (k.stroke ushr 24) / 255f * op)
        canvas.drawCircle(cx, cy, r, p)
        Glyph.draw(canvas, kind, cx, cy, r * 0.9f, alpha(k.glyph, op), p)
    }
}

/** 改名里的“图标”选择：一排小胶囊，选中的蓝底白字。 */
fun Context.iconPicker(current: String, onPick: (String) -> Unit): View {
    var sel = current
    val row = horizontal {}
    val chips = mutableListOf<Pair<String, TextView>>()
    fun paint() = chips.forEach { (k, v) ->
        val on = k == sel
        v.background = rounded(if (on) color(R.color.accent) else alpha(color(R.color.fg), 0.08f), 8)
        v.setTextColor(if (on) 0xFFFFFFFF.toInt() else color(R.color.fg))
    }
    for ((k, label) in ICONS) {
        val v = text(label, 12f, R.color.fg).apply {
            typeface = MEDIUM
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener { sel = k; paint(); onPick(k) }
        }
        chips += k to v
        row.addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
    }
    paint()
    return HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER; addView(row) }
}

/**
 * 悬浮球：浅灰渐变圆（深色模式深灰），圆里上面是设备图标、下面是名字，圆外不放字。
 * 状态只靠：进度环（贴在圆外）、蓝色波纹（等待 / 拖上来）、红色波纹 + “!”角标（请求）、对勾、摇一下。
 * 整个区域 100×100，圆直径 62 居中（dp）。
 */
class BallFace(context: Context, private val mini: Boolean = false) : View(context) {
    companion object {
        const val R_DP = 31f
        const val CY_DP = 50f
        /** 小圆点样式：半径，和窗口（能按的地方）的边长。 */
        const val MINI_R_DP = 8f
        const val MINI_BOX_DP = 40
    }

    var name = ""
        set(v) { if (field != v) { field = v; invalidate() } }
    var kind = "laptop"
        set(v) { if (field != v) { field = v; invalidate() } }

    private var dimA = 0f
    private var hoverA = 0f
    private var hoverTo = 0f
    private var sc = 1f
    private var prog = 0f
    private var progA = 0f
    private var progTo = 0f
    private var progGoal = -1f
    private var rippleColor = 0
    private var ripple = 0f
    private var badge: String? = null
    private var badgeS = 0f
    private var iconA = 1f
    private var checkT = 0f
    private var checkA = 0f

    private var dimAnim: ValueAnimator? = null
    private var hoverAnim: ValueAnimator? = null
    private var scaleAnim: ValueAnimator? = null
    private var progAnim: ValueAnimator? = null
    private var showAnim: ValueAnimator? = null
    private var rippleAnim: ValueAnimator? = null
    private var badgeAnim: ValueAnimator? = null
    private var checkAnim: ValueAnimator? = null
    private var spinAnim: ValueAnimator? = null
    private var spin = 0f

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val namePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; typeface = Typeface.create(Typeface.DEFAULT, 600, false) }
    private val arc = RectF()
    private val dn = resources.displayMetrics.density
    private fun px(v: Float) = v * dn

    private fun anim(old: ValueAnimator?, from: Float, to: Float, ms: Long, interp: android.animation.TimeInterpolator = Spring.EASE_OUT, set: (Float) -> Unit): ValueAnimator {
        old?.cancel()
        return ValueAnimator.ofFloat(from, to).apply {
            duration = ms; interpolator = interp
            addUpdateListener { set(it.animatedValue as Float); invalidate() }
            start()
        }
    }

    private var dimTo = 0f
    fun setDim(dim: Boolean) {
        val to = if (dim) 1f else 0f
        if (to == dimTo) return
        dimTo = to
        dimAnim = anim(dimAnim, dimA, to, 260) { dimA = it }
    }

    /** 东西拖到球上：描边变 3 宽的蓝色，图标变蓝。 */
    fun setHover(on: Boolean) {
        val to = if (on) 1f else 0f
        if (to == hoverTo) return
        hoverTo = to
        hoverAnim = anim(hoverAnim, hoverA, to, 180) { hoverA = it }
    }

    /** 圆的缩放（名字不跟着缩）。 */
    fun scaleTo(to: Float, spring: Spring = Spring.BOUNCY) {
        scaleAnim = anim(scaleAnim, sc, to, spring.duration, spring) { sc = it }
    }

    fun scaleQuick(to: Float, ms: Long = 110, then: (() -> Unit)? = null) {
        scaleAnim = anim(scaleAnim, sc, to, ms) { sc = it }.apply {
            if (then != null) addListener(object : android.animation.AnimatorListenerAdapter() {
                var canceled = false
                override fun onAnimationCancel(a: android.animation.Animator) { canceled = true }
                override fun onAnimationEnd(a: android.animation.Animator) { if (!canceled) then() }
            })
        }
    }

    /** 出场：从 0.3 弹到 1。 */
    fun appear() {
        sc = 0.3f
        alpha = 0f
        animate().alpha(1f).setDuration(180).start()
        scaleTo(1f, Spring.BOUNCY)
    }

    /** p<0 不显示进度环。 */
    fun setProgress(v: Float) {
        val show = v >= 0f
        val to = if (show) 1f else 0f
        if (to != progTo) {
            progTo = to
            showAnim = anim(showAnim, progA, to, 300) { progA = it; if (it == 0f && progTo == 0f) prog = 0f }
        }
        if (show && v != progGoal) { progGoal = v; progAnim = anim(progAnim, prog, v, 300) { prog = it } }
        if (!show) progGoal = -1f
    }

    /** 波纹：0 = 没有。两圈错开半个周期，1.6 秒一次。 */
    fun setRipple(color: Int) {
        if (color == rippleColor) return
        rippleColor = color
        if (color == 0) { rippleAnim?.cancel(); rippleAnim = null; invalidate(); return }
        if (rippleAnim == null) rippleAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1600; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
            addUpdateListener { ripple = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    /** 转圈：一小段灰色的弧绕着球转，表示正在等结果。 */
    fun setSpin(on: Boolean) {
        if (on == (spinAnim != null)) return
        if (!on) { spinAnim?.cancel(); spinAnim = null; invalidate(); return }
        spinAnim = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 1100; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
            addUpdateListener { spin = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    private fun drawSpin(canvas: Canvas, cx: Float, cy: Float, r: Float, w: Float) {
        if (spinAnim == null) return
        arc.set(cx - r, cy - r, cx + r, cy + r)
        p.shader = null; p.clearShadowLayer()
        p.style = Paint.Style.STROKE
        p.strokeCap = Paint.Cap.ROUND
        p.strokeWidth = w
        p.color = 0xD98E8E93.toInt()
        canvas.drawArc(arc, spin - 90f, 100f, false, p)
    }

    fun setBadge(text: String?) {
        if (text == badge) return
        val was = badge
        if (text == null) {
            badgeAnim = anim(badgeAnim, badgeS, 0f, 150) { badgeS = it; if (it == 0f) badge = null }
            return
        }
        badge = text
        badgeAnim = anim(badgeAnim, if (was == null) 0.2f else 1.25f, 1f, Spring.BOUNCY.duration, Spring.BOUNCY) { badgeS = it }
    }

    /** 发完：图标淡出、蓝色对勾画出来、圆弹一下，1.3 秒后换回图标。 */
    fun celebrate() {
        checkAnim?.cancel()
        checkAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1800
            interpolator = LinearInterpolator()
            addUpdateListener {
                val ms = it.animatedFraction * 1800f
                iconA = 1f - (ms / 150f).coerceIn(0f, 1f) + ((ms - 1450f) / 250f).coerceIn(0f, 1f)
                checkT = Spring.EASE_OUT.getInterpolation(((ms - 60f) / 350f).coerceIn(0f, 1f))
                checkA = 1f - ((ms - 1300f) / 200f).coerceIn(0f, 1f)
                invalidate()
            }
            start()
        }
        scaleQuick(1.12f, 140) { scaleTo(1f, Spring.BOUNCY) }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        listOf(dimAnim, hoverAnim, scaleAnim, progAnim, showAnim, rippleAnim, badgeAnim, checkAnim).forEach { it?.cancel() }
        rippleAnim = null
        rippleColor = 0
        spinAnim?.cancel()
        spinAnim = null
    }

    /** 小圆点：近白、半透明，没有图标和名字。传输、对勾也是灰的；只有要你点接收时才变红。 */
    private fun drawMini(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = px(MINI_R_DP)
        val a = 1f - 0.45f * dimA
        p.shader = null; p.clearShadowLayer(); p.strokeCap = Paint.Cap.ROUND
        canvas.save()
        canvas.scale(sc, sc, cx, cy)
        p.style = Paint.Style.FILL
        p.color = if (badge == "!") alpha(context.color(R.color.bad), 0.75f) else blend(alpha(0xFFF7F7F9.toInt(), 0.85f * a), alpha(context.color(R.color.accent), 0.7f), hoverA)
        canvas.drawCircle(cx, cy, r, p)
        // 深浅各一圈极淡的边，什么底色上都找得到
        p.style = Paint.Style.STROKE
        p.strokeWidth = maxOf(1f, px(0.75f))
        p.color = alpha(0xFF000000.toInt(), 0.12f * a)
        canvas.drawCircle(cx, cy, r, p)
        p.color = alpha(0xFFFFFFFF.toInt(), 0.35f * a)
        canvas.drawCircle(cx, cy, r - p.strokeWidth, p)
        if (checkA > 0f && checkT > 0f) Glyph.check(canvas, cx, cy, px(10f), checkT, alpha(0xFF6E6E73.toInt(), checkA), p)
        if (progA > 0f && prog > 0f) {
            val pr = r + px(2.5f)
            arc.set(cx - pr, cy - pr, cx + pr, cy + pr)
            p.style = Paint.Style.STROKE
            p.strokeWidth = px(1.5f)
            p.color = alpha(0xFF8E8E93.toInt(), progA)
            canvas.drawArc(arc, -90f, 360f * prog.coerceAtMost(1f), false, p)
        }
        drawSpin(canvas, cx, cy, r + px(2.5f), px(1.5f))
        canvas.restore()
    }

    override fun onDraw(canvas: Canvas) {
        if (mini) { drawMini(canvas); return }
        val k = DiscColors(context.isNight())
        val blue = context.color(R.color.accent)
        val cx = width / 2f
        val cy = px(CY_DP)
        val r0 = px(R_DP)
        val op = 1f - 0.5f * dimA

        // 波纹（不跟着缩放）
        if (rippleColor != 0) {
            p.shader = null; p.clearShadowLayer()
            p.style = Paint.Style.STROKE
            p.strokeWidth = px(2f)
            for (phase in floatArrayOf(0f, 0.5f)) {
                val t = (ripple + phase) % 1f
                p.color = alpha(rippleColor, 0.7f * (1f - t))
                canvas.drawCircle(cx, cy, r0 * (1f + 0.5f * t), p)
            }
        }

        canvas.save()
        canvas.scale(sc, sc, cx, cy)
        val r = r0
        Glyph.disc(canvas, k, cx, cy, r, op, px(6f), px(3f), p)
        // 描边：平时 0.5 细线，拖上来变 3 宽的蓝色
        p.style = Paint.Style.STROKE
        p.strokeWidth = maxOf(1f, px(0.5f + 2.5f * hoverA))
        p.color = blend(alpha(k.stroke, (k.stroke ushr 24) / 255f * op), blue, hoverA)
        canvas.drawCircle(cx, cy, r - (p.strokeWidth - px(0.5f)) / 2, p)
        // 图标（圆心往上 6）和名字（距圆底 9、高 13、左右各留 7），拖上来都变蓝；发完一起淡出换成对勾
        val glyphColor = blend(k.glyph, blue, hoverA)
        if (iconA > 0f) {
            Glyph.draw(canvas, kind, cx, cy - px(6f), px(22f), alpha(glyphColor, iconA * op), p)
            namePaint.textSize = px(10f)
            namePaint.color = alpha(glyphColor, iconA * op)
            val fm = namePaint.fontMetrics
            val boxBottom = cy + r - px(9f)
            val boxMid = boxBottom - px(13f) / 2
            val maxW = 2 * r - px(14f)
            canvas.drawText(TextUtils.ellipsize(name, namePaint, maxW, TextUtils.TruncateAt.END).toString(), cx, boxMid - (fm.ascent + fm.descent) / 2, namePaint)
        }
        if (checkA > 0f && checkT > 0f) Glyph.check(canvas, cx, cy, px(30f), checkT, alpha(blue, checkA), p)

        // 进度环：圆外贴着
        if (progA > 0f) {
            val pr = r + px(4f)
            arc.set(cx - pr, cy - pr, cx + pr, cy + pr)
            p.style = Paint.Style.STROKE
            p.strokeWidth = px(3f)
            p.strokeCap = Paint.Cap.ROUND
            p.color = alpha(k.track, (k.track ushr 24) / 255f * progA)
            canvas.drawCircle(cx, cy, pr, p)
            p.color = alpha(blue, progA)
            if (prog > 0f) canvas.drawArc(arc, -90f, 360f * prog.coerceAtMost(1f), false, p)
        }

        drawSpin(canvas, cx, cy, r + px(4f), px(2.5f))

        // 角标：圆的右上
        val b = badge
        if (b != null && badgeS > 0f) {
            // 只是个小圆点，不写字：直径 8、1 白描边；新收到 = 蓝点，等确认的请求（"!"）= 红点
            val br = px(4f) * badgeS
            val bx = cx + r - px(11f)
            val by = cy - r + px(11f)
            p.style = Paint.Style.FILL
            p.color = 0xFFFFFFFF.toInt()
            canvas.drawCircle(bx, by, br + px(1f) * badgeS, p)
            p.color = context.color(if (b == "!") R.color.bad else R.color.accent)
            canvas.drawCircle(bx, by, br, p)
        }
        canvas.restore()
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        if (t <= 0f) return a
        if (t >= 1f) return b
        return android.animation.ArgbEvaluator().evaluate(t, a, b) as Int
    }
}
