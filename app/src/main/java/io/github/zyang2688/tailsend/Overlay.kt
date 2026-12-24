package io.github.zyang2688.tailsend

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.net.Uri
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.util.LruCache
import android.util.Size
import android.view.DragEvent
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * 每台设备一个悬浮球（TailService 持有这个管理器）。交互规则见 docs/interaction.md，样子见 docs/bubble-style.md。
 *
 * 把东西拖到哪个球上就发给哪台设备；点球展开这台设备的面板；长按出菜单。
 * 陌生设备的请求：有球就自动展开它的面板，没球就在屏幕顶部中间弹一个请求小窗。
 */
class Balls(private val ctx: Context, private val app: TailApp) {
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val shown = linkedMapOf<String, Ball>() // BallConf.id → 球
    val thumbs = LruCache<String, Bitmap>(60)
    // 球的窗口留出波纹和下面两行字的地方；圆心在窗口里的位置
    private var mini = app.miniBall // 小圆点样式：窗口也跟着小，少挡一点下面的东西
    private val winW get() = ctx.dp(if (mini) BallFace.MINI_BOX_DP else 100)
    private val winH get() = winW
    private val ccx get() = winW / 2
    private val ccy get() = if (mini) winH / 2 else ctx.dpf(BallFace.CY_DP).toInt()
    private val rad get() = ctx.dpf(if (mini) BallFace.MINI_R_DP else BallFace.R_DP).toInt()
    /** 球的半径（截图飞进球里时用）。 */
    val radius get() = rad
    private val screenW get() = ctx.resources.displayMetrics.widthPixels
    private val screenH get() = ctx.resources.displayMetrics.heightPixels
    private val menu = Menu()
    private val popup = RequestPopup()

    private val listener: (JSONObject) -> Unit = { ev -> onEvent(ev) }
    private val rotate = object : ComponentCallbacks {
        override fun onConfigurationChanged(c: Configuration) {
            app.main.post {
                menu.dismiss()
                shown.values.forEach { it.hidePanel(false); it.place(true); it.repaint() }
                popup.rebuild()
            }
        }
        override fun onLowMemory() { thumbs.evictAll() }
    }
    private var started = false
    /** 球菜单“截图发送…”交给它（TailService 给）。 */
    var shooter: Shooter? = null

    fun start() {
        if (started) return
        started = true
        app.listen(listener)
        ctx.registerComponentCallbacks(rotate)
        sync()
    }

    fun stop() {
        if (!started) return
        started = false
        app.unlisten(listener)
        ctx.unregisterComponentCallbacks(rotate)
        menu.dismiss()
        popup.hide()
        shown.values.forEach { it.remove(false) }
        shown.clear()
        app.extra?.stop()
    }

    /** 按设置和权限摆出或收起每个球。 */
    fun sync() {
        val want = if (Settings.canDrawOverlays(ctx)) app.balls.toList() else emptyList()
        if (mini != app.miniBall) { // 换了样式：大小不一样，全部重摆
            menu.dismiss(false)
            shown.values.forEach { it.remove(false) }
            shown.clear()
            mini = app.miniBall
        }
        val ids = want.map { it.id }.toSet()
        shown.keys.filter { it !in ids }.forEach { shown.remove(it)?.remove(true) }
        for (conf in want) if (conf.id !in shown) {
            if (conf.y < 0) placeNew(conf)
            shown[conf.id] = Ball(conf).also { it.add() }
        }
        refreshAll()
    }

    private fun onEvent(ev: JSONObject) {
        when (ev.optString("type")) {
            "balls" -> sync()
            "request" -> if (!ev.optBoolean("auto")) {
                val fp = ev.optString("fingerprint")
                refreshAll() // 发请求的算在线：藏着的球这时出来
                shown.values.firstOrNull { it.conf.owns(fp) && it.showing }?.requestArrived()
            }
            "receive" -> {
                val fp = ev.optString("fingerprint")
                if (ev.optString("state") == "receiving") shown.values.filter { it.conf.owns(fp) }.forEach { it.progress() }
                else refreshAll()
            }
            "send" -> {
                val key = ev.optString("device")
                val state = ev.optString("state")
                val mine = shown.values.filter { it.conf.owns(key) }
                if (state == "sending") mine.forEach { it.progress() }
                else {
                    if (state in setOf("done", "failed", "canceled")) mine.forEach { it.finished(state) }
                    refreshAll()
                }
            }
            "received", "message" -> {
                val fp = ev.optString("fingerprint")
                shown.values.filter { it.conf.owns(fp) }.forEach { it.gotNew() }
                refreshAll()
            }
            else -> refreshAll()
        }
        popup.refresh()
    }

    fun refreshAll() {
        val devs = app.devices()
        shown.values.forEach { it.refresh(devs) }
    }

    // ---------- 截图发送用：先把所有球、面板、菜单藏起来，截完再出来 ----------
    fun conceal() {
        menu.dismiss(false)
        popup.hide(false)
        shown.values.forEach { it.conceal() }
        app.extra?.conceal(true)
    }

    fun reveal() {
        shown.values.forEach { it.reveal() }
        popup.refresh()
        app.extra?.conceal(false)
    }

    fun titleOf(id: String) = shown[id]?.let { app.nickOf(it.conf)?.label?.ifEmpty { null } ?: app.titleOf(it.conf) } ?: ""
    fun centerOf(id: String) = shown[id]?.takeIf { it.showing }?.screenCenter()
    /** 让这个球转圈（扩展在等结果）。 */
    fun spin(id: String, on: Boolean) {
        if (on) spinning += id else spinning -= id
        shown[id]?.repaintState()
    }
    private val spinning = mutableSetOf<String>()

