"""主窗口：设备列表、最近的文字、设置；还有改名、手动添加、选文件这些对话框。
没有 layer-shell 的桌面（GNOME、X11）没有悬浮球，就往这个窗口的设备行上拖。"""
import os

from gi.repository import Adw, Gdk, Gio, GLib, Gtk

from bubble import icon_texture
from panel import DevicePanel, popup_menu, request_card
from store import APP_ID, CONFIG_DIR, ICONS, network_line
from transfer import DROP_TYPES

MODES = [("off", "每次都问"), ("tailnet", "仅自己的设备"), ("all", "谁发都收")]
KEEPS = [(3600, "1 小时"), (6 * 3600, "6 小时"), (86400, "24 小时"), (3 * 86400, "3 天"), (7 * 86400, "7 天")]
AUTOSTART = os.path.join(os.path.dirname(CONFIG_DIR), "autostart", APP_ID + ".desktop")


def autostart_enabled():
    return os.path.exists(AUTOSTART)


def set_autostart(on, command):
    if on:
        os.makedirs(os.path.dirname(AUTOSTART), exist_ok=True)
        with open(AUTOSTART, "w", encoding="utf-8") as f:
            f.write(f"[Desktop Entry]\nType=Application\nName=TailSend\nExec={command} --hidden\nIcon={APP_ID}\n")
    elif autostart_enabled():
        os.remove(AUTOSTART)


class Dialogs:
    def __init__(self, app, store, transfer):
        self.app, self.store, self.transfer = app, store, transfer

    def _form(self, title, rows, on_ok):
        window = Adw.Window(application=self.app, title=title, default_width=380, resizable=False)
        group = Adw.PreferencesGroup(margin_top=12, margin_bottom=18, margin_start=18, margin_end=18)
        for row in rows:
            group.add(row)
        cancel, ok = Gtk.Button(label="取消"), Gtk.Button(label="好", css_classes=["suggested-action"])
        cancel.connect("clicked", lambda _: window.close())
        ok.connect("clicked", lambda _: on_ok() is not False and window.close())
        header = Adw.HeaderBar(show_end_title_buttons=False, show_start_title_buttons=False)
        header.pack_start(cancel)
        header.pack_end(ok)
        view = Adw.ToolbarView(content=group)
        view.add_top_bar(header)
        window.set_content(view)
        window.set_default_widget(ok)
        window.present()

    def rename(self, key):
        info = self.store.custom(key)
        name = Adw.EntryRow(title="显示名，留空恢复自动", text=info.get("name", ""), activates_default=True)
        short = Adw.EntryRow(title="简称，最多 6 个字，显示在球上", text=info.get("short", ""), activates_default=True)
        icon = Adw.ComboRow(title="图标", model=Gtk.StringList.new(["自动"] + [title for _, title in ICONS]))
        names = [""] + [n for n, _ in ICONS]
        icon.set_selected(names.index(info.get("icon", "")))

        def save():
            entry = {"name": name.get_text().strip(), "short": short.get_text().strip()[:6], "icon": names[icon.get_selected()]}
            table = {k: v for k, v in self.store.get("deviceNames").items() if k != key}
            entry = {k: v for k, v in entry.items() if v}
            self.store.set("deviceNames", {**table, key: entry} if entry else table)
        self._form("改名", [name, short, icon], save)

    def add_device(self):
        host = Adw.EntryRow(title="IP 或 tailnet 名字，比如 100.64.0.2", activates_default=True)
        name = Adw.EntryRow(title="名字，比如 平板", activates_default=True)
        port = Adw.SpinRow.new_with_range(1, 65535, 1)
        port.set_title("端口")
        port.set_value(53317)

        def save():
            h = host.get_text().strip()
            if not h:
                return False
            self.store.add_favorite(name.get_text().strip() or h, h, int(port.get_value()))
        self._form("手动添加设备", [host, name, port], save)

    def pick_files(self, key):
        dialog = Gtk.FileDialog(title=f"发给 {self.store.display_name(key)}")

        def done(_, res):
            try:
                files = dialog.open_multiple_finish(res)
            except GLib.Error:
                return  # 取消了
            self.transfer.send_paths(key, [f.get_path() for f in files if f.get_path()])
        dialog.open_multiple(None, None, done)


