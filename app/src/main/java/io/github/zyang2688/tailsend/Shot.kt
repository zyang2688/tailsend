package io.github.zyang2688.tailsend

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/** 截图除了发给设备的另一种用处（见 Extra.menu）：预览里多一个输入框，蓝色按钮把图和字交给 run。 */
class ShotUse(
    /** 预览里蓝色按钮上的字。 */
    val label: String,
    /** 预览底下输入框的提示。 */
    val hint: String,
    /** 点了蓝色按钮：裁好的图和输入的字（主线程）。 */
    val run: (Bitmap, String) -> Unit,
)

/**
 * 球菜单“截图发送…”：藏起所有球和面板，用 MediaProjection 抓一帧整屏，全屏预览里可以拖框裁剪，点“发送”发给这台设备。
 *
 * 打开了 TailSend 的无障碍服务（ShotAccess，安卓 11 起）就用它截，不弹任何确认、状态栏也没有投屏图标；
 * 没打开就用 MediaProjection，要系统的录屏授权（CaptureActivity 弹系统确认框）。安卓 14 以前授权一次能反复截，留 5 分钟（期间状态栏有投屏图标）
 * 没再截就放掉；14 起系统规定一次授权只能用一回，所以每次都会问。用户取消授权或取消预览时什么都不发，也不提示。
 */
class Shooter(private val service: TailService, private val balls: Balls) {
    private val app = TailApp.of(service)
    private val c: Context = service
    private val wm = c.getSystemService(WindowManager::class.java)
    private var projection: MediaProjection? = null
    private var pending: String? = null // 等授权的那个球
    private var use: ShotUse? = null // 这次截图不发给设备，另有用处
    private var busy = false
    private var preview: Preview? = null
    private val thread = HandlerThread("shot").apply { start() }
    private val bg = Handler(thread.looper)
    /** 授权留着的时间：连着截几张不用每次都点“允许”，又不让投屏图标一直挂着。 */
    private val release = Runnable { projection?.stop() }
    /** 一次授权只能截一次（安卓 14 起）。 */
    private val oneShot get() = Build.VERSION.SDK_INT >= 34

    /** use 不给就是发给这个球的设备。 */
    fun start(ballId: String, use: ShotUse? = null) {
        if (busy) return
        this.use = use
        ShotAccess.instance?.let { acc -> shoot(ballId, { then -> acc.grab(then) }, null); return }
        val p = projection
        if (p != null) { shoot(ballId, { then -> grab(p, then) }, p); return }
        pending = ballId
        try {
            service.startActivity(Intent(service, CaptureActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS))
        } catch (e: Exception) {
            android.util.Log.w(TailApp.TAG, "shot", e)
            pending = null
        }
    }

