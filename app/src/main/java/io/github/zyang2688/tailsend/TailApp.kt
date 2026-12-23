package io.github.zyang2688.tailsend

import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import java.io.File
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import io.github.zyang2688.tailsend.core.Core
import io.github.zyang2688.tailsend.core.Engine
import io.github.zyang2688.tailsend.core.Platform
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.NetworkInterface

/** 收到的一样东西：文件（uri）或一条文字消息（text）。fp 是发送方指纹（旧数据没有，是空串）。 */
data class Received(
    val uri: String, val name: String, val mime: String, val size: Long,
    val from: String, val time: Long, val text: String?, val fp: String = "",
    /** 在悬浮球面板里点了 ×：面板不再显示，历史里还在。 */
    val hidden: Boolean = false,
) {
    val isImage get() = text == null && mime.startsWith("image/")
    fun json() = JSONObject().put("uri", uri).put("name", name).put("mime", mime).put("size", size)
        .put("from", from).put("time", time).put("text", text ?: JSONObject.NULL).put("fp", fp).put("hidden", hidden)

    companion object {
        fun from(o: JSONObject) = Received(
            o.optString("uri"), o.optString("name"), o.optString("mime"), o.optLong("size"),
            o.optString("from"), o.optLong("time"), if (o.isNull("text")) null else o.optString("text"), o.optString("fp"),
            o.optBoolean("hidden"),
        )
    }
}

/**
 * 一台设备的悬浮球设置。key 是设备的 key（指纹；手动加的设备没连上前是 fav:主机），
 * favHost 记着手动加的主机，key 从 fav:主机 变成指纹时靠它认出来。
 * right/y 是位置：贴哪边、球心在屏幕高度的几分之几（y < 0 表示还没放过）。
 */
class BallConf(
    val id: String, var key: String, var name: String, var favHost: String,
    var label: String = "", var right: Boolean = true, var y: Float = -1f,
    /** 旧版的颜色（已不用，只为搬到 Nick）。 */
    var color: Int = 0,
    /** 圆心位置占屏幕宽的比例；-1 = 旧版，按 right 贴边。y 是圆心占屏幕高的比例。 */
    var x: Float = -1f,
) {
    fun json() = JSONObject().put("id", id).put("key", key).put("name", name).put("favHost", favHost)
        .put("label", label).put("right", right).put("y", y.toDouble()).put("color", color).put("x", x.toDouble())

    /** 这台设备的发送事件（device 字段）、收到的事件（fingerprint 字段）是不是它的。 */
    fun owns(key: String): Boolean = key.isNotEmpty() && (key.equals(this.key, true) ||
        favHost.isNotEmpty() && key.equals("fav:" + favHost.lowercase(), true))

    fun matches(dev: Dev) = owns(dev.key) || favHost.isNotEmpty() && dev.favHost.equals(favHost, true)

    companion object {
        fun from(o: JSONObject) = BallConf(
            o.optString("id"), o.optString("key"), o.optString("name"), o.optString("favHost"),
            o.optString("label"), o.optBoolean("right", true), o.optDouble("y", -1.0).toFloat(), o.optInt("color"),
            o.optDouble("x", -1.0).toFloat(),
        )
    }
}

/** 给设备起的名字：显示名、球上的简称、颜色（空/0 = 自动）。和球分开存，关掉球也还在。 */
class Nick(var title: String = "", var label: String = "", var color: Int = 0, var icon: String = "") {
    val empty get() = title.isEmpty() && label.isEmpty() && color == 0 && icon.isEmpty()
    fun json() = JSONObject().put("title", title).put("label", label).put("color", color).put("icon", icon)
    companion object {
        fun from(o: JSONObject) = Nick(o.optString("title"), o.optString("label"), o.optInt("color"), o.optString("icon"))
    }
}

/** 一台可以发给它的设备（Go 那边 Devices() 的一项）。 */
data class Dev(val key: String, val alias: String, val model: String, val type: String, val online: Boolean, val favorite: Boolean, val favHost: String, val vias: List<String>) {
    companion object {
        fun list(text: String): List<Dev> {
            val arr = try { JSONArray(text) } catch (e: Exception) { JSONArray() }
            return (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val addrs = o.optJSONArray("addresses") ?: JSONArray()
                Dev(
                    o.optString("key"), o.optString("alias"), o.optString("deviceModel"), o.optString("deviceType"),
                    o.optBoolean("online"), o.optBoolean("favorite"), o.optString("favHost"),
                    (0 until addrs.length()).map { addrs.getJSONObject(it).optString("via") }.distinct(),
                )
            }
        }
    }
}

