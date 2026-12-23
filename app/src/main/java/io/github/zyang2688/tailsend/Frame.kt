package io.github.zyang2688.tailsend

import android.graphics.Bitmap
import android.graphics.RectF
import kotlin.math.abs

/**
 * 截图里最可能想框的那一块：左右到边，上下是屏幕中间那段内容（一道题、一段话），边落在空白处，不切到字。
 *
 * 一行像素左右明暗变化很少（空白、分隔线、卡片的两条边）就算空白；空白够高才当成两块的分界。
 */
fun contentFrame(bmp: Bitmap, density: Float): RectF {
    val w = 270.coerceAtMost(bmp.width)
    val k = bmp.width / w.toFloat()
    val h = (bmp.height / k).toInt().coerceAtLeast(1)
    val small = Bitmap.createScaledBitmap(bmp, w, h, true)
    val row = IntArray(w)
    val blank = BooleanArray(h) { y ->
        small.getPixels(row, 0, w, 0, y, w, 1)
        var last = -1
        var changes = 0
        for (p in row) {
            val v = ((p shr 16 and 255) * 3 + (p shr 8 and 255) * 6 + (p and 255)) / 10
            if (last >= 0 && abs(v - last) > 20) changes++
            last = v
        }
        changes <= 3
    }
    val dp = density / k
    // 题干和选项之间常常空出二三十 dp，两道题之间一般更大：宁可多框一点，别漏了题干
    val (top, bottom) = contentBand(blank, gap = (40 * dp).toInt(), least = (110 * dp).toInt(), pad = (10 * dp).toInt())
    val side = 5 * density
    return RectF(side, top * k, bmp.width - side, (bottom * k).coerceAtMost(bmp.height.toFloat()))
}

/** blank：每一行是不是空白。返回框的上下边（行号）。gap：多高的空白算分界；least：框至少多高，不够就并上最近的一块。 */
internal fun contentBand(blank: BooleanArray, gap: Int, least: Int, pad: Int): Pair<Int, Int> {
    val h = blank.size
    // 状态栏、标题栏和底下的导航栏不算；太长的内容（整页都是字）最多框六成高
    val lo = h * 10 / 100
    val hi = h * 90 / 100
    val most = h * 60 / 100
    val mid = h * 45 / 100
    val parts = mutableListOf<IntArray>()
    for (y in lo until hi) if (!blank[y]) {
        val last = parts.lastOrNull()
        if (last != null && y - last[1] <= gap) last[1] = y else parts += intArrayOf(y, y)
    }
    parts.removeAll { it[1] - it[0] < 2 } // 一条分隔线
    if (parts.isEmpty()) return h * 30 / 100 to h * 60 / 100
    fun away(p: IntArray) = if (mid in p[0]..p[1]) 0 else minOf(abs(p[0] - mid), abs(p[1] - mid))
    var a = parts.indices.minByOrNull { away(parts[it]) }!!
    var b = a
    while (parts[b][1] - parts[a][0] < least) {
        val up = if (a > 0) parts[a][0] - parts[a - 1][1] else Int.MAX_VALUE
        val down = if (b < parts.size - 1) parts[b + 1][0] - parts[b][1] else Int.MAX_VALUE
        if (up == Int.MAX_VALUE && down == Int.MAX_VALUE) break
        if (up < down) a-- else b++
    }
    var top = parts[a][0]
    var bottom = parts[b][1]
    if (bottom - top > most) {
        // 中间往两边各三成，再往外挪到最近的空白行，别切到字
        val from = top
        val to = bottom
        top = maxOf(from, minOf(mid - most / 2, to - most))
        bottom = minOf(to, top + most)
        while (top > from && !blank[top]) top--
        while (bottom < to && !blank[bottom]) bottom++
    }
    return (top - pad).coerceAtLeast(0) to (bottom + pad).coerceAtMost(h - 1)
}
