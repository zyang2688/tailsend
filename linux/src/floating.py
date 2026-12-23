"""浮在桌面上的东西（wlr-layer-shell）：每台设备一个球、展开的面板、请求小窗、提示。
Wayland 不让普通窗口自己定位置，所以都用 layer-shell 的浮层。"""
import time

import gi
gi.require_foreign("cairo")
import cairo
from gi.repository import Gdk, GLib, Gtk
from gi.repository import Gtk4LayerShell as Shell

from bubble import ORB, SIZE, BubbleView
from panel import DevicePanel, popup_menu, request_card
from store import LAUNCHED
from transfer import DROP_TYPES

EDGE = Shell.Edge
GRACE = 20  # 离线多少秒后把球藏起来
UNSEEN = 0.005  # 看不见但还在：GTK 的窗口透明度正好是 0 时不会提交新画面，旧画面会留在屏幕上
NONE, EXCLUSIVE = Shell.KeyboardMode.NONE, Shell.KeyboardMode.EXCLUSIVE


def layer_window(*edges, monitor=None):
    w = Gtk.Window(css_classes=["ts-layer"], decorated=False)
    Shell.init_for_window(w)
    Shell.set_namespace(w, "tailsend")
    Shell.set_layer(w, Shell.Layer.OVERLAY)
    Shell.set_exclusive_zone(w, -1)  # 坐标按整个屏幕算，不受状态栏影响
    Shell.set_keyboard_mode(w, NONE)
    for edge in edges:
        Shell.set_anchor(w, edge, True)
    if monitor:
        Shell.set_monitor(w, monitor)
    return w


def set_input(window, rects):
    """只有这些矩形接收鼠标，其他地方穿透到下面的窗口。
    新区域要等下一次提交画面才生效，所以在第一次显示之前就要设好。"""
    set_region(window, cairo.Region([cairo.RectangleInt(*map(int, r)) for r in rects]))


def set_region(window, region):
    window.realize()
    window.get_surface().set_input_region(region)


def commit(window):
    """画面没变化时 GTK 不提交，新的输入区域和键盘模式就不生效：透明度动一点点，逼它提交一次。"""
    window.set_opacity(0.999 if window.get_opacity() == 1 else 1)


def monitors():
    return list(Gdk.Display.get_default().get_monitors())


