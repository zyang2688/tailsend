package io.github.zyang2688.tailsend

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import org.json.JSONObject

/**
 * 常驻的前台服务：App 不在前台时也能收文件（替代 LocalSend 必须这样），
 * 收文件请求和收到的东西发通知，每台设备的悬浮球也挂在这里。
 */
class TailService : Service() {
    private lateinit var app: TailApp
    private lateinit var nm: NotificationManager
    private var balls: Balls? = null
    private var shooter: Shooter? = null
    private lateinit var note: Notification
    private val listener: (JSONObject) -> Unit = { ev -> onEvent(ev) }

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        app = TailApp.of(this)
        nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_SERVICE, "后台运行", NotificationManager.IMPORTANCE_MIN))
        nm.createNotificationChannel(NotificationChannel(CH_REQUEST, "收文件请求", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CH_RECEIVED, "收到的文件和消息", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        note = Notification.Builder(this, CH_SERVICE)
            .setContentTitle("TailSend 正在后台接收")
            .setSmallIcon(R.drawable.ic_send)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "退出",
                PendingIntent.getService(this, 3, Intent(this, TailService::class.java).setAction(ACTION_QUIT), PendingIntent.FLAG_IMMUTABLE)).build())
            .build()
        capturing(false)
        app.listen(listener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_QUIT -> { quit(); return START_NOT_STICKY }
            ACTION_SHOT -> {
                val data = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra("data", Intent::class.java)
                    else @Suppress("DEPRECATION") intent.getParcelableExtra("data")
                val code = intent.getIntExtra("code", 0)
                syncOverlay()
                if (code == android.app.Activity.RESULT_OK && data != null) {
                    capturing(true) // 拿屏幕内容前，服务要先带上“录屏”这个前台身份
                    shooter?.granted(code, data)
                } else shooter?.denied()
            }
            ACTION_PHOTO -> {
                syncOverlay()
                val file = java.io.File(intent.getStringExtra("file") ?: "")
                balls?.sendFile(intent.getStringExtra("ball") ?: "", file, "image/jpeg")
            }
            ACTION_ACCEPT, ACTION_REJECT -> {
                val id = intent.getStringExtra("id") ?: ""
                app.respond(id, intent.action == ACTION_ACCEPT)
                nm.cancel(id.hashCode())
            }
        }
        syncOverlay()
        return START_STICKY
    }

    /** 前台身份：平时是“特殊用途”（收文件、悬浮球）；截图时加上“录屏”。 */
    fun capturing(on: Boolean) {
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(ID_SERVICE, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                (if (on) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0))
            else if (on) startForeground(ID_SERVICE, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            else startForeground(ID_SERVICE, note)
        } catch (e: Exception) { android.util.Log.w(TailApp.TAG, "foreground", e) }
    }

    /** 按设置和权限摆出或收起各台设备的悬浮球。 */
    private fun syncOverlay() {
        val b = balls ?: Balls(this, app).also { balls = it; shooter = Shooter(this, it).also { s -> it.shooter = s } }
        b.start()
        b.sync()
    }

    private fun onEvent(ev: JSONObject) {
        when (ev.optString("type")) {
            // 开了悬浮球的设备：请求交给它的球，不发通知
            "request" -> if (!ev.optBoolean("auto") && !app.ballTakes(ev.optString("fingerprint"))) notifyRequest(ev)
            "receive" -> if (ev.optString("state") != "receiving") nm.cancel(ev.optString("id").hashCode())
            "received" -> notifyReceived("${ev.optString("from")}：${preview(ev.optString("name"))}", ev.optString("uri"), app.fixMime(ev.optString("mime"), ev.optString("name")))
            // 自动复制了的（自己设备发来的）已经有“已复制”提示，不再发通知
            "message" -> if (!(app.autoCopy && ev.optBoolean("trusted"))) notifyReceived("${ev.optString("from")}：${preview(ev.optString("text"))}", "", "")
        }
    }

    private fun notifyRequest(ev: JSONObject) {
        val id = ev.getString("id")
        val files = ev.optJSONArray("files")
        val count = files?.length() ?: 0
        val first = files?.optJSONObject(0)?.optString("name") ?: ""
        val what = if (count == 1) first else "$count 个文件"
        fun action(act: String, code: Int) = PendingIntent.getService(
            this, id.hashCode() * 2 + code, Intent(this, TailService::class.java).setAction(act).putExtra("id", id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = Notification.Builder(this, CH_REQUEST)
            .setContentTitle("${ev.optString("from")}：${preview(what)}（${size(ev.optLong("total"))}）")
            .setSmallIcon(R.drawable.ic_send)
            .setContentIntent(PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .addAction(Notification.Action.Builder(null, "接收", action(ACTION_ACCEPT, 0)).build())
            .addAction(Notification.Action.Builder(null, "拒绝", action(ACTION_REJECT, 1)).build())
            .setCategory(Notification.CATEGORY_MESSAGE)
            .build()
        nm.notify(id.hashCode(), n)
    }

    private var received = 100
    private fun notifyReceived(title: String, uri: String, mime: String) {
        val tap = if (uri.isNotEmpty()) {
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(uri), mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            PendingIntent.getActivity(this, received, view, PendingIntent.FLAG_IMMUTABLE)
        } else PendingIntent.getActivity(this, received, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CH_RECEIVED)
            .setContentTitle(title)
            .setSmallIcon(R.drawable.ic_send)
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build()
        nm.notify(received++, n)
        if (received > 200) received = 100
    }

    /** 没开“常驻后台”时，从最近任务划掉就整个退出。 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!app.keepAlive) quit()
    }

    /** 整个退出：收起悬浮球、停服务、结束进程（Go 核心也一起停）。下次打开 App 再起来。 */
    private fun quit() {
        shooter?.stop(); shooter = null
        balls?.let { it.stop(); balls = null }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        app.main.postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 400)
    }

    override fun onDestroy() {
        app.unlisten(listener)
        shooter?.stop(); shooter = null
        balls?.stop()
        balls = null
        super.onDestroy()
    }

    companion object {
        private const val CH_SERVICE = "service"
        private const val CH_REQUEST = "request"
        private const val CH_RECEIVED = "received"
        private const val ID_SERVICE = 1
        private const val ACTION_ACCEPT = "accept"
        private const val ACTION_REJECT = "reject"
        private const val ACTION_QUIT = "quit"
        private const val ACTION_SHOT = "shot"
        private const val ACTION_PHOTO = "photo"

        /** CaptureActivity 拿到（或没拿到）录屏授权：交给服务。 */
        fun shotResult(context: Context, code: Int, data: Intent?) {
            try {
                context.startForegroundService(Intent(context, TailService::class.java).setAction(ACTION_SHOT).putExtra("code", code).putExtra("data", data))
            } catch (e: Exception) { android.util.Log.w(TailApp.TAG, "shot", e) }
        }

        /** PhotoActivity 拍好了：交给这个球发。 */
        fun photoTaken(context: Context, ballId: String, file: java.io.File) {
            try {
                context.startForegroundService(Intent(context, TailService::class.java).setAction(ACTION_PHOTO).putExtra("ball", ballId).putExtra("file", file.path))
            } catch (e: Exception) { android.util.Log.w(TailApp.TAG, "photo", e) }
        }

        /** 启动或刷新服务（悬浮球开关变了、拿到悬浮窗权限后也调这个）。后台时系统可能不让启动，就算了。 */
        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, TailService::class.java))
            } catch (e: Exception) {
                android.util.Log.w(TailApp.TAG, "服务没起来：$e")
            }
        }
    }
}

/** 开机、App 更新后把服务拉起来，不用先打开 App 也能收文件。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        TailApp.of(context) // Application.onCreate 里会启动服务
    }
}
