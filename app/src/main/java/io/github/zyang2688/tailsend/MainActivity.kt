package io.github.zyang2688.tailsend

import android.annotation.SuppressLint
import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import org.json.JSONObject

/**
 * 主界面：网络、传输、设备、收到的、设置，iOS 分组列表的样子。
 * 每一块按内容算一个签名，签名变了才重建那一块（其余不动，所以不会闪）；
 * 块的出现、消失和高度变化都有弹簧过渡。
 */
class MainActivity : Activity() {
    private lateinit var app: TailApp
    private lateinit var body: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var topBar: View
    private lateinit var bigTitle: View
    private var sendTo = "" // 选文件回来后发给谁
    var visible = false; private set
    /** 去选文件或系统设置页了：这时不算离开 App。 */
    var away = false
    private var first = true
    private val thumbs = HashMap<String, Bitmap>()
    private val asked = HashSet<String>() // 已经弹过的收文件请求
    private val transfers by lazy { Transfers(this, 16) }
    private var histFilter: String? = null // 只看某台设备发来的（按指纹；旧数据按名字）
    private var histScrollY = 0 // 收到的列表内嵌滚动的位置，重建时还原

    private class Holder(val box: FrameLayout, var sig: String)
    private class Spec(val key: String, val sig: String, val build: () -> View)
    private val holders = LinkedHashMap<String, Holder>()

