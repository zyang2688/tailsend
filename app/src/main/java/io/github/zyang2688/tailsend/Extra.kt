package io.github.zyang2688.tailsend

import android.widget.LinearLayout
import org.json.JSONObject

/**
 * 本机编的版本可以多挂一些自己用的功能：代码放在仓库根目录的 local/（不进仓库），有这个目录 Gradle 就把它编进来，
 * 里面的 io.github.zyang2688.tailsend.LocalExtra 实现这个接口。公开仓库编出来的版本没有它，什么都不多。
 */
interface Extra {
    /** App 启动时（Application.onCreate 里）。 */
    fun start(app: TailApp) {}
    /** 主界面回到前台。 */
    fun resume(a: MainActivity) {}
    /** 主界面离开前台。 */
    fun pause(a: MainActivity) {}
    /** 主界面收到事件（主线程，界面随后会刷新）。 */
    fun event(a: MainActivity, ev: JSONObject) {}
    /** 设置里多加的行；sig 变了设置块才重建。 */
    fun settingsSig(): String = ""
    fun settings(a: MainActivity, into: LinearLayout) {}
    /** startActivityForResult 的结果，是自己的就返回 true。 */
    fun result(a: MainActivity, requestCode: Int, resultCode: Int): Boolean = false
    /** 球的菜单里“截图发送…”下面多加的项。icon 是这台设备的图标种类（见 guessIcon）。 */
    fun menu(balls: Balls, conf: BallConf, icon: String): List<Balls.MenuItem> = emptyList()
    /** 小圆点样式的球被点了一下：返回要做的事，就不打开面板了（面板改从长按菜单进）。null 是照常打开面板。 */
    fun dotTap(balls: Balls, conf: BallConf, icon: String): (() -> Unit)? = null
    /** 选样式时补一句小圆点点一下会怎样；空的就不说。 */
    val dotHint: String get() = ""
    /** 要截图了，自己开的悬浮窗先藏起来（hidden = true），截完再出来。 */
    fun conceal(hidden: Boolean) {}
    /** 服务停了，自己开的悬浮窗收掉。 */
    fun stop() {}

    companion object {
        fun load(): Extra? = try {
            Class.forName("io.github.zyang2688.tailsend.LocalExtra").getDeclaredConstructor().newInstance() as Extra
        } catch (e: ClassNotFoundException) { null }
    }
}
