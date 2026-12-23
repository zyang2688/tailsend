"""设备面板的内容：请求、进度、它发来的东西、截图和历史按钮。放在哪种窗口里由外面决定。"""
import os
from datetime import datetime

from gi.repository import Gdk, Gio, GLib, Gtk, Pango

from store import human_size, network_line, request_line, send_line, via_label
from transfer import is_image

PAGE = 24
_thumbs = {}


def label(text, *classes, **props):
    return Gtk.Label(label=text, xalign=0, css_classes=list(classes), ellipsize=Pango.EllipsizeMode.END, **props)


def button(text, on_click, *classes, icon=None):
    b = Gtk.Button(css_classes=["ts-pill", *classes])
    row = Gtk.Box(spacing=4)
    if icon:
        row.append(Gtk.Image(icon_name=icon, pixel_size=11))
    row.append(Gtk.Label(label=text))
    b.set_child(row)
    b.connect("clicked", lambda _: on_click())
    return b


def popup_menu(widget, items, x=None, y=None, closed=None):
    """items：[(文字, 函数)]，None 是分隔线。"""
    menu, section, group = Gio.Menu(), Gio.Menu(), Gio.SimpleActionGroup()
    menu.append_section(None, section)
    for i, item in enumerate(items):
        if item is None:
            section = Gio.Menu()
            menu.append_section(None, section)
            continue
        action = Gio.SimpleAction.new(f"i{i}", None)
        action.connect("activate", lambda _a, _p, fn=item[1]: fn())
        group.add_action(action)
        section.append(item[0], f"menu.i{i}")
    pop = Gtk.PopoverMenu.new_from_model(menu)
    pop.insert_action_group("menu", group)
    pop.set_parent(widget)
    pop.set_has_arrow(False)
    if x is not None:
        rect = Gdk.Rectangle()
        rect.x, rect.y, rect.width, rect.height = int(x), int(y), 1, 1
        pop.set_pointing_to(rect)

    def on_closed(_):
        if closed:
            closed()
        GLib.idle_add(lambda: pop.unparent() and False)  # 等菜单动作先执行完
    pop.connect("closed", on_closed)
    # GTK 显示前量高度时少算了分隔线（每条 13），最后一项会被裁掉，这里补上。
    # 要在弹出之前设：弹出以后再改大小，菜单会被直接关掉
    scroll = pop.get_child()
    if isinstance(scroll, Gtk.ScrolledWindow):
        scroll.set_min_content_height(scroll.measure(Gtk.Orientation.VERTICAL, -1)[1] + 13 * items.count(None))
    pop.popup()


def request_buttons(store, request_id):
    row = Gtk.Box(spacing=6)
    row.append(button("接收", lambda: store.respond(request_id, True), "ts-primary", icon="object-select-symbolic"))
    row.append(button("拒绝", lambda: store.respond(request_id, False), icon="window-close-symbolic"))
    return row


def _thumbnail(path):
    """60 见方的缩略图，按路径和修改时间缓存；解不开是 None。"""
    try:
        key = (path, os.stat(path).st_mtime_ns)
    except OSError:
        return None
    if key not in _thumbs:
        if len(_thumbs) > 200:
            _thumbs.clear()
        from gi.repository import GdkPixbuf
        try:
            pixbuf = GdkPixbuf.Pixbuf.new_from_file_at_scale(path, 240, 240, True)
            _thumbs[key] = Gdk.Texture.new_for_pixbuf(pixbuf)
        except GLib.Error:
            _thumbs[key] = None
    return _thumbs[key]