class Bubble:
    def __init__(self, floating, key):
        self.floating, self.store, self.key = floating, floating.store, key
        info = self.store.get("bubbles")[key]
        self.monitor = next((m for m in monitors() if m.get_connector() == info.get("monitor")), None) or monitors()[0]
        self.x, self.y = self._clamp(info["x"], info["y"])
        self.shown = False
        self.capture_hidden = False
        self.offline_since = None
        self.hover_timer = 0
        self.menu_open = False
        self.fade = None
        self.finished = set()
        self.drag_from = None

        self.view = BubbleView()
        self.window = layer_window(EDGE.LEFT, EDGE.TOP, monitor=self.monitor)
        self.window.set_child(self.view)
        gap = (SIZE - ORB) // 2 - 4
        set_input(self.window, [(gap, gap, SIZE - 2 * gap, SIZE - 2 * gap)])
        self._place()
        self._controllers()

    # 窗口
    def _clamp(self, x, y):
        area = self.monitor.get_geometry()
        gap = (SIZE - ORB) // 2  # 球可以贴到屏幕边，四周留给波纹的空白可以出去
        return max(-gap, min(x, area.width - SIZE + gap)), max(-gap, min(y, area.height - SIZE + gap))

    def _place(self):
        Shell.set_margin(self.window, EDGE.LEFT, round(self.x))
        Shell.set_margin(self.window, EDGE.TOP, round(self.y))

    def _fade_to(self, target, then=None):
        if self.fade:
            GLib.source_remove(self.fade)
        step = 1 / 15 if target else -1 / 15

        def tick():
            now = self.window.get_opacity() + step
            if (now >= 1) if target else (now <= UNSEEN):
                self.window.set_opacity(target or UNSEEN)
                self.fade = None
                if then:
                    then()
                return GLib.SOURCE_REMOVE
            self.window.set_opacity(now)
            return GLib.SOURCE_CONTINUE
        self.fade = GLib.timeout_add(16, tick)

    def show(self):
        if self.shown:
            return
        self.shown = True
        if self.capture_hidden:
            return
        self.window.set_opacity(UNSEEN)
        self.window.present()
        self.view.appear()
        self._fade_to(1)

    def hide(self, then=None):
        if not self.shown:
            if then:
                then()
            return
        self.shown = False
        self.floating.close_panel(self.key)
        self._fade_to(0, lambda: (self.window.set_visible(False), then and then()))

    def destroy(self):
        self._stop_hover()
        self.hide(self.window.destroy)

    def set_capture_hidden(self, hidden):
        """截图要马上藏、马上回来，不做动画。"""
        self.capture_hidden = hidden
        if self.shown:
            if self.fade:
                GLib.source_remove(self.fade)
                self.fade = None
            self.window.set_opacity(1)
            self.window.set_visible(not hidden)

    # 状态
    def refresh(self):
        s, key, view = self.store, self.key, self.view
        dev, sends = s.device(key), s.sends_to(key)
        view.name = s.custom(key).get("short") or s.display_name(key)
        view.icon = s.icon(key)
        view.alert = bool(s.requests_from(key))
        view.waiting = any(e["state"] == "waiting" for e in sends)
        view.unseen = s.unseen(key)
        view.progress = s.progress(key)
        # 发现列表有时比对方发来的请求慢一步：它在发东西过来就算在线
        view.online = bool(dev and dev["online"]) or view.alert or bool(s.receiving_from(key))
        for ev in sends:
            if ev["state"] in ("done", "failed") and ev["id"] not in self.finished:
                self.finished.add(ev["id"])
                view.flash_done() if ev["state"] == "done" else view.shake()
        view.update()
        self._update_offline(view.online)

    def _update_offline(self, online):
        if online or not self.store.get("hideOffline"):
            self.offline_since = None
            self.show()
            return
        now = time.time()
        self.offline_since = self.offline_since or now
        starting = now - LAUNCHED < 15 and not self.shown  # 刚启动还没找到设备：直接不显示
        if starting or now - self.offline_since >= GRACE:
            self.hide()

    # 鼠标
    def _controllers(self):
        motion = Gtk.EventControllerMotion()
        motion.connect("enter", lambda *_: self._hover(True))
        motion.connect("leave", lambda *_: self._hover(False))
        self.view.add_controller(motion)
        drag = Gtk.GestureDrag(button=1)
        drag.connect("drag-begin", self._pressed)
        drag.connect("drag-update", self._dragged)
        drag.connect("drag-end", self._released)
        self.view.add_controller(drag)
        right = Gtk.GestureClick(button=3)
        right.connect("pressed", self._menu)
        self.view.add_controller(right)
        drop = Gtk.DropTarget.new(DROP_TYPES[0], Gdk.DragAction.COPY)
        drop.set_gtypes(DROP_TYPES)
        drop.connect("enter", lambda *_: self._drag_over(True) or Gdk.DragAction.COPY)
        drop.connect("leave", lambda *_: self._drag_over(False))
        drop.connect("drop", self._dropped)
        self.view.add_controller(drop)

    def _hover(self, inside):
        self.view.hovering = inside
        self.view.settle()
        self.floating.pointer(self.key, "bubble", inside)
        self._stop_hover()
        if inside and self.drag_from is None and not self.menu_open:
            def fire():
                self.hover_timer = 0
                if self.view.hovering and not self.view.drag_over and not self.menu_open:
                    self.floating.open_panel(self.key, "hover")
                return GLib.SOURCE_REMOVE
            self.hover_timer = GLib.timeout_add(300, fire)

    def _stop_hover(self):
        if self.hover_timer:
            GLib.source_remove(self.hover_timer)
            self.hover_timer = 0

    def _pressed(self, *_):
        self._stop_hover()
        self.drag_from = (self.x, self.y)
        self.view.pressed = True
        self.view.settle(18, 400)

    def _dragged(self, _gesture, dx, dy):
        if not self.view.moving:
            if dx * dx + dy * dy < 9:
                return
            self.view.moving, self.view.pressed = True, False
            self.floating.close_panel(self.key)
            self.floating.stage.begin(self)
            self.view.settle()
        # 球自己的窗口拖完才挪：边拖边挪的话鼠标坐标也跟着变，会抖。拖的时候画的是全屏层上的替身
        self.x, self.y = self._clamp(self.drag_from[0] + dx, self.drag_from[1] + dy)
        self.floating.stage.move(self.x, self.y)

    def _released(self, *_):
        was_moving = self.view.moving
        self.drag_from = None
        self.view.pressed = self.view.moving = False
        if was_moving:
            self._place()
            self.floating.stage.end(self)
            self.save_position()
        else:
            self.floating.toggle_panel(self.key)
        self.view.settle(9)

    def save_position(self):
        self.store.update_bubble(self.key, x=round(self.x), y=round(self.y), monitor=self.monitor.get_connector())

    def _next_monitor(self):
        """layer-shell 的浮层拖不过屏幕边界，所以换屏幕放在菜单里。"""
        every = monitors()
        self.monitor = every[(every.index(self.monitor) + 1) % len(every)] if self.monitor in every else every[0]
        self.x, self.y = self._clamp(self.x, self.y)
        self.floating.close_panel(self.key)
        Shell.set_monitor(self.window, self.monitor)
        self._place()
        self.save_position()

    def _menu(self, _gesture, _n, x, y):
        self._stop_hover()
        self.floating.close_panel(self.key)
        t, key = self.floating.transfer, self.key
        items = [("发送剪贴板", lambda: t.send_clipboard(key)), ("选择文件发送…", lambda: self.floating.pick_files(key)),
                 ("截图发送…", lambda: t.screenshot(key)), None, ("改名…", lambda: self.floating.rename(key))]
        if len(monitors()) > 1:
            items.append(("移到下一个屏幕", self._next_monitor))
        items.append(("隐藏这个球", lambda: self.floating.turn_off(key)))

        def closed():
            self.menu_open = False
            Shell.set_keyboard_mode(self.window, NONE)
            commit(self.window)
        self.menu_open = True
        # 菜单开着时要能收键盘（Esc、方向键），先提交这个状态再弹
        Shell.set_keyboard_mode(self.window, EXCLUSIVE)
        commit(self.window)
        GLib.timeout_add(50, lambda: popup_menu(self.view, items, x, y, closed) and False)

    # 拖放
    def _drag_over(self, on):
        self._stop_hover()
        self.view.drag_over = on
        self.view.settle(10)
        self.view.update()

    def _dropped(self, _target, value, _x, _y):
        self._drag_over(False)
        self.view.swallow()
        known = self.floating.transfer.send_value(self.key, value)
        if not known:
            self.store.toast("无法识别")
        return known


