"""TailSend Linux 版：托盘小工具，每台设备一个悬浮球。兼容 LocalSend 收发（Go 核心）。"""
import ctypes
import os
import signal
import sys

try:  # 要赶在 GTK 之前载入，不然它接管不了 Wayland 的窗口（gtk4-layer-shell 的要求）
    ctypes.CDLL("libgtk4-layer-shell.so.0")
except OSError:
    pass

import gi
gi.require_version("Gtk", "4.0")
gi.require_version("Adw", "1")
from gi.repository import Adw, Gdk, Gio, GLib, GLibUnix, Gtk

from core import Core
from store import APP_ID, DATA_DIR, Store
from transfer import Transfer, clean_drops
from tray import Tray
from window import Dialogs, MainWindow, PlainNotices

HERE = os.path.dirname(os.path.abspath(__file__))
CSS = """
window.ts-layer { background: none; box-shadow: none; }
.ts-layer :drop(active) { box-shadow: none; outline: none; }
.ts-panel { background: alpha(@window_bg_color, 0.97); color: @window_fg_color; border-radius: 14px; padding: 14px;
            border: 1px solid alpha(@window_fg_color, 0.12); }
.ts-toast { background: rgba(0, 0, 0, 0.78); color: white; border-radius: 10px; padding: 9px 14px; font-size: 13px; }
.ts-title { font-size: 14px; font-weight: bold; }
.ts-strong { font-size: 12px; font-weight: bold; }
.ts-accent { font-size: 12px; color: #0a84ff; }
.ts-dim { font-size: 11px; opacity: 0.6; }
.ts-hint { font-size: 11px; opacity: 0.4; }
.ts-snippet { font-size: 9px; padding: 3px; }
.ts-tile { background: alpha(@window_fg_color, 0.07); border-radius: 10px; }
.ts-pill { min-height: 26px; padding: 0 10px; border-radius: 8px; font-size: 11.5px; font-weight: 500;
           background: alpha(@window_fg_color, 0.08); }
.ts-pill:hover { background: alpha(@window_fg_color, 0.14); }
.ts-pill.ts-primary { background: #0a84ff; color: white; }
.ts-link { all: unset; font-size: 11px; color: #0a84ff; }
.ts-close { min-width: 16px; min-height: 16px; padding: 0; margin: 3px; border-radius: 8px; -gtk-icon-size: 10px;
            background: rgba(0, 0, 0, 0.6); color: white; }
"""


class App(Adw.Application):
    def __init__(self):
        super().__init__(application_id=APP_ID, flags=Gio.ApplicationFlags.HANDLES_COMMAND_LINE)
        self.add_main_option("hidden", 0, GLib.OptionFlags.NONE, GLib.OptionArg.NONE, "启动时不打开窗口（自动启动用）", None)
        self.window = None

    def do_startup(self):
        Adw.Application.do_startup(self)
        core = Core()
        self.store = Store(core)
        error = core.start(os.path.join(DATA_DIR, "core"), self.store.get("saveDir"))
        if error:
            sys.exit(f"TailSend 启动不了：{error}")
        core.on_event = self.store.handle
        self.store.push_config()
        clean_drops()
        style = Gtk.CssProvider()
        style.load_from_string(CSS)
        Gtk.StyleContext.add_provider_for_display(Gdk.Display.get_default(), style, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)

        self.transfer = Transfer(self.store)
        self.store.copy_text = self.transfer.copy_text
        self.store.copy_received = self.transfer.copy_received
        self.dialogs = Dialogs(self, self.store, self.transfer)
        self.floating = self._floating()
        if not self.floating:
            self.notices = PlainNotices(self, self.store)
        icons = os.path.join(HERE, "..", "data", "icons")  # 在仓库里直接跑时；装好以后图标在系统主题目录
        icons = os.path.abspath(icons) if os.path.isdir(icons) else ""
        if icons:
            Gtk.IconTheme.get_for_display(Gdk.Display.get_default()).add_search_path(icons)
        self.tray = Tray(self.get_dbus_connection(), icons, self.open_window, [
            ("打开 TailSend", self.open_window), ("重新找设备", core.refresh), None, ("退出 TailSend", self.quit)])
        self.store.refresh()
        GLib.timeout_add_seconds(5, self.store.refresh)
        core.refresh()
        # 局域网设备 2 分钟没消息核心就当它离线，这边隔一会儿公告一次，对方会回应
        GLib.timeout_add_seconds(60, lambda: core.refresh() or True)
        self.hold()  # 关了窗口也继续收

    def _floating(self):
        try:
            gi.require_version("Gtk4LayerShell", "1.0")
            from gi.repository import Gtk4LayerShell
        except (ValueError, ImportError):
            return None
        if "Wayland" not in type(Gdk.Display.get_default()).__name__ or not Gtk4LayerShell.is_supported():
            return None
        from floating import Floating
        return Floating(self.store, self.transfer, self.dialogs)

    def do_command_line(self, line):
        if not line.get_options_dict().contains("hidden"):
            self.open_window()
        return 0

    def open_window(self):
        if not self.window:
            command = os.environ.get("TAILSEND_COMMAND") or f"/usr/bin/python3 {os.path.join(HERE, 'main.py')}"
            self.window = MainWindow(self, self.store, self.transfer, self.dialogs, self.floating, command)
            self.window.connect("close-request", self._window_closed)
        self.window.present()

    def _window_closed(self, _):
        self.window = None
        return False


if __name__ == "__main__":
    GLib.set_prgname(APP_ID)
    GLib.set_application_name("TailSend")
    app = App()
    for number in (signal.SIGINT, signal.SIGTERM):
        GLibUnix.signal_add(GLib.PRIORITY_DEFAULT, number, app.quit)
    sys.exit(app.run(sys.argv))