class Tile(Gtk.Overlay):
    """收到的一样东西：双击打开（文字是复制），能拖出去，右键菜单。"""

    def __init__(self, panel, item):
        super().__init__(css_classes=["ts-tile"], overflow=Gtk.Overflow.HIDDEN, width_request=60, height_request=60)
        self.panel, self.item = panel, item
        when = datetime.fromtimestamp(item["time"])
        self.set_tooltip_text(f"{when.month}月{when.day}日 {when:%H:%M} · {item['name'] or item['text'][:200]}")
        self.set_child(self._face())
        click = Gtk.GestureClick(button=0)
        click.connect("released", self._clicked)
        self.add_controller(click)
        drag = Gtk.DragSource(actions=Gdk.DragAction.COPY)
        drag.connect("prepare", self._prepare)
        drag.connect("drag-begin", lambda *_: panel.dragging(True))
        drag.connect("drag-end", lambda *_: panel.dragging(False))
        self.add_controller(drag)
        if not panel.show_history:
            close = Gtk.Button(icon_name="window-close-symbolic", css_classes=["ts-close"], halign=Gtk.Align.END,
                               valign=Gtk.Align.START, visible=False)
            close.connect("clicked", lambda _: panel.store.hide_items([item]))
            self.add_overlay(close)
            motion = Gtk.EventControllerMotion()
            motion.connect("enter", lambda *_: close.set_visible(True))
            motion.connect("leave", lambda *_: close.set_visible(False))
            self.add_controller(motion)

    def _face(self):
        item = self.item
        if item["text"] is not None:
            return Gtk.Label(label=item["text"][:80], wrap=True, wrap_mode=Pango.WrapMode.WORD_CHAR, lines=4, max_width_chars=1,
                             ellipsize=Pango.EllipsizeMode.END, css_classes=["ts-snippet"])
        thumb = _thumbnail(item["path"]) if is_image(item["path"]) else None
        if thumb:
            # 盖在固定大小的底上，图片自己的宽高不会撑大格子
            face = Gtk.Overlay(child=Gtk.Box(width_request=60, height_request=60))
            face.add_overlay(Gtk.Picture(paintable=thumb, content_fit=Gtk.ContentFit.COVER, can_shrink=True))
            return face
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, valign=Gtk.Align.CENTER, spacing=2)
        kind, _ = Gio.content_type_guess(item["name"], None)
        box.append(Gtk.Image(gicon=Gio.content_type_get_icon(kind), pixel_size=28))
        box.append(Gtk.Label(label=item["name"], ellipsize=Pango.EllipsizeMode.MIDDLE, max_width_chars=1, hexpand=True,
                             css_classes=["ts-snippet"]))
        return box

    def _clicked(self, gesture, presses, x, y):
        if gesture.get_current_button() == 3:
            items = [("复制", lambda: self.panel.transfer.copy_item(self.item))]
            if self.item["path"]:
                items.append(("在文件管理器中显示", self._reveal))
            if self.panel.show_history:
                items += [None, ("删除这条记录", lambda: self.panel.store.delete_item(self.item))]
            self.panel.menu_open(True)
            popup_menu(self, items, x, y, lambda: self.panel.menu_open(False))
        elif gesture.get_current_button() == 1 and presses == 2:
            if self.item["text"] is not None:
                self.panel.transfer.copy_item(self.item)
            else:
                self._launch("launch")

    def _reveal(self):
        self._launch("open_containing_folder")

    def _launch(self, how):
        launcher = Gtk.FileLauncher.new(Gio.File.new_for_path(self.item["path"]))

        def done(_, res):
            try:
                getattr(launcher, how + "_finish")(res)
            except GLib.Error as e:
                if not e.matches(Gtk.dialog_error_quark(), Gtk.DialogError.DISMISSED):
                    self.panel.store.toast("打不开：" + ("文件已经不在了" if not os.path.exists(self.item["path"]) else e.message))
        getattr(launcher, how)(None, None, done)

    def _prepare(self, source, _x, _y):
        if self.item["text"] is not None:
            return Gdk.ContentProvider.new_for_value(self.item["text"])
        if not os.path.exists(self.item["path"]):
            return None
        source.set_icon(Gtk.WidgetPaintable.new(self), 30, 30)
        return Gdk.ContentProvider.new_for_value(Gdk.FileList.new_from_list([Gio.File.new_for_path(self.item["path"])]))