    /** CaptureActivity 拿到授权，经服务转过来。服务这时已经带上了录屏类型的前台身份。 */
    fun granted(code: Int, data: Intent) {
        val id = pending ?: return
        pending = null
        val p = try { c.getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data) } catch (e: Exception) {
            android.util.Log.w(TailApp.TAG, "shot", e); null
        }
        if (p == null) { service.capturing(false); return }
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                if (projection === p) projection = null
                service.capturing(false)
            }
        }, app.main)
        projection = p
        app.main.postDelayed({ shoot(id, { then -> grab(p, then) }, p) }, 350) // 等授权框退场
    }

    fun denied() { pending = null }

    fun stop() {
        app.main.removeCallbacks(release)
        preview?.close(false)
        projection?.stop()
        projection = null
        thread.quitSafely()
    }

    /** p：用 MediaProjection 截时给，截完按规矩放掉或留一会儿。 */
    private fun shoot(ballId: String, grabber: ((Bitmap?) -> Unit) -> Unit, p: MediaProjection?) {
        busy = true
        app.main.removeCallbacks(release)
        balls.conceal()
        // 等球和面板真的从屏幕上消失再抓
        app.main.postDelayed({
            grabber { bmp ->
                if (p != null) { if (oneShot) p.stop() else app.main.postDelayed(release, 5 * 60_000L) }
                if (bmp == null) {
                    balls.reveal(); busy = false
                    app.toast("截图失败")
                } else Preview(bmp, ballId, use).also { preview = it }.show()
            }
        }, 250)
    }

    /** 抓一帧整屏。 */
    private fun grab(p: MediaProjection, then: (Bitmap?) -> Unit) {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        c.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(dm)
        val w = dm.widthPixels
        val h = dm.heightPixels
        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        val vd = java.util.concurrent.atomic.AtomicReference<VirtualDisplay?>()
        var done = false // 只在 bg 线程上读写：取帧、超时、收尾都在那个线程，不会和关 reader 撞上
        fun finish(b: Bitmap?) {
            if (done) return
            done = true
            reader.setOnImageAvailableListener(null, null)
            vd.getAndSet(null)?.release()
            reader.close()
            app.main.post { then(b) }
        }
        reader.setOnImageAvailableListener({ r ->
            if (done) return@setOnImageAvailableListener
            val img = try { r.acquireLatestImage() } catch (e: Exception) { null } ?: return@setOnImageAvailableListener
            val bmp = try {
                val plane = img.planes[0]
                val stride = plane.rowStride / plane.pixelStride
                val need = plane.rowStride * h
                // 最后一行可能没有补齐到 rowStride：不够长就先拷到一块够长的内存里
                val buf = if (plane.buffer.remaining() >= need) plane.buffer
                    else java.nio.ByteBuffer.allocateDirect(need).put(plane.buffer).also { it.rewind() }
                val padded = Bitmap.createBitmap(stride, h, Bitmap.Config.ARGB_8888)
                padded.copyPixelsFromBuffer(buf)
                if (stride == w) padded else Bitmap.createBitmap(padded, 0, 0, w, h).also { padded.recycle() }
            } catch (e: Exception) {
                android.util.Log.w(TailApp.TAG, "shot", e); null
            } finally { img.close() }
            finish(bmp)
        }, bg)
        try {
            vd.set(p.createVirtualDisplay("TailSend 截图", w, h, dm.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, bg))
        } catch (e: Exception) {
            android.util.Log.w(TailApp.TAG, "shot", e)
            bg.post { finish(null) }
            return
        }
        bg.postDelayed({ finish(null) }, 3000)
    }

    // =====================================================================
    /** 截好的整屏：缩小放在中间，四角拖动裁剪，底下“取消 / 发送”。 */
    private inner class Preview(private val bmp: Bitmap, private val ballId: String, private val use: ShotUse?) {
        private val root = FrameLayout(c)
        private val crop = CropView(c, bmp)
        private val bar = c.horizontal { gravity = Gravity.CENTER }
        private var closed = false
        private val input = use?.let {
            android.widget.EditText(c).apply {
                hint = it.hint; textSize = 15f; maxLines = 3
                setTextColor(0xFFFFFFFF.toInt()); setHintTextColor(0x99FFFFFF.toInt())
                background = c.rounded(0xF23A3A3C.toInt(), 22)
                setPadding(c.dp(18), c.dp(10), c.dp(18), c.dp(10))
            }
        }

        fun show() {
            root.setBackgroundColor(0xF0101012.toInt())
            root.addView(crop, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            val name = balls.titleOf(ballId)
            bar.addView(button("取消", false) { close(true) }, android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, c.dp(44)).apply { marginEnd = c.dp(12) })
            bar.addView(button(use?.label ?: if (name.isEmpty()) "发送" else "发送给 $name", true) { if (use == null) send() else hand(use) },
                android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, c.dp(44)))
            // 窗口铺满整个屏幕，自己让开底下的导航栏
            val nav = if (Build.VERSION.SDK_INT >= 30) wm.maximumWindowMetrics.windowInsets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom else 0
            crop.bottomRoom = c.dp(if (input == null) 104 else 160) + nav
            val bottom = c.vertical {
                gravity = Gravity.CENTER_HORIZONTAL
                if (input != null) addView(input, matchWrap().apply { bottomMargin = c.dp(12) })
                addView(bar, android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            root.addView(bottom, FrameLayout.LayoutParams(if (input == null) ViewGroup.LayoutParams.WRAP_CONTENT else min(c.dp(420), c.resources.displayMetrics.widthPixels - c.dp(40)), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                bottomMargin = c.dp(28) + nav
            })
            // 也不会被键盘顶起来：自己把输入框和按钮挪到键盘上面
            if (input != null && Build.VERSION.SDK_INT >= 30) root.setOnApplyWindowInsetsListener { _, insets ->
                bottom.translationY = -(insets.getInsets(android.view.WindowInsets.Type.ime()).bottom - nav).coerceAtLeast(0).toFloat()
                insets
            }
            root.isFocusableInTouchMode = true
            root.setOnKeyListener { _, k, e -> if (k == KeyEvent.KEYCODE_BACK && e.action == KeyEvent.ACTION_UP) { close(true); true } else k == KeyEvent.KEYCODE_BACK }
            val lp = WindowManager.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                if (Build.VERSION.SDK_INT >= 30) fitInsetsTypes = 0
            }
            try { wm.addView(root, lp) } catch (e: Exception) {
                android.util.Log.w(TailApp.TAG, "shot", e)
                closed = true; balls.reveal(); busy = false; preview = null
                return
            }
            root.requestFocus()
            // 从整屏缩到预览大小：像是截下来的那一帧被“拿起来”
            root.alpha = 0f
            root.animate().alpha(1f).setDuration(160).start()
            crop.scaleX = 1.12f; crop.scaleY = 1.12f
            crop.animate().scaleX(1f).scaleY(1f).setInterpolator(Spring.SMOOTH).setDuration(Spring.SMOOTH.duration).start()
            bar.alpha = 0f; bar.translationY = c.dpf(20f)
            bar.animate().alpha(1f).translationY(0f).setStartDelay(80).setInterpolator(Spring.SMOOTH).setDuration(Spring.SMOOTH.duration).start()
        }

        private fun button(label: String, primary: Boolean, onClick: () -> Unit) = TextView(c).apply {
            text = label; textSize = 15f; typeface = MEDIUM; gravity = Gravity.CENTER; maxLines = 1
            setTextColor(0xFFFFFFFF.toInt())
            background = c.rounded(if (primary) c.color(R.color.accent) else 0x33FFFFFF, 22)
            setPadding(c.dp(22), 0, c.dp(22), 0)
            setOnClickListener { onClick() }
            pressEffect(0.95f)
        }

        fun close(animate: Boolean) {
            if (closed) return
            closed = true
            preview = null
            busy = false
            balls.reveal()
            // 截图不手动回收：窗口拿掉后可能还会再画一帧，回收了会崩；交给 GC
            fun gone() { try { wm.removeView(root) } catch (_: Exception) {} }
            if (!animate) { gone(); return }
            root.animate().alpha(0f).setDuration(160).withEndAction { gone() }.start()
        }

        private fun cut(r: android.graphics.Rect) = if (r.left == 0 && r.top == 0 && r.width() == bmp.width && r.height() == bmp.height) bmp
            else Bitmap.createBitmap(bmp, r.left, r.top, r.width(), r.height())

        /** 不发给设备，交给 use。 */
        private fun hand(use: ShotUse) {
            if (closed) return
            val part = cut(crop.cropRect())
            val text = input?.text?.toString()?.trim().orEmpty()
            close(true)
            use.run(part, text)
        }

        private fun send() {
            if (closed) return
            closed = true
            preview = null
            val r = crop.cropRect()
            val part = cut(r)
            // 裁下来的那块飞进球里，球“吞”一下
            val from = crop.screenRectOf(r)
            balls.reveal()
            val to = balls.centerOf(ballId)
            val fly = ImageView(c).apply { setImageBitmap(part); scaleType = ImageView.ScaleType.FIT_XY; elevation = c.dpf(12f) }
            root.addView(fly, FrameLayout.LayoutParams(from.width().toInt(), from.height().toInt()))
            val loc = IntArray(2)
            root.getLocationOnScreen(loc)
            fly.x = from.left - loc[0]
            fly.y = from.top - loc[1]
            crop.visibility = View.INVISIBLE
            bar.animate().alpha(0f).setDuration(120).start()
            root.setBackgroundColor(0)
            fly.pivotX = 0f; fly.pivotY = 0f
            val target = c.dpf(BallFace.R_DP * 2) / maxOf(from.width(), from.height())
            if (to != null) {
                fly.animate()
                    .x(to[0] - loc[0] - from.width() * target / 2).y(to[1] - loc[1] - from.height() * target / 2)
                    .scaleX(target).scaleY(target).alpha(0.4f)
                    .setInterpolator(Spring.EASE_IN).setDuration(320)
                    .withEndAction {
                        balls.gulp(ballId)
                        try { wm.removeView(root) } catch (_: Exception) {}
                    }.start()
            } else root.animate().alpha(0f).setDuration(160).withEndAction { try { wm.removeView(root) } catch (_: Exception) {} }.start()
            busy = false
            // 存成 PNG 再发（压缩在后台线程）
            bg.post {
                val dir = File(c.cacheDir, "shots").apply { mkdirs() }
                dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 3600_000L }?.forEach { it.delete() }
                val file = File(dir, "截图 " + SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.ROOT).format(Date()) + ".png")
                val ok = try { file.outputStream().use { part.compress(Bitmap.CompressFormat.PNG, 100, it) } } catch (e: Exception) {
                    android.util.Log.w(TailApp.TAG, "shot", e); false
                }
                app.main.post {
                    if (ok) balls.sendFile(ballId, file, "image/png") else app.toast("截图失败")
                }
            }
        }
    }
}