class MainWindow(Adw.ApplicationWindow):
    def __init__(self, app, store, transfer, dialogs, floating, command):
        super().__init__(application=app, title="TailSend", default_width=480, default_height=720)
        self.store, self.transfer, self.dialogs, self.floating = store, transfer, dialogs, floating
        self._signature = None
        self._rows = []
        page = Adw.PreferencesPage()

        self.devices = Adw.PreferencesGroup(title="设备", description=(
            "打开开关就有一个悬浮球，把东西拖到球上就发给它" if floating else
            "这个桌面不支持悬浮球（要 wlr-layer-shell），把东西拖到下面的设备上发送"))
        tools = Gtk.Box(spacing=6)
        for icon, tip, fn in (("list-add-symbolic", "手动添加设备", dialogs.add_device),
                              ("view-refresh-symbolic", "重新找设备", self._search)):
            b = Gtk.Button(icon_name=icon, tooltip_text=tip, css_classes=["flat"])
            b.connect("clicked", lambda _, fn=fn: fn())
            tools.append(b)
        self.devices.set_header_suffix(tools)
        page.add(self.devices)

        network = Adw.PreferencesGroup(title="网络")
        self.tailnet, self.lan = Adw.ActionRow(title="tailnet"), Adw.SwitchRow(title="局域网", active=store.get("lan"))
        self.lan.connect("notify::active", lambda r, _: store.set("lan", r.get_active()))
        network.add(self.tailnet)
        network.add(self.lan)
        page.add(network)
        page.add(self._receive_group())
        page.add(self._other_group(command))

        view = Adw.ToolbarView(content=page)
        view.add_top_bar(Adw.HeaderBar())
        self.set_content(view)
        store.observe(self.refresh)
        self.connect("close-request", lambda _: store.unobserve(self.refresh) and False)
        self.refresh()

    def _search(self):
        self.store.core.refresh()
        self.store.toast("正在找…")

    # 设置
    def _switch(self, title, name, subtitle=""):
        row = Adw.SwitchRow(title=title, subtitle=subtitle, active=self.store.get(name))
        row.connect("notify::active", lambda r, _: self.store.set(name, r.get_active()))
        return row

    def _choice(self, title, name, options):
        row = Adw.ComboRow(title=title, model=Gtk.StringList.new([text for _, text in options]))
        values = [v for v, _ in options]
        row.set_selected(values.index(self.store.get(name)))
        row.connect("notify::selected", lambda r, _: self.store.set(name, values[r.get_selected()]))
        return row

    def _entry(self, row, name, required=False):
        row.set_text(self.store.get(name))
        row.set_show_apply_button(True)

        def apply(_):
            if row.get_text().strip() or not required:
                self.store.set(name, row.get_text().strip())
        row.connect("apply", apply)
        return row

    def _receive_group(self):
        group = Adw.PreferencesGroup(title="接收")
        group.add(self._entry(Adw.EntryRow(title="设备名"), "alias", required=True))
        group.add(self._entry(Adw.PasswordEntryRow(title="PIN，留空不要"), "pin"))
        group.add(self._choice("自动接收", "autoMode", MODES))
        self.folder = Adw.ActionRow(title="保存到", subtitle=self.store.get("saveDir"), subtitle_lines=1)
        for icon, tip, fn in (("folder-open-symbolic", "打开", self.open_folder), ("document-edit-symbolic", "选择…", self._pick_folder)):
            b = Gtk.Button(icon_name=icon, tooltip_text=tip, css_classes=["flat"], valign=Gtk.Align.CENTER)
            b.connect("clicked", lambda _, fn=fn: fn())
            self.folder.add_suffix(b)
        group.add(self.folder)
        group.add(self._switch("图片复制到剪贴板", "copyImages"))
        group.add(self._switch("图片超过 1 MB 先压缩再复制", "compressImages", "只影响剪贴板，原图照样保存"))
        group.add(self._switch("其他文件复制到剪贴板", "copyFiles", "文件管理器里能粘贴"))
        group.add(self._switch("自己设备发来的文字复制到剪贴板", "copyTexts"))
        return group

    def _other_group(self, command):
        group = Adw.PreferencesGroup(title="其他")
        group.add(self._choice("面板显示多久以内收到的", "panelKeep", KEEPS))
        if self.floating:
            group.add(self._switch("离线设备的球先藏起来", "hideOffline", "在线了再出现"))
        start = Adw.SwitchRow(title="登录时自动启动", active=autostart_enabled())
        start.connect("notify::active", lambda r, _: set_autostart(r.get_active(), command))
        group.add(start)
        group.add(Adw.ActionRow(title="本机指纹", subtitle=self.store.core.fingerprint()[:24] + "…"))
        return group

    def open_folder(self):
        path = self.store.get("saveDir")
        os.makedirs(path, exist_ok=True)
        Gio.AppInfo.launch_default_for_uri(Gio.File.new_for_path(path).get_uri(), None)

    def _pick_folder(self):
        dialog = Gtk.FileDialog(title="收到的东西保存到")

        def done(_, res):
            try:
                path = dialog.select_folder_finish(res).get_path()
            except GLib.Error:
                return
            if path:
                self.store.set("saveDir", path)
                self.folder.set_subtitle(path)
        dialog.select_folder(self, None, done)

    # 设备列表
    def refresh(self):
        s = self.store
        st = s.status
        running = st.get("state") == "running"
        self.tailnet.set_subtitle(f"{st.get('name', '')}（{st.get('ip', '')}）" if running else "没连上（用的是系统的 Tailscale）")
        self.lan.set_subtitle(st.get("lanError") or ("在 53317 端口接收" if st.get("lan") else "关着"))
        bubbles = s.get("bubbles")
        keys = [d["key"] for d in s.devices] + [k for k in bubbles if not s.device(k)]
        signature = repr([(k, s.display_name(k), network_line(s.device(k)), s.icon(k), k in bubbles,
                           (s.device(k) or {}).get("favorite")) for k in keys])
        if signature == self._signature:
            return
        self._signature = signature
        for row in self._rows:
            self.devices.remove(row)
        self._rows = [self._row(k) for k in keys] or [Adw.ActionRow(title="还没找到设备", subtitle="在另一台设备上打开 TailSend 或 LocalSend")]
        for row in self._rows:
            self.devices.add(row)

    def _row(self, key):
        s = self.store
        row = Adw.ActionRow(title=GLib.markup_escape_text(s.display_name(key)), subtitle=network_line(s.device(key)))
        row.add_prefix(Gtk.Image(paintable=icon_texture(s.icon(key)), pixel_size=26))
        if self.floating:
            switch = Gtk.Switch(active=key in s.get("bubbles"), valign=Gtk.Align.CENTER, tooltip_text="悬浮球")
            switch.connect("notify::active", lambda w, _: (self.floating.turn_on if w.get_active() else s.remove_bubble)(key))
            row.add_suffix(switch)
        else:
            row.set_activatable(True)
            row.connect("activated", lambda _: open_panel_window(self, key))
        more = Gtk.Button(icon_name="view-more-symbolic", css_classes=["flat"], valign=Gtk.Align.CENTER, tooltip_text="更多")
        more.connect("clicked", lambda b: popup_menu(b, self._menu(key)))
        row.add_suffix(more)
        drop = Gtk.DropTarget.new(DROP_TYPES[0], Gdk.DragAction.COPY)
        drop.set_gtypes(DROP_TYPES)
        drop.connect("drop", lambda _t, value, _x, _y: self.transfer.send_value(key, value))
        row.add_controller(drop)
        return row

    def _menu(self, key):
        t, dev = self.transfer, self.store.device(key) or {}
        items = [("发送剪贴板", lambda: t.send_clipboard(key)), ("选择文件发送…", lambda: self.dialogs.pick_files(key)),
                 ("截图发送…", lambda: t.screenshot(key)), ("收到的东西…", lambda: open_panel_window(self, key)), None,
                 ("改名…", lambda: self.dialogs.rename(key))]
        if dev.get("favorite"):
            items.append(("从手动添加里删掉", lambda: self.store.remove_favorite(dev["favHost"])))
        return items


