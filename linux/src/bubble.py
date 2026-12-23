"""设备悬浮球的样子和动效，规格见 docs/bubble-style.md。只管画和动画，窗口和鼠标在 floating.py。"""
import math

import gi
gi.require_foreign("cairo")
import cairo
from gi.repository import Adw, Gdk, GLib, Gtk, Pango, PangoCairo

SIZE, ORB = 100, 62
SHAKE = [0, -7, 7, -5, 5, -2, 0]


def palette(dark):
    ink = (0.92,) * 3 if dark else (0.30,) * 3
    return {
        "blue": (0x0A / 255, 0x84 / 255, 1) if dark else (0, 0x7A / 255, 1),
        "red": (1, 0x45 / 255, 0x3A / 255) if dark else (1, 0x3B / 255, 0x30 / 255),
        "top": (0.30, 0.30, 0.30, 0.96) if dark else (0.99, 0.99, 0.99, 0.97),
        "bottom": (0.18, 0.18, 0.18, 0.96) if dark else (0.88, 0.88, 0.88, 0.97),
        "line": (1, 1, 1, 0.18) if dark else (0, 0, 0, 0.10),
        "ink": ink,
        "shadow": 0.35 if dark else 0.18,
    }


def _round_rect(cr, x, y, w, h, r):
    cr.new_sub_path()
    for cx, cy, a in ((x + w - r, y + r, -90), (x + w - r, y + h - r, 0), (x + r, y + h - r, 90), (x + r, y + r, 180)):
        cr.arc(cx, cy, r, math.radians(a), math.radians(a + 90))
    cr.close_path()


def draw_icon(cr, name, color, alpha=1.0):
    """以原点为中心画一个约 22 大的线条图标，屏幕部分 18% 填充。"""
    cr.save()
    cr.set_line_width(1.6)
    cr.set_line_cap(cairo.LINE_CAP_ROUND)
    cr.set_line_join(cairo.LINE_JOIN_ROUND)

    def panel(x, y, w, h, r):
        _round_rect(cr, x, y, w, h, r)
        cr.set_source_rgba(*color, 0.18 * alpha)
        cr.fill_preserve()
        cr.set_source_rgba(*color, alpha)
        cr.stroke()

    def line(*points):
        cr.move_to(*points[0])
        for p in points[1:]:
            cr.line_to(*p)
        cr.stroke()

    if name == "tablet":
        panel(-8.5, -11, 17, 22, 2.5)
        line((-2, 8), (2, 8))
    elif name == "laptop":
        panel(-9, -8, 18, 12, 2)
        line((-12, 7.5), (12, 7.5))
    elif name == "desktop":
        panel(-11, -10, 22, 14.5, 2)
        line((0, 4.5), (0, 9))
        line((-4.5, 9), (4.5, 9))
    elif name == "server":
        for y in (-9.5, 0.8):
            panel(-10, y, 20, 8.7, 2)
            line((-6, y + 4.35), (-5.9, y + 4.35))
            line((1, y + 4.35), (6, y + 4.35))
    elif name == "web":
        cr.arc(0, 0, 10, 0, math.tau)
        cr.set_source_rgba(*color, 0.18 * alpha)
        cr.fill_preserve()
        cr.set_source_rgba(*color, alpha)
        cr.stroke()
        cr.save()
        cr.scale(0.45, 1)
        cr.arc(0, 0, 10, 0, math.tau)
        cr.restore()
        cr.stroke()
        line((-10, 0), (10, 0))
    else:
        panel(-6.5, -11, 13, 22, 2.8)
        line((-1.5, 8), (1.5, 8))
    cr.restore()


class Spring:
    def __init__(self, value):
        self.value = self.target = value
        self.speed = 0
        self.damping, self.stiffness = 13, 240

    def to(self, target, damping=13, stiffness=240):
        self.target, self.damping, self.stiffness = target, damping, stiffness

    def step(self, dt):
        for _ in range(4):
            self.speed += (self.stiffness * (self.target - self.value) - self.damping * self.speed) * dt / 4
            self.value += self.speed * dt / 4
        if abs(self.target - self.value) < 0.001 and abs(self.speed) < 0.01:
            self.value, self.speed = self.target, 0
            return False
        return True