class Stage:
    """拖动球时盖在上面的全屏透明层，不接收鼠标，只画替身。"""

    def __init__(self):
        self.window = self.bubble = None

    def begin(self, bubble):
        self._drop()
        self.bubble = bubble
        self.window = layer_window(EDGE.LEFT, EDGE.TOP, EDGE.RIGHT, EDGE.BOTTOM, monitor=bubble.monitor)
        self.ghost = Gtk.DrawingArea(content_width=SIZE, content_height=SIZE)
        self.ghost.set_draw_func(lambda _a, cr, _w, _h: bubble.view.paint(cr))
        self.fixed = Gtk.Fixed()
        self.fixed.put(self.ghost, bubble.x, bubble.y)
        self.window.set_child(self.fixed)
        set_input(self.window, [])
        self.window.connect("map", self._mapped)
        self.window.present()

    def _mapped(self, window):

        def swap():
            # 替身画出来以后才藏真球，中间不会闪；真球还得留着，鼠标事件在它那边
            if self.window is window and self.bubble.view.moving:
                self.bubble.view.mirror = self.ghost
                self.bubble.window.set_opacity(UNSEEN)
            return GLib.SOURCE_REMOVE
        GLib.timeout_add(40, swap)

    def move(self, x, y):
        self.fixed.move(self.ghost, x, y)

    def end(self, bubble):
        bubble.view.mirror = None
        bubble.window.set_opacity(1)
        window = self.window
        GLib.timeout_add(80, lambda: self._drop(window) and False)

    def _drop(self, window=None):
        if self.window and window in (None, self.window):
            self.window.destroy()
            self.window = None