def open_panel_window(parent, key):
    """普通窗口里的设备面板。"""
    store = parent.store
    window = Adw.Window(application=parent.get_application(), title=store.display_name(key), resizable=False)
    panel = DevicePanel(store, parent.transfer, key)
    panel.remove_css_class("ts-panel")
    for side in ("top", "bottom", "start", "end"):
        getattr(panel, f"set_margin_{side}")(14)
    view = Adw.ToolbarView(content=panel)
    view.add_top_bar(Adw.HeaderBar())
    window.set_content(view)
    store.last_seen[key] = GLib.get_real_time() / 1e6
    store.observe(panel.rebuild)
    window.connect("close-request", lambda _: store.unobserve(panel.rebuild) and False)
    panel.rebuild()
    window.present()


class PlainNotices:
    """没有 layer-shell 时：提示走系统通知，请求弹普通窗口。"""

    def __init__(self, app, store):
        self.app, self.store = app, store
        self.windows = {}
        store.toast = self.toast
        store.observe(self.refresh)

    def toast(self, text):
        note = Gio.Notification.new("TailSend")
        note.set_body(text)
        self.app.send_notification("toast", note)

    def refresh(self):
        for request_id in [i for i in self.windows if i not in self.store.requests]:
            self.windows.pop(request_id).destroy()
        for request_id, ev in self.store.requests.items():
            if request_id not in self.windows:
                box = request_card(self.store, request_id, ev)
                for side in ("top", "bottom", "start", "end"):
                    getattr(box, f"set_margin_{side}")(18)
                window = self.windows[request_id] = Gtk.Window(application=self.app, title="TailSend", child=box, default_width=320)
                window.connect("close-request", lambda _, i=request_id: self.store.respond(i, False) or False)
                window.present()