/**
 * 截图预览：截图按比例缩在屏幕中间，一个裁剪框。拖四角或四边改大小，拖框里面挪动，在框外按下重新拉一个。
 * 框默认是整张，不动就是发整屏。
 */
private class CropView(context: Context, private val bmp: Bitmap) : View(context) {
    private val box = RectF() // 截图在本 View 里的位置
    private var s = 1f        // 截图 → 屏幕的缩放
    private val rect = RectF(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat()) // 裁剪框，截图像素坐标
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val dst = RectF()
    private var mode = 0 // 0 无，1 挪动，2 改边角，3 新拉
    private var edges = 0 // 改哪几条边：1 左 2 上 4 右 8 下
    private var lastX = 0f
    private var lastY = 0f
    private var anchorX = 0f
    private var anchorY = 0f
    private val minSide get() = context.dpf(48f) / s
    /** 底下给按钮留的高度。 */
    var bottomRoom = context.dp(104)

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        val top = context.dp(56)
        val bottom = bottomRoom
        val side = context.dp(28)
        val aw = (w - side * 2).toFloat()
        val ah = (h - top - bottom).toFloat()
        s = min(aw / bmp.width, ah / bmp.height)
        val bw = bmp.width * s
        val bh = bmp.height * s
        box.set((w - bw) / 2, top + (ah - bh) / 2, (w + bw) / 2, top + (ah + bh) / 2)
    }

    private fun toView(r: RectF) = RectF(box.left + r.left * s, box.top + r.top * s, box.left + r.right * s, box.top + r.bottom * s)

    /** 裁剪框（截图像素，取整）。 */
    fun cropRect(): android.graphics.Rect = android.graphics.Rect(
        rect.left.toInt().coerceIn(0, bmp.width - 1), rect.top.toInt().coerceIn(0, bmp.height - 1),
        rect.right.toInt().coerceIn(1, bmp.width), rect.bottom.toInt().coerceIn(1, bmp.height),
    )

    /** 截图像素里的一块现在在屏幕上的位置。 */
    fun screenRectOf(r: android.graphics.Rect): RectF {
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        return toView(RectF(r)).apply { offset(loc[0].toFloat(), loc[1].toFloat()) }
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawBitmap(bmp, null, box, paint)
        val v = toView(rect)
        // 框外压暗
        paint.style = Paint.Style.FILL
        paint.color = 0x99000000.toInt()
        canvas.drawRect(box.left, box.top, box.right, v.top, paint)
        canvas.drawRect(box.left, v.bottom, box.right, box.bottom, paint)
        canvas.drawRect(box.left, v.top, v.left, v.bottom, paint)
        canvas.drawRect(v.right, v.top, box.right, v.bottom, paint)
        // 细框 + 四角粗短线
        paint.style = Paint.Style.STROKE
        paint.color = 0xFFFFFFFF.toInt()
        paint.strokeWidth = context.dpf(1f)
        canvas.drawRect(v, paint)
        paint.strokeWidth = context.dpf(3.5f)
        paint.strokeCap = Paint.Cap.ROUND
        val l = min(context.dpf(20f), min(v.width(), v.height()) / 3)
        val o = context.dpf(1.5f)
        for ((x, y, dx, dy) in listOf(
            arrayOf(v.left - o, v.top - o, 1f, 1f), arrayOf(v.right + o, v.top - o, -1f, 1f),
            arrayOf(v.left - o, v.bottom + o, 1f, -1f), arrayOf(v.right + o, v.bottom + o, -1f, -1f),
        )) {
            canvas.drawLine(x, y, x + dx * l, y, paint)
            canvas.drawLine(x, y, x, y + dy * l, paint)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val bx = ((e.x - box.left) / s).coerceIn(0f, bmp.width.toFloat())
        val by = ((e.y - box.top) / s).coerceIn(0f, bmp.height.toFloat())
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val v = toView(rect)
                val reach = context.dpf(28f)
                edges = 0
                if (abs(e.x - v.left) < reach && e.y > v.top - reach && e.y < v.bottom + reach) edges = edges or 1
                if (abs(e.x - v.right) < reach && e.y > v.top - reach && e.y < v.bottom + reach) edges = edges or 4
                if (abs(e.y - v.top) < reach && e.x > v.left - reach && e.x < v.right + reach) edges = edges or 2
                if (abs(e.y - v.bottom) < reach && e.x > v.left - reach && e.x < v.right + reach) edges = edges or 8
                // 框太窄时两边都够得着：取近的那边
                if ((edges and 5) == 5) edges = edges and (if (abs(e.x - v.left) < abs(e.x - v.right)) 4.inv() else 1.inv())
                if ((edges and 10) == 10) edges = edges and (if (abs(e.y - v.top) < abs(e.y - v.bottom)) 8.inv() else 2.inv())
                mode = when {
                    edges != 0 -> 2
                    v.contains(e.x, e.y) -> 1
                    box.contains(e.x, e.y) -> { anchorX = bx; anchorY = by; 3 }
                    else -> 0
                }
                lastX = bx; lastY = by
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                when (mode) {
                    1 -> {
                        val dx = (bx - lastX).coerceIn(-rect.left, bmp.width - rect.right)
                        val dy = (by - lastY).coerceIn(-rect.top, bmp.height - rect.bottom)
                        rect.offset(dx, dy)
                    }
                    2 -> {
                        val m = minSide
                        if ((edges and 1) != 0) rect.left = bx.coerceAtMost(rect.right - m)
                        if ((edges and 4) != 0) rect.right = bx.coerceAtLeast(rect.left + m)
                        if ((edges and 2) != 0) rect.top = by.coerceAtMost(rect.bottom - m)
                        if ((edges and 8) != 0) rect.bottom = by.coerceAtLeast(rect.top + m)
                    }
                    3 -> if (hypot(bx - anchorX, by - anchorY) * s > context.dpf(8f)) {
                        rect.set(min(anchorX, bx), min(anchorY, by), maxOf(anchorX, bx), maxOf(anchorY, by))
                    }
                }
                lastX = bx; lastY = by
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                // 新拉的框太小（只是点了一下）：不算
                if (mode == 3 && (rect.width() < minSide || rect.height() < minSide)) {
                    if (rect.width() < minSide) rect.right = (rect.left + minSide).coerceAtMost(bmp.width.toFloat())
                    if (rect.height() < minSide) rect.bottom = (rect.top + minSide).coerceAtMost(bmp.height.toFloat())
                    invalidate()
                }
                mode = 0
            }
        }
        return true
    }
}