class DevicePanel(Gtk.Box):
    def __init__(self, store, transfer, key):
        super().__init__(orientation=Gtk.Orientation.VERTICAL, spacing=8, css_classes=["ts-panel"], width_request=300)
        self.store, self.transfer, self.key = store, transfer, key
        self.show_history, self.limit = False, PAGE
        self.dragging = self.menu_open = lambda on: None  # 外面的窗口接上：这时候不要自动收起
        self._signature = None
        self._scroll = None

    def _items(self):
        return self.store.history_from(self.key) if self.show_history else self.store.recent(self.key)

    def rebuild(self):
        """内容没变就不重画，返回有没有重画。"""
        store, key = self.store, self.key
        dev, items = store.device(key), self._items()
        requests, sends, receiving = store.requests_from(key), store.sends_to(key), store.receiving_from(key)
        shown = items[:self.limit if self.show_history else 12]
        signature = repr((store.display_name(key), dev and dev["deviceModel"], network_line(dev), [i for i, _ in requests],
                          sends, receiving, self.show_history, len(items), [(r["time"], r["name"]) for r in shown]))
        if signature == self._signature:
            return False
        self._signature = signature
        position = self._scroll.get_vadjustment().get_value() if self._scroll else 0
        self._scroll = None
        while child := self.get_first_child():
            self.remove(child)

        self.append(label(store.display_name(key), "ts-title"))
        self.append(label(" · ".join(filter(None, [dev and dev["deviceModel"], network_line(dev)])), "ts-dim"))
        for request_id, ev in requests:
            self.append(label(f"要发给你 {request_line(ev)}，共 {human_size(ev['total'])}", "ts-strong"))
            self.append(request_buttons(store, request_id))
        for ev in sends:
            self.append(label(send_line(ev), "error" if ev["state"] == "failed" else "ts-accent"))
        for ev in receiving:
            self.append(label(f"正在收：{human_size(ev['got'])} / {human_size(ev['total'])}", "ts-accent"))

        if self.show_history:
            self.append(label(f"全部 {len(items)} 条" if items else "还没收到过它的东西", "ts-dim"))
        elif shown:
            header = Gtk.Box()
            header.append(label("最近收到", "ts-dim", hexpand=True))
            clear = Gtk.Button(label="清空", css_classes=["ts-link"], tooltip_text="从面板拿掉，历史里还能看到")
            clear.connect("clicked", lambda _: store.hide_items(store.recent(key)))
            header.append(clear)
            self.append(header)
        else:
            self.append(label("没有记录", "ts-dim"))
        if shown:
            grid = Gtk.Grid(row_spacing=8, column_spacing=8, halign=Gtk.Align.START)
            for i, item in enumerate(shown):
                grid.attach(Tile(self, item), i % 4, i // 4, 1, 1)
            self.append(self._scroller(grid, position, len(items) > len(shown)) if self.show_history else grid)

        footer = Gtk.Box(spacing=6)
        footer.append(label("拖到球上或按 Ctrl+V 发送", "ts-hint", hexpand=True))
        footer.append(button("截图", lambda: self.transfer.screenshot(key), icon="camera-photo-symbolic"))
        footer.append(button("收起" if self.show_history else "历史", self._toggle_history,
                             icon="pan-up-symbolic" if self.show_history else "document-open-recent-symbolic"))
        self.append(footer)
        return True

    def _scroller(self, grid, position, more):
        scroll = self._scroll = Gtk.ScrolledWindow(child=grid, hscrollbar_policy=Gtk.PolicyType.NEVER,
                                                   propagate_natural_height=True, max_content_height=340)

        def restore():
            scroll.get_vadjustment().set_value(position)
            return GLib.SOURCE_REMOVE
        GLib.idle_add(restore)

        def load_more(_, edge):
            if more and edge == Gtk.PositionType.BOTTOM:
                self.limit += PAGE
                self.store.changed()
        scroll.connect("edge-reached", load_more)
        return scroll

    def _toggle_history(self):
        self.show_history, self.limit = not self.show_history, PAGE
        self.store.changed()

    def collapse(self):
        self.show_history, self.limit, self._signature = False, PAGE, None


def request_card(store, request_id, ev):
    """没开球的设备发来的请求。"""
    box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8)
    box.append(label(f"{ev['from'] or '有人'} 要发给你 {request_line(ev)}", "ts-strong"))
    box.append(label(f"共 {human_size(ev['total'])} · 经{via_label(ev['via'])}", "ts-dim"))
    box.append(request_buttons(store, request_id))
    return box