/** 整个 App 一份：Go 核心（LocalSend 收发 + 内置 Tailscale）、设置、网络变化、事件。 */
class TailApp : Application(), Platform {
    lateinit var engine: Engine
        private set
    lateinit var prefs: SharedPreferences
        private set
    val main = Handler(Looper.getMainLooper())

    private val listeners = mutableSetOf<(JSONObject) -> Unit>()
    fun listen(l: (JSONObject) -> Unit) { listeners += l }
    fun unlisten(l: (JSONObject) -> Unit) { listeners -= l }

    /** 等用户决定的收文件请求：id → 事件。 */
    val requests = linkedMapOf<String, JSONObject>()
    /** 进行中的发送：id → 最近一次事件。 */
    val sends = linkedMapOf<String, JSONObject>()
    /** 本机编的版本才有的额外功能（见 Extra）。 */
    val extra: Extra? by lazy { Extra.load() }
    /** 主界面开着。 */
    @Volatile var uiVisible = false
    /** 正在收或发。 */
    fun busy() = receiving != null || sends.values.any { it.optString("state") !in setOf("done", "failed", "canceled") }
    /** 正在收的：最近一次 receive 事件。 */
    var receiving: JSONObject? = null
        private set
    val history = mutableListOf<Received>()
    /** 开了悬浮球的设备，按打开的先后。 */
    val balls = mutableListOf<BallConf>()