/** 透明的 Activity，只为弹系统的录屏授权框（只有 Activity 能要这个授权）。 */
class CaptureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(), 1)
        } catch (e: Exception) {
            android.util.Log.w(TailApp.TAG, "shot", e)
            TailService.shotResult(this, Activity.RESULT_CANCELED, null)
            finish()
        }
    }

    @Deprecated("Activity 自带的就够用")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        TailService.shotResult(this, resultCode, data)
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}

/**
 * 只用来截图的无障碍服务（安卓 11 起有 takeScreenshot）。用户在系统“无障碍”里打开后，截图不用每次确认。
 * 不读窗口内容、不处理任何事件（见 res/xml/shot_access.xml）。
 */
class ShotAccess : android.accessibilityservice.AccessibilityService() {
    override fun onServiceConnected() { instance = this }
    override fun onUnbind(intent: Intent?): Boolean { if (instance === this) instance = null; return super.onUnbind(intent) }
    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }
    override fun onAccessibilityEvent(event: android.view.accessibility.AccessibilityEvent?) {}
    override fun onInterrupt() {}

    /** 截整屏，结果在主线程给。 */
    fun grab(then: (Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT < 30) { then(null); return }
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val hb = result.hardwareBuffer
                    // 硬件位图不能裁剪、压缩：拷一份普通的
                    val bmp = try { Bitmap.wrapHardwareBuffer(hb, result.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false) } catch (e: Exception) {
                        android.util.Log.w(TailApp.TAG, "shot", e); null
                    } finally { hb.close() }
                    then(bmp)
                }
                override fun onFailure(code: Int) {
                    android.util.Log.w(TailApp.TAG, "无障碍截图失败：$code")
                    then(null)
                }
            })
        } catch (e: Exception) {
            android.util.Log.w(TailApp.TAG, "shot", e)
            then(null)
        }
    }

    companion object {
        @Volatile var instance: ShotAccess? = null
            private set

        /** 系统设置里打开了（服务可能还没连上）。 */
        fun enabled(c: Context): Boolean = Build.VERSION.SDK_INT >= 30 &&
            (android.provider.Settings.Secure.getString(c.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: "")
                .split(':').any { it.equals("${c.packageName}/${ShotAccess::class.java.name}", true) || it.equals("${c.packageName}/.ShotAccess", true) }
    }
}