class PanelWindow:
    """面板的窗口：盖满屏幕的透明层，面板摆在球旁边。mode：
    hover 悬停打开，鼠标离开就收；pinned 点开的，点外面收，只有它要键盘；request 有请求自动打开，不挡别处的鼠标和键盘。"""

    def __init__(self, floating, bubble):
        self.floating, self.bubble, self.key = floating, bubble, bubble.key
        self.mode = None
        self.inside = set()
        self.busy = 0  # 正在往外拖或者开着菜单
        self.leave_timer = 0
        self.panel = DevicePanel(floating.store, floating.transfer, self.key)
        self.panel.dragging = self._dragging
        self.panel.menu_open = self._hold
        self.window = layer_window(EDGE.LEFT, EDGE.TOP, EDGE.RIGHT, EDGE.BOTTOM, monitor=bubble.monitor)
        self.fixed = Gtk.Fixed()
        self.fixed.put(self.panel, 0, 0)
        self.window.set_child(self.fixed)
        self.rect = (0, 0, 0, 0)
        motion = Gtk.EventControllerMotion()
        motion.connect("enter", lambda *_: self.pointer("panel", True))
        motion.connect("leave", lambda *_: self.pointer("panel", False))
        self.panel.add_controller(motion)
        click = Gtk.GestureClick(button=0)
        click.connect("pressed", self._outside)
        self.fixed.add_controller(click)
        keys = Gtk.EventControllerKey(propagation_phase=Gtk.PropagationPhase.CAPTURE)
        keys.connect("key-pressed", self._key)
        self.window.add_controller(keys)

    def set_mode(self, mode):
        self.mode = mode
        Shell.set_keyboard_mode(self.window, EXCLUSIVE if mode == "pinned" else NONE)
        self._shape()
        self._watch()

    def open(self, mode):
        self.refresh()
        self.set_mode(mode)
        self.window.present()

    def refresh(self):
        if self.panel.rebuild():
            self._position()
        if self.mode == "request" and not self.floating.store.requests_from(self.key):
            self.set_mode("hover")  # 请求处理完了，鼠标不在上面就收起

    def _position(self):
        width = max(300, self.panel.measure(Gtk.Orientation.HORIZONTAL, -1)[1])
        height = self.panel.measure(Gtk.Orientation.VERTICAL, width)[1]
        screen, b = self.bubble.monitor.get_geometry(), self.bubble
        on_right = b.x + SIZE / 2 > screen.width / 2
        x = b.x - width - 6 if on_right else b.x + SIZE + 6
        x = max(4, min(x, screen.width - width - 4))
        y = max(4, min(b.y, screen.height - height - 4))
        self.rect = (x, y, width, height)
        self.fixed.move(self.panel, x, y)
        self._shape()

    def _shape(self):
        commit(self.window)
        if self.mode != "pinned" or self.busy:
            set_input(self.window, [self.rect])
            return
        # 点开的：整个屏幕都接（点外面收起），但把球让出来，还能直接点它们
        screen = self.bubble.monitor.get_geometry()
        region = cairo.Region(cairo.RectangleInt(0, 0, screen.width, screen.height))
        for b in self.floating.bubbles.values():
            if b.shown and b.monitor == self.bubble.monitor:
                region.subtract(cairo.RectangleInt(round(b.x), round(b.y), SIZE, SIZE))
        region.union(cairo.RectangleInt(*map(int, self.rect)))
        set_region(self.window, region)

    def pointer(self, where, inside):
        (self.inside.add if inside else self.inside.discard)(where)
        self._watch()

    def _watch(self):
        if self.leave_timer:
            GLib.source_remove(self.leave_timer)
            self.leave_timer = 0
        if self.mode == "hover" and not self.inside and not self.busy:
            def leave():
                self.leave_timer = 0
                self.floating.close_panel(self.key)
                return GLib.SOURCE_REMOVE
            self.leave_timer = GLib.timeout_add(350, leave)

    def _hold(self, on):
        self.busy += 1 if on else -1
        self._watch()

    def _dragging(self, on):
        self._hold(on)
        self._shape()  # 往外拖的时候别挡住下面的窗口

    def _outside(self, _gesture, _n, x, y):
        left, top, width, height = self.rect
        if not (left <= x < left + width and top <= y < top + height):
            self.floating.close_panel(self.key)
        elif self.mode == "hover":  # 在面板里点了一下就钉住，这样才能按 Ctrl+V
            self.set_mode("pinned")

    def _key(self, _controller, value, _code, state):
        if value == Gdk.KEY_Escape:
            self.floating.close_panel(self.key)
            return True
        if value in (Gdk.KEY_v, Gdk.KEY_V) and state & Gdk.ModifierType.CONTROL_MASK:
            self.floating.transfer.send_clipboard(self.key)
            return True
        return False

    def close(self):
        if self.leave_timer:
            GLib.source_remove(self.leave_timer)
            self.leave_timer = 0
        self.window.destroy()