    @Volatile private var route = ""
    @Volatile private var network: Network? = null
    private var moved = false
    private var waiting = false
    private var multicast: WifiManager.MulticastLock? = null
    private val networkChanged = Runnable {
        val rebind = moved
        moved = false
        Thread { engine.networkChanged(route, rebind) }.start()
    }

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences("tail", MODE_PRIVATE)
        loadHistory()
        loadBalls()
        engine = Core.newEngine(filesDir.path, this)
        pushConfig()
        multicast = getSystemService(WifiManager::class.java).createMulticastLock("tailsend").apply {
            setReferenceCounted(false)
            acquire()
        }
        watchNetwork()
        waiting = engine.registered()
        main.postDelayed({ begin() }, 1000)
        TailService.start(this)
        extra?.start(this)
    }

    // ---------- 设置 ----------
    private fun str(key: String, def: String = "") = prefs.getString(key, null) ?: def
    private fun put(key: String, value: String) { prefs.edit().putString(key, value).apply(); pushConfig() }
    private fun flag(key: String, def: Boolean) = prefs.getBoolean(key, def)
    private fun putFlag(key: String, value: Boolean) { prefs.edit().putBoolean(key, value).apply(); pushConfig() }

    /** 别人那里显示的默认名字：系统设置里的设备名（“Xiaomi 15 Pro”），没有才用厂商 + 型号代码。 */
    val defaultAlias get() = systemDeviceName() ?: (Build.MANUFACTURER.replaceFirstChar { it.uppercase() } + " " + Build.MODEL).trim()

    /**
     * 系统里给人看的设备名。小米的 device_name 是“Xiaomi 15 Pro”；鸿蒙的 device_name 只是型号代码“MRO-W00”，
     * 它自己的名字在 unified_default_device_name（“MatePad Pro”）。用户改过的显示名带华为账号 ID，不用。
     */
    private fun systemDeviceName(): String? {
        fun global(key: String) = try { Settings.Global.getString(contentResolver, key)?.trim()?.ifEmpty { null } } catch (e: Exception) { null }
        val name = global(Settings.Global.DEVICE_NAME)
        if (name != null && !name.equals(Build.MODEL, ignoreCase = true)) return name
        return global("unified_default_device_name") ?: name
    }
    var alias: String get() = str("alias", defaultAlias); set(v) = put("alias", v.trim())
    var pin: String get() = str("pin"); set(v) = put("pin", v.trim())
    /** 自动接收：off 每次问；tailnet 只对经 tailnet 来的不问；all 谁发都收。 */
    var autoMode: String get() = str("autoMode", "tailnet"); set(v) = put("autoMode", v)
    var lan: Boolean get() = flag("lan", true); set(v) = putFlag("lan", v)
    /** 自己的设备发来的文字自动写进剪贴板。 */
    var autoCopy: Boolean get() = flag("autoCopy", true); set(v) = putFlag("autoCopy", v)
    /** 收到图片 / 文件后放进剪贴板。 */
    var copyImages: Boolean get() = flag("copyImages", true); set(v) = putFlag("copyImages", v)
    var copyFiles: Boolean get() = flag("copyFiles", true); set(v) = putFlag("copyFiles", v)
    /**
     * 常驻后台：开着时划掉 App、开机后都在后台收发，悬浮球一直在；
     * 关掉后从最近任务划掉 App 就整个退出，开机也不自启（直接停用开机广播接收器）。
     */
    var keepAlive: Boolean
        get() = flag("keepAlive", true)
        set(v) {
            putFlag("keepAlive", v)
            packageManager.setComponentEnabledSetting(android.content.ComponentName(this, BootReceiver::class.java),
                if (v) android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT else android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                android.content.pm.PackageManager.DONT_KILL_APP)
        }
    /** 离线设备的球先藏起来（离线超过 20 秒），在线了再出现；关掉就一直显示、离线变淡。 */
    var hideOffline: Boolean
        get() = flag("hideOffline", true)
        set(v) { putFlag("hideOffline", v); dispatch(JSONObject().put("type", "balls")) }
    /** 悬浮球样式：小圆点（很小、浅色、没有图标和名字），关掉就是标准的。 */
    var miniBall: Boolean
        get() = flag("miniBall", false)
        set(v) { putFlag("miniBall", v); dispatch(JSONObject().put("type", "balls")) }
    /** 悬浮球面板里显示多久以内收到的（小时；0 = 全部）。 */
    var panelHours: Int get() = prefs.getInt("panelHours", 24); set(v) { prefs.edit().putInt("panelHours", v).apply() }
    var control: String get() = str("control"); set(v) = put("control", v.trim())
    /**
     * tailnet 里的默认名字：设备名-tailsend。一台设备上可能还有 Hub、Tailscale 的节点，名字后缀标出是哪个 App。
     * 优先用系统设置里的设备名（小米是“Xiaomi 15 Pro”，Build.MODEL 只是 2410DPN6CC 这种型号代码）。
     */
    private fun defaultHostname(): String {
        fun slug(s: String?) = (s ?: "").lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40)
        val named = slug(systemDeviceName())
        return named.ifEmpty { slug(Build.MODEL) }.ifEmpty { "android" } + "-tailsend"
    }

    var hostname: String
        get() {
            prefs.getString("hostname", null)?.let { return it }
            // 第一次用到就定下来存好，之后不再变。tsnet 目录已经有了 = 旧版本登录过（比如平板的 mro-w00-tailsend），沿用按型号起的旧名字
            val name = if (File(filesDir, "tsnet").exists())
                Build.MODEL.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40).ifEmpty { "android" } + "-tailsend"
            else defaultHostname()
            prefs.edit().putString("hostname", name).apply() // 这里不能用 put：它会 pushConfig，又来读 hostname
            return name
        }
        set(v) = put("hostname", v.trim())

    var favorites: JSONArray
        get() = try { JSONArray(str("favorites", "[]")) } catch (e: Exception) { JSONArray() }
        set(v) = put("favorites", v.toString())

    fun addFavorite(name: String, host: String, port: Int) {
        val list = favorites
        val cleaned = JSONArray()
        for (i in 0 until list.length()) if (!list.getJSONObject(i).optString("host").equals(host, true)) cleaned.put(list.getJSONObject(i))
        cleaned.put(JSONObject().put("name", name).put("host", host).put("port", port))
        favorites = cleaned
    }

    fun removeFavorite(host: String) {
        val list = favorites
        val cleaned = JSONArray()
        for (i in 0 until list.length()) if (!list.getJSONObject(i).optString("host").equals(host, true)) cleaned.put(list.getJSONObject(i))
        favorites = cleaned
    }

    private fun configJson() = JSONObject()
        .put("alias", alias).put("deviceModel", Build.MODEL).put("deviceType", "mobile")
        .put("pin", pin).put("autoAccept", autoMode == "all").put("autoAcceptTailnet", autoMode == "tailnet").put("lan", lan)
        .put("control", control).put("hostname", hostname).put("favorites", favorites).toString()

    fun pushConfig() {
        val cfg = configJson()
        Thread {
            try { engine.setConfig(cfg) } catch (e: Exception) { android.util.Log.w(TAG, "config", e) }
        }.start()
    }

    // ---------- tailnet ----------
    fun connect(key: String = "") {
        Thread {
            try {
                engine.setConfig(configJson()) // 先让 Go 拿到最新的 Headscale 地址，再连
                engine.connect(key)
            } catch (e: Exception) { android.util.Log.w(TAG, "connect", e) }
        }.start()
    }

    private fun begin() {
        if (!waiting) return
        waiting = false
        connect()
    }

    fun status(): JSONObject = try { JSONObject(engine.status()) } catch (e: Exception) { JSONObject() }
    fun devices(): List<Dev> = Dev.list(engine.devices())

    /** 盯着手机本来的网络（不算 VPN）：Tailscale 走它，换网时告诉 Go（照搬 hub-ui-android）。 */
    private fun watchNetwork() {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) = update(network, link.interfaceName ?: "")
            override fun onLost(network: Network) {
                if (network == this@TailApp.network) update(null, "")
            }
            private fun update(now: Network?, name: String) {
                if (now != network) moved = true
                network = now
                route = name
                if (waiting) {
                    engine.networkChanged(name, false)
                    begin()
                } else refreshNetwork()
                dispatch(JSONObject().put("type", "state"))
            }
        }
        val manager = getSystemService(ConnectivityManager::class.java)
        if (Build.VERSION.SDK_INT >= 31) {
            val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
            manager.registerBestMatchingNetworkCallback(request, callback, main)
        } else manager.registerDefaultNetworkCallback(callback, main)
    }

    fun refreshNetwork() {
        main.removeCallbacks(networkChanged)
        main.postDelayed(networkChanged, 300)
    }

    // ---------- 发送 ----------
    /**
     * 把一组 Uri 发给设备。必须在还能读这些 Uri 的时候调用（拖放回调里、分享 Intent 还在时）：
     * 这里当场打开文件描述符交给 Go，之后权限没了也照样能读。
     */
    fun sendUris(deviceKey: String, uris: List<Uri>, pin: String = ""): String? = sendFiles(deviceKey, openAll(uris), pin)

    fun openAll(uris: List<Uri>): JSONArray {
        val files = JSONArray()
        for (uri in uris) {
            val pfd = try { contentResolver.openFileDescriptor(uri, "r") } catch (e: Exception) { null } ?: continue
            files.put(JSONObject().put("name", nameOf(uri)).put("mime", mimeOf(uri)).put("size", pfd.statSize).put("fd", pfd.detachFd()))
        }
        return files
    }

    fun sendFiles(deviceKey: String, files: JSONArray, pin: String = ""): String? {
        if (files.length() == 0) return null
        return try { engine.send(deviceKey, files.toString(), pin) } catch (e: Exception) {
            closeFds(files)
            toast("发送失败：${e.message}")
            null
        }
    }

    fun closeFds(files: JSONArray) {
        for (i in 0 until files.length()) {
            val fd = files.getJSONObject(i).optInt("fd", -1)
            if (fd > 0) try { ParcelFileDescriptor.adoptFd(fd).close() } catch (_: Exception) {}
        }
    }

    fun sendText(deviceKey: String, text: String, pin: String = ""): String? =
        try { engine.sendText(deviceKey, text, pin) } catch (e: Exception) { toast("发送失败：${e.message}"); null }

    fun nameOf(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) return c.getString(0)
            }
        } catch (_: Exception) {}
        val last = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeOf(uri))
        return if (ext != null && !last.contains('.')) "$last.$ext" else last
    }

    fun mimeOf(uri: Uri): String = try { contentResolver.getType(uri) } catch (e: Exception) { null } ?: "application/octet-stream"

    fun toast(text: String) = main.post { android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_SHORT).show() }

    // ---------- 事件（Go 那边任意线程调用） ----------
    override fun onEvent(event: String) {
        val ev = try { JSONObject(event) } catch (e: Exception) { return }
        main.post { handle(ev) }
    }

    private fun handle(ev: JSONObject) {
        when (ev.optString("type")) {
            "request" -> if (!ev.optBoolean("auto")) requests[ev.getString("id")] = ev
            "receive" -> {
                val state = ev.optString("state")
                if (state == "receiving") receiving = ev else {
                    receiving = null
                    requests.remove(ev.optString("id"))
                }
            }
            "received" -> {
                val item = Received(ev.optString("uri"), ev.optString("name"), fixMime(ev.optString("mime"), ev.optString("name")),
                    ev.optLong("size"), ev.optString("from"), System.currentTimeMillis(), null, ev.optString("fingerprint"))
                addHistory(item)
                // 图片、文件：按设置放进剪贴板
                if (item.uri.isNotEmpty() && (if (item.isImage) copyImages else copyFiles)) try {
                    getSystemService(android.content.ClipboardManager::class.java)
                        .setPrimaryClip(android.content.ClipData.newUri(contentResolver, item.name, Uri.parse(item.uri)))
                    toast("已复制：${preview(item.name)}")
                } catch (e: Exception) { android.util.Log.w(TAG, "clip", e) }
            }
            "message" -> {
                addHistory(Received("", "", "text/plain", 0, ev.optString("from"), System.currentTimeMillis(), ev.optString("text"), ev.optString("fingerprint")))
                // 自己的设备（经 tailnet 来的，或在信任表里）发来的文字：直接写进剪贴板
                if (autoCopy && ev.optBoolean("trusted") && ev.optString("text").isNotEmpty()) main.post {
                    try {
                        getSystemService(android.content.ClipboardManager::class.java)
                            .setPrimaryClip(android.content.ClipData.newPlainText("TailSend", ev.optString("text")))
                        toast("已复制：${preview(ev.optString("text"))}")
                    } catch (e: Exception) { android.util.Log.w(TAG, "clip", e) }
                } else toast("${ev.optString("from")}：${preview(ev.optString("text"))}") // 别人发的文字：只提示，不动剪贴板
            }
            "devices" -> followBalls()
            "send" -> {
                val id = ev.optString("id")
                sends[id] = ev
                if (ev.optString("state") == "failed") toast("发送失败：${ev.optString("error").ifEmpty { "未知原因" }}")
                if (ev.optString("state") in setOf("done", "failed", "canceled")) main.postDelayed({ sends.remove(id); dispatch(JSONObject().put("type", "sends")) }, 4000)
            }
        }
        dispatch(ev)
    }

    fun dispatch(ev: JSONObject) { listeners.toList().forEach { it(ev) } }

    fun respond(id: String, accept: Boolean) {
        requests.remove(id)
        Thread { engine.respond(id, accept) }.start()
        dispatch(JSONObject().put("type", "requests"))
    }

    // ---------- 每台设备的悬浮球 ----------
    private fun loadBalls() {
        val arr = try { JSONArray(prefs.getString("balls", "[]")) } catch (e: Exception) { JSONArray() }
        for (i in 0 until arr.length()) BallConf.from(arr.getJSONObject(i)).takeIf { it.id.isNotEmpty() && it.key.isNotEmpty() }?.let { balls += it }
        val o = try { JSONObject(prefs.getString("nicks", "{}")!!) } catch (e: Exception) { JSONObject() }
        for (k in o.keys()) nicks[k] = Nick.from(o.getJSONObject(k))
        // 旧版把简称和颜色存在球上：搬过来
        for (b in balls) if ((b.label.isNotEmpty() || b.color != 0) && nicks[b.key] == null) nicks[b.key] = Nick("", b.label, b.color)
    }

    // ---------- 设备的名字 ----------
    val nicks = mutableMapOf<String, Nick>()

    /** 按设备 key 找名字（手动加的设备还没连上时 key 是 fav:主机）。 */
    fun nickOf(key: String, favHost: String = ""): Nick? =
        nicks[key] ?: if (favHost.isNotEmpty()) nicks["fav:" + favHost.lowercase()] else null
    fun nickOf(dev: Dev) = nickOf(dev.key, dev.favHost)
    fun nickOf(b: BallConf) = nickOf(b.key, b.favHost)

    /** 显示名：起过名字就用起的，否则用设备自己报的名字。 */
    fun titleOf(dev: Dev) = nickOf(dev)?.title?.ifEmpty { null } ?: dev.alias.ifEmpty { dev.favHost }
    fun titleOf(b: BallConf) = nickOf(b)?.title?.ifEmpty { null } ?: b.name

    /** 设备图标：自己选过就用选的，否则按 deviceType、型号、名字猜。 */
    fun iconOf(dev: Dev) = nickOf(dev)?.icon?.ifEmpty { null } ?: guessIcon(dev.type, dev.model, dev.alias.ifEmpty { dev.favHost })
    fun iconOf(b: BallConf, dev: Dev?) = nickOf(b)?.icon?.ifEmpty { null } ?: guessIcon(dev?.type ?: "", dev?.model ?: "", b.name)

    fun setNick(key: String, nick: Nick) {
        if (nick.empty) nicks.remove(key) else nicks[key] = nick
        val o = JSONObject()
        nicks.forEach { (k, v) -> o.put(k, v.json()) }
        prefs.edit().putString("nicks", o.toString()).apply()
        dispatch(JSONObject().put("type", "balls"))
    }

    fun saveBalls() {
        val arr = JSONArray()
        balls.forEach { arr.put(it.json()) }
        prefs.edit().putString("balls", arr.toString()).apply()
    }

    fun ballOf(dev: Dev): BallConf? = balls.firstOrNull { it.matches(dev) }

    /** 打开或关掉一台设备的悬浮球。 */
    fun setBall(dev: Dev, on: Boolean) {
        val now = ballOf(dev)
        if (on && now == null) balls += BallConf(java.util.UUID.randomUUID().toString(), dev.key, dev.alias.ifEmpty { dev.favHost }, dev.favHost)
        if (!on && now != null) balls.remove(now)
        saveBalls()
        TailService.start(this)
        dispatch(JSONObject().put("type", "balls"))
    }

    fun removeBall(conf: BallConf) {
        balls.remove(conf)
        saveBalls()
        dispatch(JSONObject().put("type", "balls"))
    }

    /** 这个指纹的设备有悬浮球、而且球真的显示着：它的请求交给球，不发通知、不弹窗。 */
    fun ballTakes(fingerprint: String): Boolean = android.provider.Settings.canDrawOverlays(this)

    /** 设备列表变了：手动加的设备 key 从 fav:主机 变成了指纹、改了名字，球跟着改。 */
    private fun followBalls() {
        if (balls.isEmpty()) return
        val devs = devices()
        var changed = false
        for (b in balls) {
            val d = devs.firstOrNull { b.matches(it) } ?: continue
            if (d.key != b.key && !d.key.startsWith("fav:")) {
                nicks.remove(b.key)?.let { if (nicks[d.key] == null) setNick(d.key, it) } // 名字跟着换到指纹上
                b.key = d.key; changed = true
            }
            val name = d.alias.ifEmpty { d.favHost }
            if (name.isNotEmpty() && name != b.name) { b.name = name; changed = true }
        }
        if (changed) saveBalls()
    }

    // ---------- 收到的东西 ----------
    private fun loadHistory() {
        val arr = try { JSONArray(prefs.getString("history", "[]")) } catch (e: Exception) { JSONArray() }
        for (i in 0 until arr.length()) history += Received.from(arr.getJSONObject(i))
    }

    private fun addHistory(item: Received) {
        history.add(0, item)
        while (history.size > 80) history.removeAt(history.size - 1)
        saveHistory()
    }

    /** 面板里显示的：这台设备发来的、没被 × 掉的、在时间范围内的。 */
    fun panelItems(owns: (String) -> Boolean): List<Received> {
        val since = if (panelHours > 0) System.currentTimeMillis() - panelHours * 3600_000L else 0L
        return history.filter { owns(it.fp) && !it.hidden && it.time >= since }
    }

    /** 只从悬浮球面板里拿掉，历史记录保留。 */
    fun hideFromPanel(item: Received) {
        val i = history.indexOf(item)
        if (i < 0) return
        history[i] = item.copy(hidden = true)
        saveHistory()
    }

    /** 面板“清空”：这台设备最近收到的全部从面板拿掉（历史里还在）。 */
    fun clearPanel(owns: (String) -> Boolean) {
        val items = panelItems(owns).toSet()
        if (items.isEmpty()) return
        for (i in history.indices) if (history[i] in items) history[i] = history[i].copy(hidden = true)
        saveHistory()
    }

    /** 清掉符合条件的历史记录，文件本身不动。 */
    fun clearHistory(match: (Received) -> Boolean) {
        if (history.removeAll(match)) saveHistory()
    }

    fun removeHistory(item: Received) {
        history.remove(item)
        saveHistory()
    }

    private fun saveHistory() {
        val arr = JSONArray()
        history.forEach { arr.put(it.json()) }
        prefs.edit().putString("history", arr.toString()).commit() // 立刻写盘：被系统冻结或杀掉时 apply 可能来不及
    }

    /** 对方给的类型可能不是标准的 MIME（比如只写 image），按扩展名补上。 */
    fun fixMime(mime: String, name: String): String {
        if (mime.contains('/')) return mime.lowercase()
        val ext = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    // ---------- Platform：Go 那边调用 ----------
    /**
     * 收到的文件放进系统媒体库：图片在 Pictures/TailSend，视频在 Movies/TailSend，其他在 Download/TailSend。
     * 先标成“写入中”，写完再放出来，图库里不会看到半截的文件。
     */
    override fun openOutput(name: String, mime: String): String {
        val type = fixMime(mime, name)
        val (collection, dir) = when {
            type.startsWith("image/") -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to "Pictures/TailSend"
            type.startsWith("video/") -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to "Movies/TailSend"
            type.startsWith("audio/") -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to "Music/TailSend"
            else -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to "Download/TailSend"
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, type)
            put(MediaStore.MediaColumns.RELATIVE_PATH, dir)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = try { contentResolver.insert(collection, values) } catch (e: Exception) { null }
            ?: contentResolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values.apply {
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/TailSend")
            })
            ?: throw IOException("媒体库建不了文件")
        val pfd = contentResolver.openFileDescriptor(uri, "w") ?: throw IOException("打不开 $uri")
        var shown = name
        try {
            contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) shown = c.getString(0) ?: name
            }
        } catch (_: Exception) {}
        return JSONObject().put("fd", pfd.detachFd()).put("id", uri.toString()).put("name", shown).toString()
    }

    override fun closeOutput(id: String, ok: Boolean) {
        val uri = Uri.parse(id)
        try {
            if (ok) contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            else contentResolver.delete(uri, null, null)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "closeOutput", e)
        }
    }

    override fun bind(fd: Int) {
        val target = network ?: return
        try {
            ParcelFileDescriptor.fromFd(fd).use { target.bindSocket(it.fileDescriptor) }
        } catch (e: IOException) {
            android.util.Log.w(TAG, "VPN 不让绕过，走 VPN：$e")
        }
    }

    override fun lookup(host: String): String {
        val found = try { network?.getAllByName(host) } catch (e: IOException) { null } ?: InetAddress.getAllByName(host)
        return found.joinToString(",") { it.hostAddress!!.substringBefore('%') }
    }

    override fun interfaces(): String {
        val list = JSONArray()
        try {
            for (item in NetworkInterface.getNetworkInterfaces()) {
                val addrs = JSONArray()
                for (a in item.interfaceAddresses) {
                    val ip = a.address?.hostAddress?.substringBefore('%') ?: continue
                    addrs.put("$ip/${a.networkPrefixLength}")
                }
                list.put(
                    JSONObject().put("name", item.name).put("index", item.index).put("mtu", item.mtu)
                        .put("up", item.isUp).put("loopback", item.isLoopback).put("p2p", item.isPointToPoint)
                        .put("multicast", item.supportsMulticast()).put("addrs", addrs),
                )
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "interfaces", e)
        }
        return list.toString()
    }

    fun openItem(context: Context, item: Received) {
        if (item.uri.isEmpty()) return
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(item.uri), item.mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try { context.startActivity(intent) } catch (e: Exception) { toast("无法打开") }
    }

    companion object {
        const val TAG = "TailSend"
        fun of(context: Context) = context.applicationContext as TailApp
    }
}
