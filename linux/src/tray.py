"""托盘图标：直接说 StatusNotifierItem + dbusmenu 协议（GTK4 没有托盘，这样不用多装库）。
桌面没有托盘时什么都不发生，再次运行 tailsend 一样能打开窗口。"""
import os

from gi.repository import Gio, GLib

from store import APP_ID

WATCHER = "org.kde.StatusNotifierWatcher"
XML = """<node>
<interface name="org.kde.StatusNotifierItem">
  <property name="Category" type="s" access="read"/><property name="Id" type="s" access="read"/>
  <property name="Title" type="s" access="read"/><property name="Status" type="s" access="read"/>
  <property name="IconName" type="s" access="read"/><property name="IconThemePath" type="s" access="read"/>
  <property name="ItemIsMenu" type="b" access="read"/><property name="Menu" type="o" access="read"/>
  <method name="Activate"><arg type="i" direction="in"/><arg type="i" direction="in"/></method>
  <method name="SecondaryActivate"><arg type="i" direction="in"/><arg type="i" direction="in"/></method>
  <method name="ContextMenu"><arg type="i" direction="in"/><arg type="i" direction="in"/></method>
  <method name="Scroll"><arg type="i" direction="in"/><arg type="s" direction="in"/></method>
</interface>
<interface name="com.canonical.dbusmenu">
  <property name="Version" type="u" access="read"/><property name="Status" type="s" access="read"/>
  <property name="TextDirection" type="s" access="read"/><property name="IconThemePath" type="as" access="read"/>
  <method name="GetLayout"><arg type="i" direction="in"/><arg type="i" direction="in"/><arg type="as" direction="in"/>
    <arg type="u" direction="out"/><arg type="(ia{sv}av)" direction="out"/></method>
  <method name="GetGroupProperties"><arg type="ai" direction="in"/><arg type="as" direction="in"/>
    <arg type="a(ia{sv})" direction="out"/></method>
  <method name="GetProperty"><arg type="i" direction="in"/><arg type="s" direction="in"/><arg type="v" direction="out"/></method>
  <method name="Event"><arg type="i" direction="in"/><arg type="s" direction="in"/><arg type="v" direction="in"/>
    <arg type="u" direction="in"/></method>
  <method name="EventGroup"><arg type="a(isvu)" direction="in"/><arg type="ai" direction="out"/></method>
  <method name="AboutToShow"><arg type="i" direction="in"/><arg type="b" direction="out"/></method>
  <method name="AboutToShowGroup"><arg type="ai" direction="in"/><arg type="ai" direction="out"/>
    <arg type="ai" direction="out"/></method>
  <signal name="LayoutUpdated"><arg type="u"/><arg type="i"/></signal>
</interface></node>"""


class Tray:
    def __init__(self, bus, icon_path, activate, items):
        """items：[(文字, 函数)]，None 是分隔线。"""
        self.bus, self.activate, self.items = bus, activate, items
        self.name = f"org.kde.StatusNotifierItem-{os.getpid()}-1"
        text = GLib.Variant.new_string
        self.properties = {
            "Category": text("ApplicationStatus"), "Id": text(APP_ID), "Title": text("TailSend"), "Status": text("Active"),
            "IconName": text(APP_ID), "IconThemePath": text(icon_path), "ItemIsMenu": GLib.Variant("b", False),
            "Menu": GLib.Variant("o", "/MenuBar"),
        }
        self.menu_properties = {"Version": GLib.Variant("u", 3), "Status": text("normal"), "TextDirection": text("ltr"),
                                "IconThemePath": GLib.Variant("as", [])}
        item, menu = Gio.DBusNodeInfo.new_for_xml(XML).interfaces
        bus.register_object_with_closures2("/StatusNotifierItem", item, self._item_call,
                                           lambda *a: self.properties[a[4]], None)
        bus.register_object_with_closures2("/MenuBar", menu, self._menu_call, lambda *a: self.menu_properties[a[4]], None)
        Gio.bus_own_name_on_connection(bus, self.name, Gio.BusNameOwnerFlags.NONE, None, None)
        # 状态栏重启以后要重新登记
        Gio.bus_watch_name_on_connection(bus, WATCHER, Gio.BusNameWatcherFlags.NONE, self._register, None)

    def _register(self, *_):
        self.bus.call(WATCHER, "/StatusNotifierWatcher", WATCHER, "RegisterStatusNotifierItem",
                      GLib.Variant("(s)", (self.name,)), None, Gio.DBusCallFlags.NONE, -1, None, None)

    def _item_call(self, _bus, _sender, _path, _iface, method, _params, invocation):
        if method == "Activate":
            self.activate()
        invocation.return_value(None)

    def _entry(self, i):
        item = self.items[i - 1]
        return {"type": GLib.Variant("s", "separator")} if item is None else {"label": GLib.Variant("s", item[0])}

    def _click(self, i, event):
        if event == "clicked" and 0 < i <= len(self.items) and self.items[i - 1]:
            GLib.idle_add(lambda: self.items[i - 1][1]() and False)

    def _menu_call(self, _bus, _sender, _path, _iface, method, params, invocation):
        args, out = params.unpack(), None
        every = range(1, len(self.items) + 1)
        if method == "GetLayout":
            children = [GLib.Variant("(ia{sv}av)", (i, self._entry(i), [])) for i in every] if args[0] == 0 else []
            root = {"children-display": GLib.Variant("s", "submenu")} if args[0] == 0 else self._entry(args[0])
            out = GLib.Variant("(u(ia{sv}av))", (1, (args[0], root, children)))
        elif method == "GetGroupProperties":
            out = GLib.Variant("(a(ia{sv}))", ([(i, self._entry(i)) for i in (args[0] or every) if i in every],))
        elif method == "GetProperty":
            out = GLib.Variant("(v)", (self._entry(args[0]).get(args[1], GLib.Variant("s", "")),))
        elif method == "Event":
            self._click(args[0], args[1])
        elif method == "EventGroup":
            for i, event, _data, _time in args[0]:
                self._click(i, event)
            out = GLib.Variant("(ai)", ([],))
        elif method == "AboutToShow":
            out = GLib.Variant("(b)", (False,))
        elif method == "AboutToShowGroup":
            out = GLib.Variant("(aiai)", ([], []))
        invocation.return_value(out)