class BubbleView(Gtk.DrawingArea):
    def __init__(self):
        super().__init__(content_width=SIZE, content_height=SIZE)
        self.name, self.icon = "", "phone"
        self.online = self.waiting = self.alert = self.unseen = False
        self.hovering = self.pressed = self.moving = self.drag_over = False
        self.progress = None
        self.mirror = None  # 挪动时画在全屏层上的替身，跟着一起重画
        self._scale, self._badge = Spring(1), Spring(0)
        self._badge_on = False
        self._ring = 0.0
        self._ripple = self._flash = self._shake = None  # 动画已经走了多少秒，None 是没在播
        self._later = []  # [(剩余秒数, 函数)]
        self._last = None
        self._ticking = False
        self.set_draw_func(lambda _area, cr, _w, _h: self.paint(cr))
        style = Adw.StyleManager.get_default()
        style.connect("notify::dark", lambda *_: self.queue_draw())

    # 状态 → 动画
    def update(self):
        rippling = self.alert or self.waiting or self.drag_over
        if rippling and self._ripple is None:
            self._ripple = 0.0
        elif not rippling:
            self._ripple = None
        badge = self.alert or self.unseen
        if badge != self._badge_on:
            self._badge_on = badge
            self._badge.value, self._badge.speed = 0.2 if badge else 0, 0
            self._badge.to(1 if badge else 0, 9, 260)
        if self.progress is None:
            self._ring = 0.0
        self._wake()

    def settle(self, damping=13, stiffness=240):
        """弹簧回到当前状态该有的大小。"""
        size = 1.12 if self.drag_over else 1.05 if self.moving else 0.92 if self.pressed else 1.08 if self.hovering else 1
        self._scale.to(size, damping, stiffness)
        self._wake()

    def appear(self):
        self._scale.value = 0.3
        self.settle(10, 200)

    def flash_done(self):
        self._flash = 0.0
        self._scale.to(1.12, 8)
        self._later.append([0.25, self.settle])
        self._wake()

    def shake(self):
        self._shake = 0.0
        self._wake()

    def swallow(self):
        self._scale.to(0.85, 20, 500)
        self._later.append([0.12, lambda: self.settle(8)])
        self._wake()

    def _wake(self):
        self._redraw()
        if not self._ticking:
            self._ticking, self._last = True, None
            (self.mirror or self).add_tick_callback(self._tick)

    def _redraw(self):
        self.queue_draw()
        if self.mirror:
            self.mirror.queue_draw()

    def _tick(self, _widget, clock):
        now = clock.get_frame_time() / 1e6
        dt = min(now - self._last, 0.05) if self._last else 1 / 60
        self._last = now
        for item in list(self._later):
            item[0] -= dt
            if item[0] <= 0:
                self._later.remove(item)
                item[1]()
        busy = self._scale.step(dt) | self._badge.step(dt) | bool(self._later)
        if self._ripple is not None:
            self._ripple += dt
            busy = True
        if self._flash is not None:
            self._flash += dt
            self._flash = self._flash if self._flash < 1.55 else None
            busy = True
        if self._shake is not None:
            self._shake += dt
            self._shake = self._shake if self._shake < 0.45 else None
            busy = True
        if self.progress is not None:
            gap = max(0.03, min(1, self.progress)) - self._ring
            self._ring += gap * min(1, dt * 10)
            busy |= abs(gap) > 0.002
        self._redraw()
        self._ticking = busy
        return busy

    # 画
    def paint(self, cr):
        colors = palette(Adw.StyleManager.get_default().get_dark())
        r = ORB / 2
        cr.translate(SIZE / 2, SIZE / 2)
        if self._ripple is not None:
            for start in (0, 0.8):
                t = self._ripple - start
                if t < 0:
                    continue
                p = 1 - (1 - t % 1.6 / 1.6) ** 2
                cr.arc(0, 0, min(r * (1 + 0.5 * p), SIZE / 2 - 1), 0, math.tau)
                cr.set_line_width(2)
                cr.set_source_rgba(*colors["red" if self.alert else "blue"], 0.7 * (1 - p))
                cr.stroke()
        if self._shake is not None:
            pos = self._shake / 0.45 * (len(SHAKE) - 1)
            i = min(int(pos), len(SHAKE) - 2)
            cr.translate(SHAKE[i] + (SHAKE[i + 1] - SHAKE[i]) * (pos - i), 0)
        cr.scale(self._scale.value, self._scale.value)
        faded = not (self.online or self.drag_over)
        if faded:
            cr.push_group()
        self._paint_orb(cr, colors, r)
        if faded:
            cr.pop_group_to_source()
            cr.paint_with_alpha(0.5)

    def _paint_orb(self, cr, colors, r):
        # 阴影：模糊 10，向下 3
        shadow = cairo.RadialGradient(0, 3, r - 8, 0, 3, r + 10)
        for stop in range(6):
            t = stop / 5
            shadow.add_color_stop_rgba(t, 0, 0, 0, colors["shadow"] * (1 - t) ** 2)
        cr.set_source(shadow)
        cr.arc(0, 3, r + 10, 0, math.tau)
        cr.fill()

        fill = cairo.LinearGradient(0, -r, 0, r)
        fill.add_color_stop_rgba(0, *colors["top"])
        fill.add_color_stop_rgba(1, *colors["bottom"])
        cr.arc(0, 0, r, 0, math.tau)
        cr.set_operator(cairo.OPERATOR_SOURCE)
        cr.set_source(fill)
        cr.fill()
        cr.set_operator(cairo.OPERATOR_OVER)
        width = 3 if self.drag_over else 0.5
        cr.arc(0, 0, r - width / 2, 0, math.tau)
        cr.set_line_width(width)
        cr.set_source_rgba(*(colors["blue"] if self.drag_over else colors["line"]))
        cr.stroke()

        if self.progress is not None:
            cr.set_line_width(3)
            cr.set_line_cap(cairo.LINE_CAP_ROUND)
            cr.arc(0, 0, r + 4, 0, math.tau)
            cr.set_source_rgba(*colors["line"])
            cr.stroke()
            cr.arc(0, 0, r + 4, -math.pi / 2, -math.pi / 2 + math.tau * self._ring)
            cr.set_source_rgb(*colors["blue"])
            cr.stroke()

        content = check = 0.0
        if self._flash is None:
            content = 1.0
        elif self._flash < 1.3:
            content, check = max(0, 1 - self._flash / 0.15), 1.0
        else:
            content = (self._flash - 1.3) / 0.25
            check = 1 - content
        ink = colors["blue"] if self.drag_over else colors["ink"]
        if content > 0:
            cr.save()
            cr.translate(0, -6)
            draw_icon(cr, self.icon, ink, content)
            cr.restore()
            layout = PangoCairo.create_layout(cr)
            font = Pango.FontDescription("Sans Semi-Bold")
            font.set_absolute_size(10 * Pango.SCALE)
            layout.set_font_description(font)
            layout.set_width((ORB - 14) * Pango.SCALE)
            layout.set_alignment(Pango.Alignment.CENTER)
            layout.set_ellipsize(Pango.EllipsizeMode.END)
            layout.set_text(self.name, -1)
            cr.move_to(-r + 7, r - 9 - 6.5 - layout.get_pixel_size()[1] / 2)
            cr.set_source_rgba(*ink, content)
            PangoCairo.show_layout(cr, layout)
        if check > 0:
            self._paint_check(cr, colors["blue"], check, 1 - (1 - min(1, self._flash / 0.35)) ** 2)

        if self._badge.value > 0.01:
            cr.new_path()  # 写完字会留下一个当前点，不清掉会连出一条线
            cr.arc(r - 11, 11 - r, 4 * self._badge.value, 0, math.tau)
            cr.set_source_rgb(*colors["red" if self.alert else "blue"])
            cr.fill_preserve()
            cr.set_line_width(1)
            cr.set_source_rgb(1, 1, 1)
            cr.stroke()

    @staticmethod
    def _paint_check(cr, color, alpha, drawn):
        a, b, c = [((x - 0.5) * ORB, (0.5 - y) * ORB) for x, y in ((0.3, 0.5), (0.44, 0.36), (0.72, 0.64))]
        first, second = math.dist(a, b), math.dist(b, c)
        left = drawn * (first + second)

        def toward(p, q, t):
            return p[0] + (q[0] - p[0]) * t, p[1] + (q[1] - p[1]) * t
        cr.move_to(*a)
        cr.line_to(*toward(a, b, min(1, left / first)))
        if left > first:
            cr.line_to(*toward(b, c, (left - first) / second))
        cr.set_line_width(4)
        cr.set_line_cap(cairo.LINE_CAP_ROUND)
        cr.set_line_join(cairo.LINE_JOIN_ROUND)
        cr.set_source_rgba(*color, alpha)
        cr.stroke()


def icon_texture(name, size=22, scale=2):
    """给普通界面用的设备图标（设置窗口的列表）。"""
    color = palette(Adw.StyleManager.get_default().get_dark())["ink"]
    side = (size + 4) * scale
    surface = cairo.ImageSurface(cairo.FORMAT_ARGB32, side, side)
    cr = cairo.Context(surface)
    cr.scale(scale, scale)
    cr.translate(size / 2 + 2, size / 2 + 2)
    draw_icon(cr, name, color)
    surface.flush()
    return Gdk.MemoryTexture.new(side, side, Gdk.MemoryFormat.B8G8R8A8_PREMULTIPLIED,
                                 GLib.Bytes.new(bytes(surface.get_data())), surface.get_stride())