class Floating:
    def __init__(self, store, transfer, dialogs):
        self.store, self.transfer = store, transfer
        self.pick_files, self.rename = dialogs.pick_files, dialogs.rename
        self.bubbles = {}
        self.panel = None  # 同时只开一个
        self.stage = Stage()
        self._toast = self._requests = None
        self._request_ids = []
        transfer.hide_bubbles = self.hide_for_capture
        transfer.swallow = lambda key: key in self.bubbles and self.bubbles[key].view.swallow()
        store.toast = self.toast
        store.request_arrived = self.request_arrived
        store.observe(self.refresh)

    # 球
    def turn_on(self, key):
        area = monitors()[0].get_geometry()
        y = min(140 + len(self.bubbles) * 96, area.height - 120)
        dev = self.store.device(key) or {}
        self.store.update_bubble(key, alias=dev.get("alias", ""), x=area.width - 116, y=y,
                                 monitor=monitors()[0].get_connector())
        self.store.load_devices()

    def turn_off(self, key):
        self.store.remove_bubble(key)
        self.store.toast("已隐藏，可在 TailSend 窗口里重新打开")

    def refresh(self):
        want = self.store.get("bubbles")
        for key in [k for k in self.bubbles if k not in want]:
            self.close_panel(key)
            self.bubbles.pop(key).destroy()
        if self.panel:
            self.store.last_seen[self.panel.key] = time.time()  # 面板开着就算看过了
        for key in want:
            if key not in self.bubbles and monitors():
                self.bubbles[key] = Bubble(self, key)
            if key in self.bubbles:
                self.bubbles[key].refresh()
        if self.panel:
            self.panel.refresh()
        self._show_orphans()

    def hide_for_capture(self, hidden):
        if hidden:
            self.close_panel()
        for b in self.bubbles.values():
            b.set_capture_hidden(hidden)

    # 面板
    def open_panel(self, key, mode):
        bubble = self.bubbles.get(key)
        if not bubble or not bubble.shown:
            return
        if self.panel and self.panel.key == key:
            if mode == "pinned":
                self.panel.set_mode(mode)
            return
        if mode == "hover" and self.panel:
            return
        self.close_panel()
        self.store.last_seen[key] = time.time()
        self.panel = PanelWindow(self, bubble)
        if bubble.view.hovering:
            self.panel.inside.add("bubble")
        self.panel.open(mode)
        self.store.changed()

    def toggle_panel(self, key):
        """悬停打开的点一下就钉住；钉住的再点就收起。"""
        if self.panel and self.panel.key == key and self.panel.mode != "hover":
            self.close_panel(key)
        else:
            self.open_panel(key, "pinned")

    def close_panel(self, key=None):
        if self.panel and key in (None, self.panel.key):
            self.store.last_seen[self.panel.key] = time.time()
            panel, self.panel = self.panel, None
            panel.close()

    def pointer(self, key, where, inside):
        if self.panel and self.panel.key == key:
            self.panel.pointer(where, inside)

    def request_arrived(self, ev):
        GLib.timeout_add(50, lambda: self.open_panel(ev["fingerprint"], "request") and False)

    def _show_orphans(self):
        """没开球（或者球藏着）的设备发来的请求：屏幕顶上一个小窗。"""
        orphans = [(i, e) for i, e in sorted(self.store.requests.items())
                   if not (e["fingerprint"] in self.bubbles and self.bubbles[e["fingerprint"]].shown)]
        ids = [i for i, _ in orphans]
        if ids == self._request_ids:
            return
        self._request_ids = ids
        if self._requests:
            self._requests.destroy()
            self._requests = None
        if orphans:
            box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=14, css_classes=["ts-panel"], width_request=300)
            for request_id, ev in orphans:
                box.append(request_card(self.store, request_id, ev))
            self._requests = layer_window(EDGE.TOP)
            Shell.set_exclusive_zone(self._requests, 0)
            Shell.set_margin(self._requests, EDGE.TOP, 12)
            self._requests.set_child(box)
            self._requests.present()

    # 提示
    def toast(self, text):
        if self._toast:
            self._toast.destroy()
        window = self._toast = layer_window(EDGE.TOP)
        Shell.set_exclusive_zone(window, 0)
        Shell.set_margin(window, EDGE.TOP, 24)
        window.set_child(Gtk.Label(label=text, wrap=True, max_width_chars=40, css_classes=["ts-toast"]))
        set_input(window, [])
        window.present()

        def gone():
            if self._toast is window:
                window.destroy()
                self._toast = None
            return GLib.SOURCE_REMOVE
        GLib.timeout_add_seconds(3, gone)