    private val listener: (JSONObject) -> Unit = { ev ->
        when (ev.optString("type")) {
            "request" -> if (!ev.optBoolean("auto") && !app.ballTakes(ev.optString("fingerprint"))) askRequest(ev)
        }
        app.extra?.event(this, ev)
        render()
    }
    private val tick = object : Runnable {
        override fun run() { render(); app.main.postDelayed(this, 5000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = TailApp.of(this)

        body = vertical {
            setPadding(dp(16), 0, dp(16), dp(40))
        }
        bigTitle = vertical {
            setPadding(dp(4), dp(28), dp(4), dp(14))
            addView(text("TailSend", 34f, R.color.fg).apply { typeface = HEAVY })
            addView(text("${app.alias} · 兼容 LocalSend", 15f, R.color.muted).apply { setPadding(0, dp(6), 0, 0) })
        }
        body.addView(bigTitle, matchWrap())

        val capped = Capped(this, maxW = dp(680)).apply { addView(body) }
        scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(FrameLayout(context).apply {
                addView(capped, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL))
            })
        }
        // 滚过大标题后，顶上出现一条小标题栏（iOS 的大标题收起）
        topBar = FrameLayout(this).apply {
            background = rounded(alpha(color(R.color.bar), 0.96f), 0)
            alpha = 0f
            addView(text("TailSend", 17f, R.color.fg, true), FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            addView(View(context).apply { setBackgroundColor(color(R.color.line)) },
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, dp(1) / 2), Gravity.BOTTOM))
        }
        scroll.setOnScrollChangeListener { _, _, y, _, _ ->
            val t = ((y - dp(36)).toFloat() / dp(24)).coerceIn(0f, 1f)
            topBar.alpha = t
            bigTitle.alpha = 1f - t * 0.6f
        }
        val root = FrameLayout(this).apply {
            fitsSystemWindows = true
            addView(scroll)
            addView(topBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48), Gravity.TOP))
        }
        setContentView(root)
        askPermissions()
        TailService.start(this)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    /** 悬浮球面板里点了“选文件发送”：直接打开选文件。 */
    private fun handleIntent(intent: Intent?) {
        val key = intent?.getStringExtra(EXTRA_PICK) ?: return
        intent.removeExtra(EXTRA_PICK)
        if (key.isNotEmpty()) pick(key, "*/*")
    }

    override fun onResume() {
        super.onResume()
        visible = true
        app.uiVisible = true
        away = false
        app.listen(listener)
        app.extra?.resume(this)
        app.refreshNetwork()
        Thread { app.engine.refresh() }.start()
        TailService.start(this) // 刚给了悬浮窗权限回来，要把球显示出来
        app.main.post(tick)
        app.requests.values.firstOrNull { !app.ballTakes(it.optString("fingerprint")) }?.let { askRequest(it) }
    }

    override fun onPause() {
        visible = false
        app.uiVisible = false
        app.extra?.pause(this)
        app.unlisten(listener)
        app.main.removeCallbacks(tick)
        super.onPause()
    }

    private fun askPermissions() {
        val want = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            want += Manifest.permission.POST_NOTIFICATIONS
            want += Manifest.permission.READ_MEDIA_IMAGES
            want += Manifest.permission.READ_MEDIA_VIDEO
        } else want += Manifest.permission.READ_EXTERNAL_STORAGE
        val missing = want.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    // ---------- 整页：按块更新 ----------
    private fun render() {
        if (!visible) return
        val specs = mutableListOf<Spec>()
        if (app.balls.isNotEmpty() && !Settings.canDrawOverlays(this)) specs += Spec("perm", "perm") { permSection() }
        val st = app.status()
        specs += Spec("net", st.toString() + app.control) { networkSection(st) }

        val items = app.transfers()
        if (items.isNotEmpty()) specs += Spec("transfers", "t") {
            (transfers.parent as? ViewGroup)?.removeView(transfers)
            section("传输") { addView(transfers, matchWrap()) }
        }

        val devs = app.devices()
        val gone = app.balls.filter { b -> devs.none { b.matches(it) } }.map { Dev(it.key, it.name, "", "", false, false, it.favHost, emptyList()) }
        val all = devs + gone
        specs += Spec("devices", all.joinToString { "${it.key}${it.alias}${it.model}${it.online}${it.vias}${it.favorite}${app.ballOf(it) != null}${app.nickOf(it)?.json()}" } + app.hideOffline) { devicesSection(all) }

        val groups = app.history.map { group(it) }.toSet()
        if (histFilter != null && histFilter !in groups) histFilter = null
        val matched = app.history.filter { histFilter == null || group(it) == histFilter }
        val hist = matched // 最多 80 条，全放进内嵌滚动里
        specs += Spec("received", "$histFilter ${matched.size} ${groups.size} " + hist.joinToString { it.uri + it.time + ago(it.time) }) { receivedSection(hist, matched.size) }
        specs += Spec("settings", listOf(app.alias, app.pin.isEmpty(), app.autoMode, app.balls.size, app.lan, app.control, app.hostname, app.autoCopy, app.panelHours, batteryFree(), app.keepAlive, app.hideOffline, app.miniBall, ShotAccess.enabled(this),
            app.extra?.settingsSig()).toString()) { settingsSection() }

        // 不要了的块：收起（有过渡）
        val keys = specs.map { it.key }.toSet()
        holders.keys.filter { it !in keys }.forEach { body.removeView(holders.remove(it)!!.box) }

        if (first) body.layoutTransition = null
        for ((i, s) in specs.withIndex()) {
            val h = holders[s.key]
            if (h == null) {
                val box = FrameLayout(this).apply { addView(s.build()) }
                holders[s.key] = Holder(box, s.sig)
                body.addView(box, 1 + i, matchWrap(dp(if (s.key == "perm" || i == 0) 6 else 28)))
                if (first) box.enter(40L * (i + 1))
            } else if (h.sig != s.sig) {
                h.sig = s.sig
                h.box.removeAllViews()
                h.box.addView(s.build())
            }
        }
        transfers.update(items)
        if (first) {
            first = false
            bigTitle.enter(0)
            body.layoutTransition = springTransition()
        }
    }

    private fun permSection() = section(footer = "悬浮球要“显示在其他应用上层”的权限才能出现。") {
        addView(row("允许悬浮球显示", titleColor = R.color.accent, chevron = true) { openOverlaySettings() })
    }

    // ---------- 网络 ----------
    private fun icon(res: Int, bg: Int) = ImageView(this).apply {
        setImageResource(res)
        setColorFilter(0xFFFFFFFF.toInt())
        setPadding(dp(6), dp(6), dp(6), dp(6))
        background = rounded(bg, 8)
    }

    private fun networkSection(st: JSONObject) = section("网络", divider = 58) {
        val state = st.optString("state")
        val (title, colorRes) = when (state) {
            "running" -> "tailnet 已连接" to R.color.good
            "starting" -> "tailnet 连接中…" to R.color.warn
            "login" -> "tailnet 要登录" to R.color.warn
            "approval" -> "等管理员批准这台设备" to R.color.warn
            "stopped" -> "tailnet 断开了" to R.color.bad
            else -> "tailnet 没连" to R.color.muted
        }
        val sub = when (state) {
            "running" -> "${st.optString("name")} · ${st.optString("ip")}"
            "stopped" -> st.optString("error").ifEmpty { null }
            "approval" -> "在 Headscale 里批准后自动连上"
            else -> null
        }
        addView(row(title, sub, value = app.control.ifEmpty { "Tailscale 官方" }.removePrefix("https://"), leading = icon(R.drawable.ic_send, color(colorRes))))
        val lanErr = st.optString("lanError")
        val lanOn = st.optBoolean("lan")
        addView(row("局域网", if (lanErr.isNotEmpty()) lanErr else if (lanOn) "在 53317 端口接收，组播发现开着" else null,
            value = if (lanOn) "开" else "关", leading = icon(R.drawable.ic_wifi, color(if (lanErr.isNotEmpty()) R.color.bad else if (lanOn) R.color.accent else R.color.muted))))

        fun act(label: String, destructive: Boolean = false, run: () -> Unit) =
            addView(row(label, titleColor = if (destructive) R.color.bad else R.color.accent, onClick = run))
        when (state) {
            "login" -> {
                val url = st.optString("authURL")
                if (url.isNotEmpty()) android.util.Log.i(TailApp.TAG, "登录链接：$url") // 方便用 adb 拿到
                if (url.isNotEmpty()) act("打开登录页") { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                if (url.isNotEmpty()) act("复制登录链接") { copy(url) }
                act("用登录密钥登录") { askKey() }
            }
            "running", "starting", "approval" -> act("断开", destructive = true) { Thread { app.engine.disconnect() }.start() }
            else -> {
                act("连接") { if (app.control.isEmpty() && !app.engine.registered()) askControl { app.connect() } else app.connect() }
                act("用登录密钥登录") { askKey() }
            }
        }
    }

    private fun askKey() = prompt("登录密钥", "Headscale 上 preauthkeys create 得到的；只用一次，不保存", "", password = true) { key ->
        if (app.control.isEmpty()) askControl { app.connect(key) } else app.connect(key)
    }

    private fun askControl(then: () -> Unit) = prompt("Headscale 地址", "https://你的-headscale:端口（留空用 Tailscale 官方）", app.control) {
        app.control = it
        then()
    }

    // ---------- 设备 ----------
    private fun devicesSection(all: List<Dev>) = section("设备",
        footer = if (all.isEmpty()) "还没找到设备。局域网里开着 LocalSend 的会自动出现；tailnet 里的连上后会自动找；也可以手动添加。"
        else "点设备可以发东西，或者给它开一个悬浮球：把文件拖到球上就直接发过去。",
        divider = 68,
    ) {
        for (d in all) addView(deviceRow(d, app.ballOf(d) != null, app.nickOf(d), app.hideOffline) { deviceMenu(d) })
        addView(row("刷新", titleColor = R.color.accent) { Thread { app.engine.refresh() }.start(); app.toast("正在找…") })
        addView(row("手动添加设备…", titleColor = R.color.accent) { addDevice() })
    }

    private fun deviceMenu(d: Dev) {
        val ball = app.ballOf(d)
        val name = app.titleOf(d)
        val acts = mutableListOf(
            Action("发送文件") { pick(d.key, "*/*") },
            Action("发送照片或视频") { pick(d.key, "image/*", "video/*") },
            Action("发送文字") { prompt("发给 $name", "要发的文字", "", multiline = true) { if (it.isNotEmpty()) app.sendText(d.key, it) } },
            Action("发送剪贴板里的内容") { sendClipboard(d) },
        )
        if (ball == null) acts += Action("显示悬浮球") { showBall(d) }
        acts += Action("改名…") { rename(d) }
        if (ball != null) acts += Action("关掉悬浮球", destructive = true) { app.setBall(d, false); render() }
        if (d.favorite) acts += Action("从手动添加里删掉", destructive = true) { app.removeFavorite(d.favHost); render() }
        val sub = listOfNotNull(d.model.ifEmpty { null }, if (d.online) d.vias.joinToString(" · ") { viaLabel(it) }.ifEmpty { null } else "离线").joinToString(" · ")
        actionSheet(name, sub.ifEmpty { null }, acts)
    }

    private fun showBall(d: Dev) {
        app.setBall(d, true)
        if (!Settings.canDrawOverlays(this)) askOverlay()
        render()
    }

    /** 设置里点“悬浮球”：说清楚在哪开，也可以直接在这里给还没开的设备打开。 */
    private fun ballHelp() {
        val rest = app.devices().filter { app.ballOf(it) == null }.sortedByDescending { it.online }.take(6)
        val how = "每台设备一个球，把文件拖到球上就发给它。在上面的设备列表里点一台设备，选“显示悬浮球”就打开了。"
        actionSheet("悬浮球", how + when {
            rest.isNotEmpty() -> "\n也可以直接在这里打开："
            app.balls.isEmpty() -> "\n现在还没找到设备，先在那台设备上打开 TailSend 或 LocalSend。"
            else -> ""
        }, rest.map { d -> Action("显示 ${app.titleOf(d)} 的球" + if (d.online) "" else "（离线）") { showBall(d) } }, cancel = if (rest.isEmpty()) "知道了" else "取消")
    }

    /** 改显示名和简称（简称最多 4 个字；都留空恢复自动）。 */
    private fun rename(d: Dev) {
        val n = app.nickOf(d) ?: Nick()
        val own = d.alias.ifEmpty { d.favHost }
        val title = styleField(EditText(this)).apply { hint = own; setText(n.title) }
        val label = styleField(EditText(this)).apply { hint = "简称（最多 6 个字，空了用显示名）"; setText(n.label) }
        var icon = n.icon
        val box = vertical {
            addView(title, matchWrap())
            addView(label, matchWrap(dp(8)))
            addView(text("图标", 12f, R.color.muted), matchWrap(dp(12)))
            addView(iconPicker(icon) { icon = it }, matchWrap(dp(6)))
        }
        alert("改名", "全部留空 = 恢复自动", box, listOf(Action("取消"), Action("好", bold = true) {
            app.setNick(d.key, Nick(title.text.toString().trim(), label.text.toString().trim().take(6), n.color, icon))
            render()
        }))
    }

    private fun LinearLayout.item2(title: String, sub: String, value: String, onClick: () -> Unit) =
        addView(row(title, sub, value = value, chevron = true, onClick = onClick))

    /** 无障碍截图：说清楚只用来截图，然后去系统的无障碍设置里打开。 */
    private fun shotAccess(on: Boolean) {
        // 先试直接打开这一项的页面（新系统有）；不行就打开无障碍列表，并请系统高亮这一项
        val me = android.content.ComponentName(this, ShotAccess::class.java).flattenToString()
        fun open() {
            try {
                startActivity(Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS").putExtra(Intent.EXTRA_COMPONENT_NAME, me))
                return
            } catch (_: Exception) {}
            try {
                startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .putExtra(":settings:fragment_args_key", me)
                    .putExtra(":settings:show_fragment_args", Bundle().apply { putString(":settings:fragment_args_key", me) }))
            } catch (e: Exception) { app.toast("打不开无障碍设置") }
        }
        if (on) { open(); return }
        alert("截图不用每次确认",
            "在接下来的“无障碍”设置里找到“TailSend 截图”并打开（华为在最下面的“已安装的服务”里，小米在“已下载的应用”里）。" +
                "系统会提示这是敏感权限；它只用来截屏，不读屏幕上的文字，也不监听你的操作。\n\n" +
                "如果开关是灰的、点不动：先到 应用信息 → 右上角 ⋮ → “允许受限制的设置”，再回来打开。",
            actions = listOf(Action("取消"), Action("去打开", bold = true) { open() }))
    }

    private fun batteryFree() = getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    /**
     * 华为的“清理后台”会强行停掉没上锁的应用（前台服务也挡不住），悬浮球跟着消失，开机自启也会失效。
     * 这些只能用户自己在系统里放行：这里把入口直接打开。
     */
    private fun keepAlive() = actionSheet("保持后台运行",
        "华为默认会在划掉卡片、清理后台时强行关掉应用，悬浮球也跟着消失。\n" +
            "1. 应用信息 → 耗电详情 → 启动管理：关掉“自动管理”，三项都打开（最关键）\n" +
            "2. 在最近任务里把 TailSend 的卡片往下拉上锁，“一键清理”就不会关它\n" +
            "3. 不限制电池优化",
        listOf(
            // 华为的启动管理页不让别的应用直接打开，只能从应用信息进去
            Action("打开应用信息") { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) },
            Action(if (batteryFree()) "不限制电池优化 ✓" else "不限制电池优化") {
                if (batteryFree()) return@Action
                @SuppressLint("BatteryLife")
                val req = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                try { startActivity(req) } catch (e: Exception) { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            },
        ))

    private fun askOverlay() = alert("允许悬浮球显示", "悬浮球要“显示在其他应用上层”的权限，在接下来的页面里打开 TailSend。",
        actions = listOf(Action("以后"), Action("去开启", bold = true) { openOverlaySettings() }))

    private fun openOverlaySettings() = startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))

    private fun sendClipboard(d: Dev) {
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        if (clip == null || clip.itemCount == 0) { app.toast("剪贴板是空的"); return }
        val uris = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
        if (uris.isNotEmpty()) app.sendUris(d.key, uris)
        else {
            val text = clip.getItemAt(0).coerceToText(this)?.toString().orEmpty()
            if (text.isNotEmpty()) app.sendText(d.key, text) else app.toast("剪贴板是空的")
        }
    }

    private fun pick(key: String, vararg types: String) {
        sendTo = key
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(if (types.size == 1) types[0] else "*/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        if (types.size > 1) intent.putExtra(Intent.EXTRA_MIME_TYPES, types)
        away = true
        startActivityForResult(intent, PICK)
    }

    @Deprecated("Activity 自带的就够用")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (app.extra?.result(this, requestCode, resultCode) == true) return
        if (requestCode != PICK || resultCode != RESULT_OK || data == null) return
        val uris = mutableListOf<Uri>()
        data.clipData?.let { c -> for (i in 0 until c.itemCount) uris += c.getItemAt(i).uri }
        data.data?.let { if (it !in uris) uris += it }
        if (uris.isNotEmpty() && sendTo.isNotEmpty()) app.sendUris(sendTo, uris)
    }

    private fun addDevice() {
        val name = styleField(EditText(this)).apply { hint = "名字，比如 我的 Mac" }
        val host = styleField(EditText(this)).apply { hint = "tailnet IP 或名字"; inputType = InputType.TYPE_TEXT_VARIATION_URI }
        val port = styleField(EditText(this)).apply { hint = "端口（默认 53317）"; inputType = InputType.TYPE_CLASS_NUMBER }
        val box = vertical {
            addView(name, matchWrap())
            addView(host, matchWrap(dp(8)))
            addView(port, matchWrap(dp(8)))
        }
        alert("手动添加设备", "填 IP 或 tailnet 里的名字，比如 100.64.0.2 或 my-laptop", box, listOf(Action("取消"), Action("添加", bold = true) {
            val h = host.text.toString().trim()
            if (h.isNotEmpty()) app.addFavorite(name.text.toString().trim().ifEmpty { h }, h, port.text.toString().toIntOrNull() ?: 53317)
            render()
        }))
    }

    // ---------- 收到的 ----------
    /** 历史按谁发的分组：有指纹按指纹，旧数据按名字。 */
    private fun group(r: Received) = r.fp.ifEmpty { "from:" + r.from }

    /** 收到的 = 完整历史：上面一排按设备筛选，下面分批显示。 */
    private fun receivedSection(hist: List<Received>, total: Int): View = vertical {
        val senders = LinkedHashMap<String, String>() // 分组 → 显示的名字（最新的那条的名字）
        for (r in app.history) senders.putIfAbsent(group(r), r.from.ifEmpty { "未知" })
        if (senders.size > 1) addView(android.widget.HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(horizontal {
                setPadding(dp(4), 0, dp(4), dp(10))
                fun pill(label: String, key: String?) = addView(text(label, 13f, if (histFilter == key) R.color.card else R.color.fg, histFilter == key).apply {
                    if (histFilter == key) setTextColor(0xFFFFFFFF.toInt())
                    background = rounded(if (histFilter == key) color(R.color.accent) else color(R.color.card), 16)
                    setPadding(dp(14), dp(7), dp(14), dp(7))
                    setOnClickListener { histFilter = key; histScrollY = 0; render() }
                    pressEffect()
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
                pill("全部", null)
                for ((k, name) in senders) pill(name, k)
            })
        }, matchWrap())
        addView(historyList(hist, total), matchWrap())
    }

    private fun historyList(hist: List<Received>, total: Int) = section(if (app.history.size > 1) "收到的 · ${total} 条" else "收到的",
        footer = if (hist.isEmpty()) "还没收到东西。图片存在 Pictures/TailSend，其他文件在 Download/TailSend。"
        else "点一下打开（文字是复制），长按可以从历史里删掉。悬浮球面板只显示最近的，这里是全部。",
        divider = 0,
    ) {
        // 列表放进一个限高的内嵌滚动区，不把整页拉得很长；滚到头会接着滚外面的页面
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val line = android.graphics.drawable.GradientDrawable().apply { setColor(color(R.color.line)); setSize(1, maxOf(1, dp(1) / 2)) }
            dividerDrawable = android.graphics.drawable.InsetDrawable(line, dp(72), 0, 0, 0)
            showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
        }
        val maxH = minOf(dp(400), (resources.displayMetrics.heightPixels * 0.45f).toInt())
        if (hist.isNotEmpty()) addView(object : ScrollView(context) {
            override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST))
        }.apply {
            isNestedScrollingEnabled = true
            overScrollMode = View.OVER_SCROLL_NEVER
            scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
            addView(list)
            setOnScrollChangeListener { _, _, y, _, _ -> histScrollY = y }
            post { scrollTo(0, histScrollY) }
        })
        for (item in hist) {
            val icon = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = rounded(color(R.color.fill), 8)
                clipToOutline = true
            }
            if (item.isImage) thumb(item.uri, icon) else {
                icon.setImageResource(if (item.text != null) R.drawable.ic_clip else R.drawable.ic_doc)
                icon.setColorFilter(color(R.color.accent))
                icon.setPadding(dp(10), dp(10), dp(10), dp(10))
            }
            val meta = listOfNotNull(item.from, if (item.text == null) size(item.size) else "文字", ago(item.time)).joinToString(" · ")
            val r = row(item.text ?: item.name, meta, leading = icon, leadingSize = 44) {
                if (item.text != null) copy(item.text) else app.openItem(this@MainActivity, item)
            }
            r.setOnLongClickListener {
                actionSheet(item.text?.take(60) ?: item.name, null, listOf(
                    Action(if (item.text != null) "复制" else "打开") { if (item.text != null) copy(item.text) else app.openItem(this@MainActivity, item) },
                    Action("从历史里删掉（文件不删）", destructive = true) { app.removeHistory(item); render() },
                ))
                true
            }
            list.addView(r)
        }
        if (hist.isNotEmpty()) {
            // 筛选了某台设备时只清它的
            val who = histFilter?.let { f -> app.history.firstOrNull { group(it) == f }?.from?.ifEmpty { null } ?: "未知" }
            val label = if (who == null) "清空全部记录" else "清空 $who 的记录"
            addView(row(label, titleColor = R.color.bad) {
                alert("$label？", "共 $total 条，只删记录，收到的文件和图片还在相册、Download 里。", actions = listOf(
                    Action("取消"),
                    Action("清空", destructive = true) {
                        val f = histFilter
                        app.clearHistory { f == null || group(it) == f }
                        histFilter = null; histScrollY = 0
                        app.dispatch(JSONObject().put("type", "panel")) // 悬浮球面板跟着刷新
                        render()
                    },
                ))
            })
        }
    }

    private fun thumb(uri: String, into: ImageView) {
        thumbs[uri]?.let { into.setImageBitmap(it); return }
        Thread {
            val bmp = try { contentResolver.loadThumbnail(Uri.parse(uri), Size(160, 160), null) } catch (e: Exception) { null }
            if (bmp != null) app.main.post {
                thumbs[uri] = bmp
                into.alpha = 0f
                into.setImageBitmap(bmp)
                into.animate().alpha(1f).setDuration(220).start()
            }
        }.start()
    }

    // ---------- 设置 ----------
    private fun settingsSection() = section("设置", footer = "TailSend ${BuildConfigName()} · 兼容 LocalSend 协议") {
        fun item(title: String, value: String, onClick: () -> Unit) = addView(row(title, value = value, chevron = true, onClick = onClick))
        item("设备名", app.alias) { prompt("设备名", "别人的 LocalSend 里显示的名字", app.alias) { app.alias = it.ifEmpty { app.defaultAlias }; render() } }
        item("PIN", if (app.pin.isEmpty()) "不需要" else "已设置") { prompt("PIN", "别人发给你时要先输入；留空不要", app.pin) { app.pin = it; render() } }
        val modes = listOf("off" to "每次都问", "tailnet" to "仅 tailnet 来的", "all" to "谁发都收")
        item("自动接收", modes.first { it.first == app.autoMode }.second) {
            actionSheet("自动接收", "不弹窗直接收下。在 tailnet 上见过的设备，从局域网来也算。", modes.map { (k, label) ->
                Action(if (k == app.autoMode) "$label ✓" else label, bold = k == app.autoMode) { app.autoMode = k; render() }
            })
        }
        item("悬浮球", if (app.balls.isEmpty()) "没开" else "${app.balls.size} 个") { ballHelp() }
        item("悬浮球样式", if (app.miniBall) "小圆点" else "标准") {
            actionSheet("悬浮球样式", "小圆点很小、颜色很浅，没有图标和名字。" + (app.extra?.dotHint?.ifEmpty { null } ?: "点一下、长按、拖文件上去都和标准的一样。"),
                listOf(false to "标准", true to "小圆点").map { (k, label) ->
                    Action(if (k == app.miniBall) "$label ✓" else label, bold = k == app.miniBall) { app.miniBall = k; render() }
                })
        }
        addView(row("离线设备的球先藏起来", if (app.hideOffline) "离线超过 20 秒就藏起来，在线了再出现" else "一直显示，离线时变淡",
            trailing = toggle(app.hideOffline) { app.hideOffline = it; render() }))
        if (Build.VERSION.SDK_INT >= 30) {
            val on = ShotAccess.enabled(this@MainActivity)
            item2("截图不用每次确认", if (on) "已开启：截图不再弹“共享屏幕”" else "打开 TailSend 的无障碍截图，悬浮球截图就不用每次点“允许”",
                if (on) "已开启" else "去开启") { shotAccess(on) }
        }
        addView(row("常驻后台", if (app.keepAlive) "划掉 App、开机后也在后台收发，悬浮球一直在" else "从最近任务划掉 App 就完全退出，开机也不自动启动",
            trailing = toggle(app.keepAlive) { app.keepAlive = it; render() }))
        if (app.keepAlive) item("防止被系统清理", if (batteryFree()) "电池已不限制" else "去设置") { keepAlive() }
        addView(row("自己设备的文字自动复制", "经 tailnet 来的，或在信任表里的设备发来的文字直接写进剪贴板",
            trailing = toggle(app.autoCopy) { app.autoCopy = it }))
        addView(row("收到的图片放进剪贴板", trailing = toggle(app.copyImages) { app.copyImages = it }))
        addView(row("收到的文件放进剪贴板", trailing = toggle(app.copyFiles) { app.copyFiles = it }))
        val spans = listOf(1 to "1 小时", 6 to "6 小时", 24 to "24 小时", 72 to "3 天", 168 to "7 天")
        item("悬浮球面板里显示", spans.firstOrNull { it.first == app.panelHours }?.second ?: "${app.panelHours} 小时") {
            actionSheet("悬浮球面板里显示多久的", "更早的只在这里的“收到的”里能看到", spans.map { (h, label) ->
                Action(if (h == app.panelHours) "$label ✓" else label, bold = h == app.panelHours) { app.panelHours = h; app.dispatch(JSONObject().put("type", "panel")); render() }
            })
        }
        app.extra?.settings(this@MainActivity, this)
        addView(row("局域网", "在 Wi-Fi 里和 LocalSend 互相发现、收发", trailing = toggle(app.lan) { app.lan = it; app.main.postDelayed({ render() }, 600) }))
        item("Headscale 地址", app.control.ifEmpty { "Tailscale 官方" }.removePrefix("https://")) { askControl { } }
        item("tailnet 里的名字", app.hostname) { prompt("tailnet 里的名字", "下次登录时生效", app.hostname) { app.hostname = it } }
        item("本机指纹", app.engine.fingerprint().take(12) + "…") { copy(app.engine.fingerprint()) }
        addView(row("退出 tailnet 登录", titleColor = R.color.bad) {
            alert("退出 tailnet 登录？", "删掉这台设备的 tailnet 登录信息，下次要重新登录。", actions = listOf(
                Action("取消"), Action("退出", destructive = true) { Thread { app.engine.forget() }.start(); render() },
            ))
        })
    }

    private fun BuildConfigName() = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { "" }

    // ---------- 收文件请求 ----------
    private fun askRequest(ev: JSONObject) {
        if (!visible) return
        val id = ev.optString("id")
        if (!app.requests.containsKey(id) || !asked.add(id)) return
        if (app.ballTakes(ev.optString("fingerprint"))) return // 交给这台设备的悬浮球
        val files = ev.optJSONArray("files")
        val count = files?.length() ?: 0
        val names = (0 until minOf(count, 12)).joinToString("\n") {
            val f = files!!.getJSONObject(it); "${f.optString("name")}（${size(f.optLong("size"))}）"
        } + if (count > 12) "\n…还有 ${count - 12} 个" else ""
        alert("${ev.optString("from")} 要发给你", names, actions = listOf(
            Action("拒绝") { app.respond(id, false); render() },
            Action("接收", bold = true) { app.respond(id, true); render() },
        ))
    }

    private fun copy(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("TailSend", text))
        app.toast("已复制：${preview(text)}")
    }

    companion object {
        private const val PICK = 7
        const val EXTRA_PICK = "pickFor"
    }
}