    fun gulp(id: String) = shown[id]?.gulp()
    fun sendFile(id: String, file: java.io.File, mime: String) {
        val ball = shown[id] ?: return
        val fd = try { android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY).detachFd() } catch (e: Exception) { app.toast("发送失败：${e.message}"); return }
        ball.sendFiles(JSONArray().put(JSONObject().put("name", file.name).put("mime", mime).put("size", file.length()).put("fd", fd)))
    }

    /** 只开一个面板：开这个就收起别的。 */
    fun panelOpening(ball: Ball) = shown.values.filter { it !== ball }.forEach { it.hidePanel() }

    // ---------- 位置：圆心按屏幕比例存；不贴边、不吸附 ----------
    private fun centerX(conf: BallConf) = if (conf.x >= 0) (conf.x * screenW).toInt() else if (conf.right) screenW - winW / 2 else winW / 2
    private fun centerY(conf: BallConf) = (conf.y * screenH).toInt()

    /** 新开的球：放在右边，已有球的下面。 */
    private fun placeNew(conf: BallConf) {
        val x = screenW - winW / 2
        var y = (screenH * 0.3f).toInt()
        while (y < screenH - winH && app.balls.any { it !== conf && it.y >= 0 && abs(centerX(it) - x) < winW && abs(centerY(it) - y) < winH }) y += winH
        conf.x = x.toFloat() / screenW
        conf.y = y.toFloat() / screenH
        conf.right = true
        app.saveBalls()
    }

    // =====================================================================
    /** 一台设备的球和它的面板。 */
    @SuppressLint("ViewConstructor", "ClickableViewAccessibility")
    inner class Ball(val conf: BallConf) {
        private val root = FrameLayout(ctx)
        private val face = BallFace(ctx, mini)
        private val target = DropTarget(ctx)
        private val lp = WindowManager.LayoutParams(
            winW, winH, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.START }
        private var attached = false
        private var moveAnim: android.animation.ValueAnimator? = null
        /** 离线藏起来了（窗口拿掉）。跟截图时临时藏（concealed）分开记。 */
        private var away = false
        private var concealed = false
        private var offSince = 0L
        private val recheck = Runnable { dev = app.devices().firstOrNull { conf.matches(it) }; updateAway(); paint() }
        /** 现在屏幕上看得到。 */
        val showing get() = !away && !concealed

        // 面板：透明窗口里放一张带阴影的卡片（四周留边给阴影）
        private val margin = ctx.dp(20)
        private val cardW = ctx.dp(320)
        private val panelRoot = FrameLayout(ctx)
        private val card = Capped(ctx)
        private val panelBody = ctx.vertical()
        private val transfers = Transfers(ctx, 10)
        private val panelLp = WindowManager.LayoutParams(
            cardW + margin * 2, WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            PANEL_FLAGS, PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.START }
        private var panelShown = false   // 逻辑上开着
        private var panelAttached = false // 窗口还在（收起动画放完才移除）
        private var panelSig = ""
        private var closedAt = 0L
        private var selfDrag = false // 正在把收到的东西往外拖：别让球自己接住
        private var dragLook = 0 // 0 没在拖，1 拖着别的东西，2 拖到这个球上了
        private var unread = 0
        private var dev: Dev? = null
        private lateinit var scroll: ScrollView
        private var historyOpen = false
        private var historyShown = 0
        private var historyList: LinearLayout? = null

        /** 圆心在屏幕上的位置。 */
        private val sx get() = lp.x + ccx
        private val sy get() = lp.y + ccy

        fun add() {
            root.addView(face, FrameLayout.LayoutParams(winW, winH))
            root.addView(target, FrameLayout.LayoutParams(winW, winH))
            place(false)
            dev = app.devices().firstOrNull { conf.matches(it) }
            // 刚启动还没找到的设备：直接不显示，在线了再出来（不先出现再消失）
            away = app.hideOffline && !online()
            if (!away) attach()

            scroll = ScrollView(ctx).apply {
                addView(panelBody)
                isVerticalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                // 历史展开时，滚到底再加载一批
                setOnScrollChangeListener { v, _, y, _, _ ->
                    val child = (v as ScrollView).getChildAt(0) ?: return@setOnScrollChangeListener
                    if (historyOpen && y + v.height >= child.height - ctx.dp(120)) moreHistory()
                }
            }
            val pad = ctx.dp(14)
            panelBody.setPadding(pad, pad, pad, pad)
            card.addView(scroll)
            card.elevation = ctx.dpf(16f)
            card.clipToOutline = true
            panelRoot.addView(card, FrameLayout.LayoutParams(cardW, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(margin, margin, margin, margin) })
            panelRoot.setOnTouchListener { _, e ->
                // 点到面板外面（含卡片四周给阴影留的透明边）：收起；菜单开着时点的是菜单，不算
                if ((e.action == MotionEvent.ACTION_OUTSIDE || e.action == MotionEvent.ACTION_DOWN) && !menu.showing) { hidePanel(); true } else false
            }
        }

        private fun attach() {
            if (attached) return
            place(false)
            try { wm.addView(root, lp); attached = true } catch (e: Exception) { android.util.Log.w(TailApp.TAG, "ball", e); return }
            if (concealed) { root.alpha = 0f; root.visibility = View.INVISIBLE }
            face.appear()
        }

        /** 对方在线：发现列表里在线，或者正在发请求、正在传东西过来（发现有时比请求慢一步）。 */
        private fun online() = dev?.online == true || requests().isNotEmpty() || receiving() != null

        /** 离线超过 20 秒就淡出藏起来，在线了弹出来（位置不变）。 */
        private fun updateAway() {
            app.main.removeCallbacks(recheck)
            if (!app.hideOffline || online()) { offSince = 0; setAway(false); return }
            if (away) return
            val now = android.os.SystemClock.elapsedRealtime()
            if (offSince == 0L) offSince = now
            val left = OFFLINE_MS - (now - offSince)
            if (left <= 0) setAway(true) else app.main.postDelayed(recheck, left + 200)
        }

        private fun setAway(v: Boolean) {
            if (away == v) return
            away = v
            if (!v) {
                if (!attached) { attach(); return }
                // 还在淡出就又在线了：原地弹回来
                face.animate().cancel()
                face.animate().alpha(1f).setDuration(180).start()
                face.scaleTo(1f)
                return
            }
            hidePanel()
            if (!attached) return
            face.scaleTo(0.3f, Spring.SNAPPY)
            face.animate().alpha(0f).setDuration(220).withEndAction {
                if (away && attached) { attached = false; try { wm.removeView(root) } catch (_: Exception) {} }
                face.alpha = 1f
            }.start()
        }

        /** animate：用户关掉的球缩小消失；服务停了直接拿掉。 */
        fun remove(animate: Boolean) {
            app.main.removeCallbacks(recheck)
            hidePanel(false)
            moveAnim?.cancel()
            fun gone() { if (attached) { attached = false; try { wm.removeView(root) } catch (_: Exception) {} } }
            if (animate && attached) { face.scaleTo(0.3f, Spring.SNAPPY); face.animate().alpha(0f).setDuration(180).withEndAction { gone() }.start() }
            else gone()
        }

        /** 摆到存着的位置（转屏后也用比例算）；animate 时弹簧滑过去。 */
        fun place(animate: Boolean) {
            val toX = (centerX(conf) - ccx).coerceIn(0, (screenW - winW).coerceAtLeast(0))
            val toY = (centerY(conf) - ccy).coerceIn(0, (screenH - winH).coerceAtLeast(0))
            moveAnim?.cancel()
            if (!animate || !attached) { lp.x = toX; lp.y = toY; update(); return }
            val fromX = lp.x
            val fromY = lp.y
            moveAnim = springValue(0f, 1f, Spring.SMOOTH) { t ->
                lp.x = (fromX + (toX - fromX) * t).toInt()
                lp.y = (fromY + (toY - fromY) * t).toInt()
                update()
            }
        }

        private fun update() { if (attached) try { wm.updateViewLayout(root, lp) } catch (_: Exception) {} }

        private fun requests() = app.requests.values.filter { conf.owns(it.optString("fingerprint")) }
        private fun receiving() = app.receiving?.takeIf { conf.owns(it.optString("fingerprint")) }
        private fun sends() = app.sends.values.filter { conf.owns(it.optString("device")) }

        fun gotNew() { if (!panelShown) unread++ }

        private val nick get() = app.nickOf(conf)
        private val title get() = app.titleOf(conf)

        // ---------- 球面 ----------
        fun repaint() = face.invalidate()
        fun repaintState() = paint()

        private fun paint() {
            val online = dev?.online == true
            val reqs = requests().size
            val rec = receiving()
            val active = sends().filter { it.optString("state") in setOf("waiting", "sending") }
            val waiting = active.any { it.optString("state") == "waiting" }
            val sending = active.filter { it.optString("state") == "sending" }
            val blue = ctx.color(R.color.accent)
            val red = ctx.color(R.color.bad)
            face.name = nick?.label?.ifEmpty { null } ?: title
            face.kind = app.iconOf(conf, dev)
            // 状态只靠进度环 / 波纹 / 对勾 / 摇一下 / 角标表示，不写字
            val prog = when {
                sending.isNotEmpty() -> {
                    val total = sending.sumOf { it.optLong("total") }
                    if (total > 0) sending.sumOf { it.optLong("sent") }.toFloat() / total else 0f
                }
                rec != null -> {
                    val total = rec.optLong("total")
                    if (total > 0) rec.optLong("got").toFloat() / total else 0f
                }
                else -> -1f
            }
            face.setProgress(prog)
            face.setSpin(conf.id in spinning)
            face.setDim(!online && reqs == 0 && dragLook == 0 && rec == null)
            face.setHover(dragLook == 2)
            face.setRipple(when {
                dragLook == 2 -> blue
                reqs > 0 -> red
                waiting -> blue
                else -> 0
            })
            face.setBadge(when {
                reqs > 0 -> "!"
                unread > 0 -> "new" // 只画蓝点，不写数字
                else -> null
            })
        }

        fun refresh(devs: List<Dev>) {
            dev = devs.firstOrNull { conf.matches(it) }
            updateAway()
            paint()
            if (panelShown) buildPanel()
        }

        /** 传输进度变了：只重画球面和面板里的进度那一块。 */
        fun progress() {
            if (away) updateAway() // 藏着的设备开始传东西过来：算在线
            paint()
            if (panelShown) fillProgress()
        }

        /** 发给它的一次传输结束了：成功画对勾，失败摇一下。 */
        fun finished(state: String) {
            when (state) {
                "done" -> face.celebrate()
                "failed" -> shake()
            }
            paint()
        }

        /** 陌生设备发来请求：自动展开面板，顶部是请求。 */
        fun requestArrived() {
            if (!panelShown) showPanel() else { panelSig = ""; buildPanel() }
        }

        // ---------- 拖放和触摸 ----------
        /** 球上透明的 EditText：负责拖放和触摸。用 EditText 是因为系统只给它（不需要 Activity）拖放的临时读取授权。 */
        private inner class DropTarget(context: Context) : EditText(context) {
            private var downX = 0f
            private var downY = 0f
            private var startX = 0
            private var startY = 0
            private var moving = false
            private var longFired = false
            private val longPress = Runnable {
                if (moving) return@Runnable
                longFired = true
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                face.scaleTo(1f)
                showMenu()
            }

            init {
                background = null
                isCursorVisible = false
                setTextColor(0)
                isLongClickable = false
                showSoftInputOnFocus = false
                inputType = InputType.TYPE_CLASS_TEXT
                setOnReceiveContentListener(MIMES) { _, payload ->
                    if (!selfDrag) accept(payload.clip)
                    null
                }
            }

            override fun onDragEvent(e: DragEvent): Boolean {
                when (e.action) {
                    DragEvent.ACTION_DRAG_STARTED -> {
                        selfDrag = e.localState === SELF
                        if (!selfDrag) { dragLook = 1; paint() }
                    }
                    DragEvent.ACTION_DRAG_ENTERED -> if (!selfDrag) { dragLook = 2; paint(); face.scaleTo(1.12f) }
                    DragEvent.ACTION_DRAG_EXITED -> if (!selfDrag) { dragLook = 1; paint(); face.scaleTo(1f) }
                    DragEvent.ACTION_DROP -> {
                        if (selfDrag) return false
                        dragLook = 0
                        face.scaleQuick(0.85f, 90) { face.scaleTo(1f) } // 放下：先缩一下再弹回
                        super.onDragEvent(e) // Editor.onDrop：拿临时授权，再交给 OnReceiveContentListener
                    }
                    DragEvent.ACTION_DRAG_ENDED -> {
                        if (selfDrag) {
                            selfDrag = false
                            if (panelShown) {
                                panelRoot.visibility = View.VISIBLE
                                card.alpha = 0f
                                card.animate().alpha(1f).setDuration(200).start()
                            }
                        }
                        if (dragLook == 2) face.scaleTo(1f)
                        dragLook = 0
                        paint()
                    }
                }
                return true
            }

            override fun onTouchEvent(e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.rawX; downY = e.rawY
                        moveAnim?.cancel()
                        startX = lp.x; startY = lp.y
                        moving = false
                        longFired = false
                        postDelayed(longPress, LONG_MS)
                        face.scaleQuick(0.92f, 100)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - downX
                        val dy = e.rawY - downY
                        if (!moving && !longFired && maxOf(abs(dx), abs(dy)) > ViewConfiguration.get(context).scaledTouchSlop) {
                            moving = true
                            removeCallbacks(longPress)
                            hidePanel()
                            face.scaleTo(1f)
                        }
                        if (moving) {
                            lp.x = (startX + dx).toInt().coerceIn(0, screenW - winW)
                            lp.y = (startY + dy).toInt().coerceIn(0, screenH - winH)
                            update()
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        removeCallbacks(longPress)
                        if (!longFired) face.scaleTo(1f)
                        if (longFired) Unit
                        else if (moving) {
                            // 松手就停在这里，记住位置
                            conf.x = sx.toFloat() / screenW
                            conf.y = sy.toFloat() / screenH
                            conf.right = sx > screenW / 2
                            app.saveBalls()
                        } else if (e.actionMasked == MotionEvent.ACTION_UP) tapped()
                    }
                }
                return true
            }
        }

        /** 小圆点点一下可以另有用处；面板开着、有请求等你点时还是照常。 */
        private fun dotTap() = if (mini) app.extra?.dotTap(this@Balls, conf, app.iconOf(conf, dev)) else null
        private fun tapped() {
            val act = if (panelShown || requests().isNotEmpty()) null else dotTap()
            if (act != null) act() else togglePanel()
        }

        /** 长按球：固定六项。菜单窗口有焦点，能直接读剪贴板。 */
        private fun showMenu() {
            hidePanel()
            val more = app.extra?.menu(this@Balls, conf, app.iconOf(conf, dev)).orEmpty()
            menu.show(sx, sy, rad, listOf(
                MenuItem("发送剪贴板") { sendClip(readClip()) },
                MenuItem("选择文件发送…") { openApp(MainActivity.EXTRA_PICK) },
                MenuItem("截图发送…") { shooter?.start(conf.id) },
                MenuItem("拍照发送…") { takePhoto() },
            ) + more + listOfNotNull(if (dotTap() != null) MenuItem("打开面板") { showPanel() } else null) + listOf(
                null,
                MenuItem("改名…") { startRename() },
                MenuItem("隐藏这个球") { hideBall() },
            ))
        }

        /** 先看对方在不在，别拍完了才说发不了。 */
        private fun takePhoto() {
            val d = dev ?: app.devices().firstOrNull { conf.matches(it) }
            if (d?.online == true) PhotoActivity.open(ctx, conf.id) else { app.toast("$title 不在线"); shake() }
        }

        private fun hideBall() {
            hidePanel()
            app.removeBall(conf)
            app.toast("已隐藏，可在 App 里重新打开")
        }

        /** 拖进来的东西直接发给这台设备：有 Uri 就当场打开（之后授权就没了），否则当文字。 */
        private fun accept(clip: ClipData) {
            val uris = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
            if (uris.isNotEmpty()) {
                val files = app.openAll(uris)
                if (files.length() == 0) { app.toast("无法识别"); return }
                send(files, null)
            } else {
                val text = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).coerceToText(ctx)?.toString() }.joinToString("\n").trim()
                if (text.isNotEmpty()) send(null, text) else app.toast("无法识别")
            }
        }

        private fun readClip(): ClipData? = try { ctx.getSystemService(ClipboardManager::class.java).primaryClip } catch (e: Exception) { null }

        private fun sendClip(clip: ClipData?) {
            if (clip == null || clip.itemCount == 0) { app.toast("剪贴板是空的"); return }
            val uris = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
            if (uris.isNotEmpty()) {
                val files = app.openAll(uris)
                if (files.length() == 0) app.toast("无法识别") else send(files, null)
            } else {
                val text = clip.getItemAt(0).coerceToText(ctx)?.toString().orEmpty().trim()
                if (text.isNotEmpty()) send(null, text) else app.toast("剪贴板是空的")
            }
        }

        fun sendFiles(files: JSONArray) = send(files, null)

        fun conceal() {
            concealed = true
            hidePanel(false)
            root.animate().cancel()
            root.alpha = 0f
            root.visibility = View.INVISIBLE
        }

        /** 截完图：截图前看得到的才放出来；离线藏着的（窗口已拿掉）还藏着。 */
        fun reveal() {
            if (!concealed) return
            concealed = false
            root.visibility = View.VISIBLE
            root.animate().alpha(1f).setDuration(180).start()
        }

        fun screenCenter(): IntArray {
            val loc = IntArray(2)
            root.getLocationOnScreen(loc)
            return intArrayOf(loc[0] + ccx, loc[1] + ccy)
        }

        /** 截图飞进来：先缩一下再弹回，跟拖放松手一样。 */
        fun gulp() = face.scaleQuick(0.85f, 90) { face.scaleTo(1f) }

        /** 发送过程只在球上表现：波纹 → 进度 → 对勾 / 摇一下。 */
        private fun send(files: JSONArray?, text: String?) {
            val d = dev ?: app.devices().firstOrNull { conf.matches(it) }
            if (d == null || !d.online) {
                files?.let { app.closeFds(it) }
                app.toast("$title 不在线")
                shake()
                return
            }
            val id = if (files != null) app.sendFiles(d.key, files) else app.sendText(d.key, text ?: return)
            if (id == null) finished("failed") // 原因已经由 TailApp 提示
        }

        /** 左右摇 [0, −7, 7, −5, 5, −2, 0]，0.45 秒。 */
        private fun shake() {
            val keys = floatArrayOf(0f, -7f, 7f, -5f, 5f, -2f, 0f)
            android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 450
                interpolator = android.view.animation.LinearInterpolator()
                addUpdateListener {
                    val f = it.animatedFraction * (keys.size - 1)
                    val i = f.toInt().coerceAtMost(keys.size - 2)
                    val t = f - i
                    face.translationX = ctx.dpf(keys[i] + (keys[i + 1] - keys[i]) * t)
                }
                start()
            }
        }

        // ---------- 面板 ----------
        private fun togglePanel() {
            if (panelShown) hidePanel()
            else if (System.currentTimeMillis() - closedAt > 350) showPanel() // 刚被“点外面”收起的那一下不算
        }

        private fun showPanel() {
            panelOpening(this)
            unread = 0
            dev = app.devices().firstOrNull { conf.matches(it) }
            paint()
            panelSig = ""
            buildPanel()
            card.background = ctx.rounded(alpha(ctx.color(R.color.sheet), 0.97f), 14) // 每次都设：深浅色可能换过
            card.maxH = (screenH * 0.8f).toInt()
            val panelW = cardW + margin * 2
            val gap = ctx.dp(12)
            val onRight = sx > screenW / 2
            panelLp.x = (if (onRight) sx - rad - gap - cardW - margin else sx + rad + gap - margin).coerceIn(-margin, screenW - panelW + margin)
            panelLp.y = (sy - rad - margin - ctx.dp(6)).coerceIn(ctx.dp(8) - margin, (screenH - ctx.dp(240)).coerceAtLeast(0))
            panelRoot.visibility = View.VISIBLE
            card.animate().cancel()
            card.alpha = 0f
            if (!panelAttached) {
                try { wm.addView(panelRoot, panelLp); panelAttached = true } catch (e: Exception) { android.util.Log.w(TailApp.TAG, "panel", e); return }
            } else try { wm.updateViewLayout(panelRoot, panelLp) } catch (_: Exception) {}
            panelShown = true
            // 从球那里长出来
            card.post {
                card.pivotX = if (onRight) card.width.toFloat() else 0f
                card.pivotY = (sy - panelLp.y - margin).toFloat().coerceIn(0f, card.height.toFloat())
                card.scaleX = 0.5f; card.scaleY = 0.5f
                card.animate().alpha(1f).scaleX(1f).scaleY(1f).setInterpolator(Spring.SMOOTH).setDuration(Spring.SMOOTH.duration).start()
            }
        }

        /** animate=false：直接拿掉（转屏、服务停止）。 */
        fun hidePanel(animate: Boolean = true) {
            if (!panelShown && !panelAttached) return
            if (renaming) {
                titleField?.let { ctx.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(it.windowToken, 0) }
                renaming = false; titleField = null; panelSig = ""
                panelLp.flags = PANEL_FLAGS
            }
            if (panelShown) closedAt = System.currentTimeMillis()
            panelShown = false
            fun gone() {
                if (panelShown || !panelAttached) return
                panelAttached = false
                try { wm.removeView(panelRoot) } catch (_: Exception) {}
            }
            card.animate().cancel()
            if (!animate) { gone(); return }
            card.animate().alpha(0f).scaleX(0.7f).scaleY(0.7f).setDuration(160).setInterpolator(Spring.EASE_IN).withEndAction { gone() }.start()
        }

        /** 面板里除了进度以外的内容；内容没变就不重建（免得闪、免得滚动位置丢掉）。 */
        private fun buildPanel() {
            val c = ctx
            val d = dev
            val online = d?.online == true
            val reqs = requests()
            val mine = app.panelItems { conf.owns(it) }.take(16)
            val all = app.history.filter { conf.owns(it.fp) }
            val sig = listOf(conf.name, nick?.json(), renaming, online, d?.vias, d?.model, reqs.map { it.optString("id") }, mine.map { it.uri + it.time },
                historyOpen, all.size, all.firstOrNull()?.time).toString()
            if (sig == panelSig) { fillProgress(); return }
            panelSig = sig

            panelBody.layoutTransition = null
            panelBody.removeAllViews()
            fun add(v: View, top: Int = 8) = panelBody.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = if (panelBody.childCount == 0) 0 else c.dp(top)
            })

            // 名字（点一下改名）、型号 · 网络 / 离线
            if (renaming) add(renameForm()) else add(c.vertical {
                addView(c.text(title, 14f, R.color.fg, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                val sub = if (d == null || !online) "离线" else (listOfNotNull(d.model.ifEmpty { null }) + d.vias.map { viaLabel(it) }).joinToString(" · ")
                addView(c.text(sub, 11f, R.color.muted).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(0, c.dp(2), 0, 0) })
                setOnClickListener { startRename() }
            })

            // 它发来的请求
            for (ev in reqs) {
                val id = ev.optString("id")
                add(c.vertical {
                    background = c.rounded(alpha(c.color(R.color.fg), 0.05f), 10)
                    setPadding(c.dp(10), c.dp(10), c.dp(10), c.dp(10))
                    val files = ev.optJSONArray("files")
                    val count = files?.length() ?: 0
                    addView(c.text("想发给你 $count 个文件", 13f, R.color.fg, true))
                    addView(c.text("共 ${size(ev.optLong("total"))} · 经${viaLabel(ev.optString("via"))}", 11f, R.color.muted).apply { setPadding(0, c.dp(2), 0, 0) })
                    val names = (0 until min(count, 3)).joinToString("\n") { files!!.getJSONObject(it).optString("name") } + if (count > 3) "\n…" else ""
                    if (names.isNotBlank()) addView(c.text(names, 11f, R.color.fg).apply { maxLines = 4; ellipsize = TextUtils.TruncateAt.MIDDLE; setPadding(0, c.dp(6), 0, 0) })
                    addView(c.horizontal {
                        setPadding(0, c.dp(8), 0, 0)
                        addView(capsule("拒绝") { app.respond(id, false); refreshAll() }, weight(end = c.dp(8)))
                        addView(capsule("接收", primary = true) { app.respond(id, true); refreshAll() }, weight())
                    })
                })
            }

            // 进度
            (transfers.parent as? ViewGroup)?.removeView(transfers)
            add(c.vertical {
                background = c.rounded(alpha(c.color(R.color.fg), 0.05f), 10)
                clipToOutline = true
                addView(transfers, matchWrap())
            })
            fillProgress()

            // 最近收到：方块 60，每行 4 个
            add(c.horizontal {
                gravity = Gravity.CENTER_VERTICAL
                addView(c.text("最近收到", 11f, R.color.muted), weight())
                // 一键全部从面板拿掉（历史里还在），不弹确认；没东西时不显示
                if (mine.isNotEmpty()) addView(c.text("清空", 11f, R.color.accent).apply {
                    setPadding(c.dp(6), c.dp(2), 0, c.dp(2))
                    setOnClickListener { app.clearPanel { conf.owns(it) }; panelSig = ""; buildPanel() }
                })
            }, 10)
            if (mine.isEmpty()) add(c.text("没有记录", 11f, R.color.muted).apply { alpha = 0.7f }, 4)
            else add(c.vertical {
                for (i in mine.indices step 4) addView(c.horizontal {
                    for (item in mine.subList(i, min(i + 4, mine.size)))
                        addView(tile(item), LinearLayout.LayoutParams(c.dp(60), c.dp(60)).apply { marginEnd = c.dp(8) })
                }, matchWrap(if (i == 0) 0 else c.dp(8)))
            })

            // 底部：左边一句提示，右边“截图”“历史”（发送靠拖到球上；剪贴板、选文件、隐藏都在长按菜单里）
            add(c.horizontal {
                gravity = Gravity.CENTER_VERTICAL
                addView(c.text("拖到球上发送", 11f, R.color.muted).apply { maxLines = 1 }, weight())
                addView(capsule("截图", R.drawable.ic_shot, pad = 10) { shooter?.start(conf.id) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = c.dp(6) })
                addView(capsule(if (historyOpen) "收起" else "历史", R.drawable.ic_clock, pad = 10) { toggleHistory() },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }, 12)

            // 历史：就地展开，先 24 条，滚到底再加载
            historyList = null
            if (historyOpen) {
                add(c.text(if (all.isEmpty()) "没有记录" else "全部 ${all.size} 条", 11f, R.color.muted), 12)
                val list = c.vertical()
                add(list, 4)
                historyList = list
                val n = historyShown.coerceAtLeast(HISTORY_PAGE)
                historyShown = 0
                appendHistory(all, n)
            }
        }

        private fun toggleHistory() {
            historyOpen = !historyOpen
            historyShown = 0
            panelSig = ""
            buildPanel()
            if (historyOpen) scroll.post { historyList?.let { scroll.smoothScrollTo(0, it.top - ctx.dp(40)) } }
        }

        private fun moreHistory() {
            val all = app.history.filter { conf.owns(it.fp) }
            if (historyShown < all.size) appendHistory(all, HISTORY_PAGE)
        }

        /** 往历史列表后面接 n 条。 */
        private fun appendHistory(all: List<Received>, n: Int) {
            val list = historyList ?: return
            val c = ctx
            val end = min(all.size, historyShown + n)
            for (i in historyShown until end) {
                val item = all[i]
                val icon = ImageView(c).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = c.rounded(alpha(c.color(R.color.fg), 0.06f), 6)
                    clipToOutline = true
                }
                if (item.isImage) loadThumb(item.uri, icon) else {
                    icon.setImageResource(if (item.text != null) R.drawable.ic_clip else R.drawable.ic_doc)
                    icon.setColorFilter(c.color(R.color.muted))
                    icon.setPadding(c.dp(7), c.dp(7), c.dp(7), c.dp(7))
                }
                val meta = listOfNotNull(if (item.text == null) size(item.size) else "文字", ago(item.time), if (item.hidden) "已从面板拿掉" else null).joinToString(" · ")
                val row = c.horizontal {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(c.dp(4), c.dp(5), c.dp(4), c.dp(5))
                    background = c.highlight(0, 8)
                    addView(icon, LinearLayout.LayoutParams(c.dp(30), c.dp(30)).apply { marginEnd = c.dp(8) })
                    addView(c.vertical {
                        addView(c.text(preview(item.text ?: item.name, 60), 12f, R.color.fg).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                        addView(c.text(meta, 10f, R.color.muted).apply { maxLines = 1 })
                    }, weight())
                }
                holdable(row, { open(item) }, { dragOut(row, item) }) {
                    menuAt(row, listOf(MenuItem("复制") { copy(item) }, MenuItem("删除这条记录", red = true) {
                        app.removeHistory(item)
                        historyShown = 0
                        panelSig = ""
                        buildPanel()
                    }))
                }
                list.addView(row, matchWrap())
            }
            historyShown = end
        }

        /** 一个收到的东西：图片显示缩略图，文字显示开头。右上角的小 × 从面板拿掉（历史里还在）。 */
        private fun tile(item: Received): View {
            val c = ctx
            val box = FrameLayout(c).apply { background = c.rounded(c.color(R.color.card), 10); clipToOutline = true }
            if (item.isImage) {
                val img = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
                box.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                loadThumb(item.uri, img)
            } else {
                box.addView(c.text(item.text ?: item.name, 10f, R.color.fg).apply { maxLines = 3; ellipsize = TextUtils.TruncateAt.END; setPadding(c.dp(6), c.dp(6), c.dp(14), c.dp(6)) })
            }
            val takeOut = {
                box.animate().alpha(0f).scaleX(0.6f).scaleY(0.6f).setDuration(160).withEndAction {
                    app.hideFromPanel(item)
                    if (panelShown) buildPanel()
                }.start()
                Unit
            }
            val close = FrameLayout(c).apply {
                addView(ImageView(c).apply {
                    setImageResource(R.drawable.ic_x)
                    setColorFilter(0xFFFFFFFF.toInt())
                    setPadding(c.dp(2), c.dp(2), c.dp(2), c.dp(2))
                    background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(0x73000000) }
                }, FrameLayout.LayoutParams(c.dp(14), c.dp(14), Gravity.TOP or Gravity.END).apply { topMargin = c.dp(3); marginEnd = c.dp(3) })
                setOnClickListener { takeOut() }
            }
            box.addView(close, FrameLayout.LayoutParams(c.dp(26), c.dp(26), Gravity.TOP or Gravity.END))
            holdable(box, { open(item) }, { dragOut(box, item) }) {
                menuAt(box, listOf(MenuItem("复制") { copy(item) })) // 拿掉用右上角的 ×
            }
            return box
        }

        /** 方块和历史行的触摸：点一下打开；长按后拖动 = 拖到别的应用；长按不拖 = 菜单。 */
        private fun holdable(v: View, tap: () -> Unit, drag: () -> Unit, menuFor: () -> Unit) {
            var x0 = 0f
            var y0 = 0f
            var held = false
            var dragged = false
            val slop = ViewConfiguration.get(ctx).scaledTouchSlop
            val hold = Runnable {
                held = true
                v.parent?.requestDisallowInterceptTouchEvent(true)
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                v.animate().scaleX(1.04f).scaleY(1.04f).setDuration(120).start()
            }
            v.setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        x0 = e.rawX; y0 = e.rawY; held = false; dragged = false
                        v.isPressed = true
                        v.animate().scaleX(0.95f).scaleY(0.95f).setDuration(100).start()
                        v.postDelayed(hold, LONG_MS)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val far = hypot(e.rawX - x0, e.rawY - y0) > slop
                        if (!held && far) {
                            v.removeCallbacks(hold); v.isPressed = false
                            v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                        } else if (held && !dragged && far) {
                            dragged = true
                            v.animate().cancel(); v.scaleX = 1f; v.scaleY = 1f
                            drag()
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.removeCallbacks(hold)
                        v.isPressed = false
                        v.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
                        if (e.actionMasked == MotionEvent.ACTION_UP && !dragged) {
                            if (held) menuFor()
                            else if (hypot(e.rawX - x0, e.rawY - y0) <= slop) tap()
                        }
                    }
                }
                true
            }
        }

        private fun menuAt(v: View, items: List<MenuItem?>) {
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            menu.show(loc[0] + v.width / 2, loc[1] + v.height / 2, v.width / 2, items)
        }

        private fun open(item: Received) {
            if (item.text != null) {
                ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("TailSend", item.text))
                app.toast("已复制")
            } else {
                hidePanel()
                app.openItem(ctx, item)
            }
        }

        /** 原样放进剪贴板：文字放文字，图片、文件放原文件（不压缩）。 */
        private fun copy(item: Received) {
            val clip = if (item.text != null) ClipData.newPlainText("TailSend", item.text)
            else ClipData.newUri(ctx.contentResolver, item.name, Uri.parse(item.uri))
            try {
                ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                app.toast("已复制")
            } catch (e: Exception) { android.util.Log.w(TailApp.TAG, "copy", e) }
        }

        /** 拖到别的应用：面板先让开，拖完再出来。 */
        private fun dragOut(v: View, item: Received) {
            val clip = if (item.text != null) ClipData.newPlainText("TailSend", item.text)
            else ClipData.newUri(ctx.contentResolver, item.name, Uri.parse(item.uri))
            val flags = View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ
            selfDrag = true
            val ok = v.startDragAndDrop(clip, View.DragShadowBuilder(v), SELF, flags)
            if (ok) panelRoot.visibility = View.INVISIBLE
            else selfDrag = false
        }

        /** 胶囊按钮：高 26、圆角 8；普通是文字色 8% 底，主按钮蓝底白字。 */
        private fun capsule(label: String, icon: Int = 0, primary: Boolean = false, pad: Int = 4, onClick: () -> Unit): View = ctx.horizontal {
            val c = ctx
            val fg = if (primary) 0xFFFFFFFF.toInt() else c.color(R.color.fg)
            gravity = Gravity.CENTER
            minimumHeight = c.dp(26)
            setPadding(c.dp(pad), c.dp(5), c.dp(pad), c.dp(5))
            background = c.rounded(if (primary) c.color(R.color.accent) else alpha(c.color(R.color.fg), 0.08f), 8)
            if (icon != 0) addView(ImageView(c).apply { setImageResource(icon); setColorFilter(fg) }, LinearLayout.LayoutParams(c.dp(11), c.dp(11)).apply { marginEnd = c.dp(4) })
            addView(TextView(c).apply {
                text = label; textSize = 11.5f; typeface = MEDIUM; setTextColor(fg); maxLines = 1
                includeFontPadding = false
            })
            setOnClickListener { onClick() }
            pressEffect(0.94f)
        }

        // ---------- 改名：就在面板里改 ----------
        private var renaming = false
        private var titleField: EditText? = null

        private fun renameForm(): View {
            val c = ctx
            val n = nick ?: Nick()
            var icon = n.icon
            fun field(e: EditText) = c.styleField(e).apply { textSize = 14f; setSingleLine() }
            val t = field(EditText(c)).apply { hint = "显示名（${conf.name}）"; setText(n.title) }
            val l = field(EditText(c)).apply { hint = "简称（最多 6 个字，空了用显示名）"; setText(n.label) }
            titleField = t
            return c.vertical {
                addView(c.text("改名", 14f, R.color.fg, true))
                addView(c.text("全部留空 = 恢复自动", 11f, R.color.muted).apply { setPadding(0, c.dp(2), 0, 0) })
                addView(t, matchWrap(c.dp(8)))
                addView(l, matchWrap(c.dp(8)))
                addView(c.text("图标", 11f, R.color.muted), matchWrap(c.dp(10)))
                addView(c.iconPicker(icon) { icon = it }, matchWrap(c.dp(6)))
                addView(c.horizontal {
                    setPadding(0, c.dp(12), 0, 0)
                    addView(capsule("取消") { endRename(null) }, weight(end = c.dp(8)))
                    addView(capsule("好", primary = true) {
                        endRename(Nick(t.text.toString().trim(), l.text.toString().trim().take(6), n.color, icon))
                    }, weight())
                })
            }
        }

        /** 菜单“改名…”或点面板上的名字：面板里出现改名表单，并让面板能弹键盘。 */
        fun startRename() {
            renaming = true
            if (!panelShown) showPanel() else { panelSig = ""; buildPanel() }
            panelLp.flags = PANEL_FLAGS and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv() or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            panelLp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
            if (panelAttached) try { wm.updateViewLayout(panelRoot, panelLp) } catch (_: Exception) {}
            titleField?.postDelayed({
                val f = titleField ?: return@postDelayed
                f.requestFocus()
                f.setSelection(f.text.length)
                ctx.getSystemService(InputMethodManager::class.java).showSoftInput(f, 0)
            }, 250)
        }

        private fun endRename(save: Nick?) {
            titleField?.let { ctx.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(it.windowToken, 0) }
            renaming = false
            titleField = null
            panelLp.flags = PANEL_FLAGS
            if (panelAttached) try { wm.updateViewLayout(panelRoot, panelLp) } catch (_: Exception) {}
            if (save != null) app.setNick(conf.key, save) // 会派发 balls 事件，球和面板跟着刷新
            panelSig = ""
            if (panelShown) buildPanel()
        }

        /** 进度那一块：在收它的、在发给它的，各带取消。没有就整块收起。 */
        private fun fillProgress() {
            val items = app.transfers({ conf.owns(it.optString("fingerprint")) }, { conf.owns(it.optString("device")) })
            transfers.update(items)
            (transfers.parent as? View)?.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        }

        private fun loadThumb(uri: String, into: ImageView) {
            thumbs.get(uri)?.let { into.setImageBitmap(it); return }
            into.alpha = 0f
            Thread {
                val bmp = try { ctx.contentResolver.loadThumbnail(Uri.parse(uri), Size(240, 240), null) } catch (e: Exception) { null }
                if (bmp != null) {
                    thumbs.put(uri, bmp)
                    app.main.post { into.setImageBitmap(bmp); into.animate().alpha(1f).setDuration(220).start() }
                }
            }.start()
        }

        private fun openApp(extra: String?) {
            hidePanel()
            val intent = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (extra != null) intent.putExtra(extra, dev?.key ?: conf.key)
            ctx.startActivity(intent)
        }
    }

    // =====================================================================
    class MenuItem(val label: String, val red: Boolean = false, val run: () -> Unit)

    /**
     * 长按出来的小菜单：全屏透明窗口里一张卡片，点外面收起。
     * 窗口可聚焦，这样菜单里的“发送剪贴板”能直接读剪贴板（Android 10 起只有有焦点的窗口能读）。
     */
    private inner class Menu {
        private var root: FrameLayout? = null
        val showing get() = root != null

        /** (ax, ay) 是锚点（圆心或方块中心），half 是锚点的半径：菜单放在它旁边。 */
        fun show(ax: Int, ay: Int, half: Int, items: List<MenuItem?>) {
            dismiss()
            val c = ctx
            val r = FrameLayout(c)
            val card = c.vertical {
                background = c.rounded(c.color(R.color.sheet), 12)
                elevation = c.dpf(14f)
                setPadding(c.dp(5), c.dp(5), c.dp(5), c.dp(5))
            }
            for (it in items) {
                if (it == null) card.addView(View(c).apply { setBackgroundColor(c.color(R.color.line)) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, c.dp(1) / 2)).apply { setMargins(c.dp(10), c.dp(4), c.dp(10), c.dp(4)) })
                else card.addView(c.text(it.label, 14f, if (it.red) R.color.bad else R.color.fg).apply {
                    setPadding(c.dp(12), c.dp(10), c.dp(12), c.dp(10))
                    background = c.highlight(0, 8)
                    setOnClickListener { _ -> it.run(); dismiss() } // 先跑（还有焦点，能读剪贴板）再收起
                }, matchWrap())
            }
            val w = c.dp(200)
            card.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            val h = card.measuredHeight
            val left = ax > screenW / 2
            val x = (if (left) ax - half - c.dp(8) - w else ax + half + c.dp(8)).coerceIn(c.dp(8), (screenW - w - c.dp(8)).coerceAtLeast(c.dp(8)))
            val y = (ay - c.dp(20)).coerceIn(c.dp(8), (screenH - h - c.dp(8)).coerceAtLeast(c.dp(8)))
            card.visibility = View.INVISIBLE
            r.addView(card, FrameLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT))
            r.setOnTouchListener { _, e -> if (e.action == MotionEvent.ACTION_DOWN) dismiss(); true }
            r.isFocusableInTouchMode = true
            r.setOnKeyListener { _, k, e -> if (k == KeyEvent.KEYCODE_BACK && e.action == KeyEvent.ACTION_UP) { dismiss(); true } else false }
            val wlp = WindowManager.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                if (android.os.Build.VERSION.SDK_INT >= 30) fitInsetsTypes = 0
            }
            try { wm.addView(r, wlp) } catch (e: Exception) { android.util.Log.w(TailApp.TAG, "menu", e); return }
            root = r
            r.requestFocus()
            r.post {
                // 窗口不一定从屏幕 (0,0) 开始：换算一下
                val loc = IntArray(2)
                r.getLocationOnScreen(loc)
                card.translationX = (x - loc[0]).toFloat()
                card.translationY = (y - loc[1]).toFloat()
                card.pivotX = if (left) w.toFloat() else 0f
                card.pivotY = (ay - y).toFloat().coerceIn(0f, h.toFloat())
                card.alpha = 0f; card.scaleX = 0.85f; card.scaleY = 0.85f
                card.visibility = View.VISIBLE
                card.animate().alpha(1f).scaleX(1f).scaleY(1f).setInterpolator(Spring.SNAPPY).setDuration(Spring.SNAPPY.duration).start()
            }
        }

        fun dismiss(animate: Boolean = true) {
            val r = root ?: return
            root = null
            val card = r.getChildAt(0)
            if (card == null || !animate) { try { wm.removeView(r) } catch (_: Exception) {}; return }
            card.animate().cancel()
            card.animate().alpha(0f).setDuration(120).withEndAction { try { wm.removeView(r) } catch (_: Exception) {} }.start()
        }
    }

    // =====================================================================
    /** 没有球的陌生设备发来请求：屏幕顶部中间一个小窗，接收 / 拒绝。 */
    private inner class RequestPopup {
        private var root: FrameLayout? = null
        private var showingId: String? = null

        fun refresh() {
            val ev = if (Settings.canDrawOverlays(ctx)) app.requests.values.firstOrNull { r ->
                val fp = r.optString("fingerprint")
                shown.values.none { it.conf.owns(fp) && it.showing }
            } else null
            if (ev == null) { hide(); return }
            if (ev.optString("id") == showingId) return
            show(ev)
        }

        fun rebuild() {
            val id = showingId ?: return
            app.requests[id]?.let { hide(false); show(it) }
        }

        private fun show(ev: JSONObject) {
            hide(false)
            val c = ctx
            val id = ev.optString("id")
            val from = ev.optString("from")
            val fp = ev.optString("fingerprint")
            val files = ev.optJSONArray("files")
            val count = files?.length() ?: 0
            val d = app.devices().firstOrNull { it.key.equals(fp, true) }
            val margin = c.dp(20)
            val w = c.dp(340)
            val r = FrameLayout(c)
            val card = c.vertical {
                background = c.rounded(alpha(c.color(R.color.sheet), 0.97f), 14)
                elevation = c.dpf(16f)
                setPadding(c.dp(14), c.dp(14), c.dp(14), c.dp(14))
                addView(c.horizontal {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(DeviceAvatar(c, d?.let { app.iconOf(it) } ?: "phone"), LinearLayout.LayoutParams(c.dp(40), c.dp(40)).apply { marginEnd = c.dp(10) })
                    addView(c.vertical {
                        addView(c.text("$from 想发给你", 14f, R.color.fg, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                        val what = if (count == 1) files!!.getJSONObject(0).optString("name") else "$count 个文件"
                        addView(c.text("${preview(what)} · ${size(ev.optLong("total"))}", 11f, R.color.muted).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE; setPadding(0, c.dp(2), 0, 0) })
                    }, weight())
                })
                addView(c.horizontal {
                    setPadding(0, c.dp(12), 0, 0)
                    addView(popupButton("拒绝", false) { app.respond(id, false); refresh() }, weight(end = c.dp(8)))
                    addView(popupButton("接收", true) { app.respond(id, true); refresh() }, weight())
                })
            }
            r.addView(card, FrameLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(margin, margin, margin, margin) })
            val wlp = WindowManager.LayoutParams(
                w + margin * 2, WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT,
            ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = c.dp(8) }
            try { wm.addView(r, wlp) } catch (e: Exception) { android.util.Log.w(TailApp.TAG, "popup", e); return }
            root = r
            showingId = id
            card.alpha = 0f
            card.translationY = -c.dpf(40f)
            card.animate().alpha(1f).translationY(0f).setInterpolator(Spring.SMOOTH).setDuration(Spring.SMOOTH.duration).start()
        }

        private fun popupButton(label: String, primary: Boolean, onClick: () -> Unit) = TextView(ctx).apply {
            text = label; textSize = 13f; typeface = MEDIUM; gravity = Gravity.CENTER
            setTextColor(if (primary) 0xFFFFFFFF.toInt() else ctx.color(R.color.fg))
            background = ctx.rounded(if (primary) ctx.color(R.color.accent) else alpha(ctx.color(R.color.fg), 0.08f), 8)
            setPadding(0, ctx.dp(8), 0, ctx.dp(8))
            setOnClickListener { onClick() }
            pressEffect(0.95f)
        }

        fun hide(animate: Boolean = true) {
            val r = root ?: return
            root = null
            showingId = null
            val card = r.getChildAt(0)
            if (!animate || card == null) { try { wm.removeView(r) } catch (_: Exception) {}; return }
            card.animate().cancel()
            card.animate().alpha(0f).translationY(-ctx.dpf(30f)).setDuration(180).withEndAction { try { wm.removeView(r) } catch (_: Exception) {} }.start()
        }
    }

    companion object {
        /** 放在 localState 里，认出是自己拖出去的。 */
        private val SELF = Any()
        private const val HISTORY_PAGE = 24
        private const val LONG_MS = 480L
        private const val OFFLINE_MS = 20_000L
        private val MIMES = arrayOf("image/*", "video/*", "audio/*", "text/*", "application/*", "font/*", "model/*")
        private const val PANEL_FLAGS = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
    }
}
