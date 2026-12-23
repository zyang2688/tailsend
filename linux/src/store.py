"""整个 App 的状态：设置、设备、收发进度、收到的历史。对应 Mac 版的 Store.swift。"""
import json
import os
import threading
import time

from gi.repository import Gio, GLib

APP_ID = "io.github.zyang2688.tailsend"
CONFIG_DIR = os.path.join(GLib.get_user_config_dir(), "tailsend")
DATA_DIR = os.path.join(GLib.get_user_data_dir(), "tailsend")
CACHE_DIR = os.path.join(GLib.get_user_cache_dir(), "tailsend")
LAUNCHED = time.time()


def distro():
    return GLib.get_os_info("NAME") or "Linux"


DEFAULTS = {
    "alias": GLib.get_host_name(),
    "pin": "",
    "autoMode": "tailnet",  # off 每次问；tailnet 只对自己的设备不问；all 谁发都收
    "lan": True,
    "saveDir": GLib.get_user_special_dir(GLib.UserDirectory.DIRECTORY_DOWNLOAD) or os.path.expanduser("~/Downloads"),
    "copyImages": True,
    "compressImages": True,
    "copyFiles": True,
    "copyTexts": True,
    "hideOffline": True,
    "panelKeep": 86400,
    "favorites": [],  # [{name, host, port}]
    "bubbles": {},  # key → {alias, x, y, monitor, autoIcon}
    "deviceNames": {},  # key → {name, short, icon}，和球的开关分开存，隐藏球不会丢
}
CORE_KEYS = {"alias", "pin", "autoMode", "lan", "favorites"}


def in_background(work, done=None):
    """work 在后台线程跑，done(结果, 出错) 回到主线程。"""
    def run():
        result = error = None
        try:
            result = work()
        except Exception as e:  # 后台线程里的错误要带回主线程提示
            error = e
        if done:
            GLib.idle_add(lambda: done(result, error) and False)
    threading.Thread(target=run, daemon=True).start()


def write_json(path, value):
    """先写临时文件再改名，中途断电不会留下半个文件。"""
    os.makedirs(os.path.dirname(path), mode=0o700, exist_ok=True)
    tmp = path + ".tmp"
    with open(os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w", encoding="utf-8") as f:
        json.dump(value, f, ensure_ascii=False)
    os.replace(tmp, path)


def read_json(path, fallback):
    try:
        with open(path, encoding="utf-8") as f:
            value = json.load(f)
        return value if isinstance(value, type(fallback)) else fallback
    except (OSError, ValueError):
        return fallback


class Store:
    def __init__(self, core):
        self.core = core
        self.settings_file = os.path.join(CONFIG_DIR, "settings.json")
        self.history_file = os.path.join(DATA_DIR, "history.json")
        self._settings = read_json(self.settings_file, {})
        self.history = read_json(self.history_file, [])
        self.devices = []
        self.status = {}
        self.requests = {}  # 等你点“接收 / 拒绝”的：id → 事件
        self.sends = {}  # 进行中的发送：id → 最近的事件
        self.receiving = {}  # 正在收：会话 id → 最近的事件
        self.last_seen = {}  # 上次打开某台设备面板的时间
        self._session_files = {}
        self._observers = []
        self._queued = False
        self._status_busy = False
        # 由界面接上
        self.toast = lambda text: None
        self.copy_text = lambda text: None
        self.copy_received = lambda items: None
        self.request_arrived = lambda event: None

    # 设置
    def get(self, name):
        return self._settings.get(name, DEFAULTS[name])

    def set(self, name, value):
        self._settings[name] = value
        write_json(self.settings_file, self._settings)
        if name in CORE_KEYS:
            self.push_config()
        elif name == "saveDir":
            self.core.set_save_dir(value)
        self.changed()

    def push_config(self):
        mode = self.get("autoMode")
        self.core.set_config({
            "alias": self.get("alias"), "deviceModel": distro(), "deviceType": "desktop", "pin": self.get("pin"),
            "autoAccept": mode == "all", "autoAcceptTailnet": mode == "tailnet",
            "lan": self.get("lan"), "favorites": self.get("favorites"),
        })

    def update_bubble(self, key, **fields):
        bubbles = dict(self.get("bubbles"))
        bubbles[key] = {**bubbles.get(key, {}), **fields}
        self.set("bubbles", bubbles)

    def remove_bubble(self, key):
        self.set("bubbles", {k: v for k, v in self.get("bubbles").items() if k != key})

    def add_favorite(self, name, host, port):
        rest = [f for f in self.get("favorites") if f["host"].lower() != host.lower()]
        self.set("favorites", rest + [{"name": name, "host": host, "port": port}])

    def remove_favorite(self, host):
        self.set("favorites", [f for f in self.get("favorites") if f["host"].lower() != host.lower()])

    # 查询
    def device(self, key):
        return next((d for d in self.devices if d["key"] == key), None)

    def custom(self, key):
        return self.get("deviceNames").get(key, {})

    def display_name(self, key):
        """自己起的名字优先，没有就用设备报的，设备不在就用上次记下的。"""
        dev = self.device(key) or {}
        return (self.custom(key).get("name") or dev.get("alias") or dev.get("favHost")
                or self.get("bubbles").get(key, {}).get("alias") or "设备")

    def icon(self, key):
        dev = self.device(key)
        return (self.custom(key).get("icon") or (dev and auto_icon(dev["deviceType"], dev["deviceModel"]))
                or self.get("bubbles").get(key, {}).get("autoIcon") or "phone")

    def requests_from(self, key):
        return sorted((i, e) for i, e in self.requests.items() if e.get("fingerprint") == key)

    def sends_to(self, key):
        return [e for e in self.sends.values() if e.get("device") == key]

    def receiving_from(self, key):
        return [e for e in self.receiving.values() if e.get("fingerprint") == key]

    def history_from(self, key):
        return [r for r in self.history if r["fingerprint"] == key]

    def recent(self, key):
        since = time.time() - self.get("panelKeep")
        return [r for r in self.history_from(key) if r["time"] > since and not r.get("hidden")]

    def unseen(self, key):
        since = max(LAUNCHED, self.last_seen.get(key, 0))
        return any(r["time"] > since for r in self.recent(key))

    def progress(self, key):
        """发给它的、从它收的，取一个；没有是 None。"""
        for e in self.sends_to(key):
            if e["state"] in ("waiting", "sending"):
                return e["sent"] / e["total"] if e.get("total") else 0
        for e in self.receiving_from(key):
            return e["got"] / e["total"] if e.get("total") else 0
        return None

    # 变化通知：同一轮主循环里的多次变化合并成一次
    def observe(self, fn):
        self._observers.append(fn)

    def unobserve(self, fn):
        self._observers.remove(fn)

    def changed(self):
        if not self._queued:
            self._queued = True
            GLib.idle_add(self._notify)

    def _notify(self):
        self._queued = False
        for fn in list(self._observers):
            fn()
        return GLib.SOURCE_REMOVE

    def refresh(self):
        self.load_devices()
        self.refresh_status()
        self.changed()
        return GLib.SOURCE_CONTINUE

    def load_devices(self):
        self.devices = self.core.devices()
        bubbles = self.get("bubbles")
        renamed = {}
        for d in self.devices:
            key = d["key"]
            # 手动加的设备连上以后 key 从 fav:主机 变成指纹：球和名字跟着迁移
            old = "fav:" + d.get("favHost", "").lower()
            if d.get("favHost") and key != old:
                for name in ("bubbles", "deviceNames"):
                    table = self.get(name)
                    if old in table:
                        moved = {k: v for k, v in table.items() if k != old}
                        moved.setdefault(key, table[old])
                        self.set(name, moved)
                bubbles = self.get("bubbles")
            if key in bubbles:
                now = {"alias": d["alias"] or d.get("favHost", ""), "autoIcon": auto_icon(d["deviceType"], d["deviceModel"])}
                if any(bubbles[key].get(k) != v for k, v in now.items()):
                    renamed[key] = {**bubbles[key], **now}
        if renamed:
            self.set("bubbles", {**bubbles, **renamed})

    def refresh_status(self):
        if self._status_busy:
            return
        self._status_busy = True

        def done(status, error):
            self._status_busy = False
            if status is not None and status != self.status:
                self.status = status
                self.changed()
        in_background(self.core.status, done)

    def respond(self, request_id, accept):
        self.requests.pop(request_id, None)
        self.core.respond(request_id, accept)
        self.changed()

    # 核心来的事件
    def handle(self, ev):
        kind = ev.get("type")
        if kind == "devices":
            self.load_devices()
        elif kind == "state":
            self.refresh_status()
        elif kind == "request" and not ev.get("auto"):
            self.requests[ev["id"]] = ev
            self.request_arrived(ev)
        elif kind == "receive":
            if ev["state"] == "receiving":
                self.receiving[ev["id"]] = ev
            else:
                self.receiving.pop(ev["id"], None)
                self.requests.pop(ev["id"], None)
                files = self._session_files.pop(ev["id"], [])
                if ev["state"] == "done" and files:
                    self.copy_received(files)
        elif kind == "received":
            item = self._add(ev, path=ev.get("path") or ev.get("uri") or "", name=ev["name"], size=ev["size"])
            self._session_files.setdefault(ev["session"], []).append(item)
        elif kind == "message":
            self._add(ev, text=ev["text"])
            line = ev["text"].replace("\n", " ")
            line = line[:30] + "…" if len(line) > 30 else line
            if self.get("copyTexts") and ev.get("trusted"):
                self.copy_text(ev["text"])
                self.toast(f"已复制：{line}")
            else:
                self.toast(f"{ev['from']}：{line}")
        elif kind == "send":
            self.sends[ev["id"]] = ev
            if ev["state"] in ("done", "failed", "canceled"):
                if ev["state"] == "failed":
                    self.toast(f"发送失败：{ev.get('error', '')}")
                GLib.timeout_add_seconds(5, self._forget_send, ev["id"])
        self.changed()

    def _forget_send(self, send_id):
        self.sends.pop(send_id, None)
        self.changed()
        return GLib.SOURCE_REMOVE

    # 历史
    def _add(self, ev, path="", name="", size=0, text=None):
        item = {"path": path, "name": name, "size": size, "from": ev["from"], "fingerprint": ev["fingerprint"],
                "time": time.time(), "text": text}
        self.history.insert(0, item)
        del self.history[1000:]
        self._save_history()
        return item

    def _save_history(self):
        write_json(self.history_file, self.history)

    def hide_items(self, items):
        """从面板拿掉，历史里还留着。"""
        for r in items:
            r["hidden"] = True
        self._save_history()
        self.changed()

    def delete_item(self, item):
        self.history = [r for r in self.history if r is not item]
        self._save_history()
        self.changed()


ICONS = [("tablet", "平板"), ("phone", "手机"), ("laptop", "笔记本"), ("desktop", "台式机"), ("server", "服务器"), ("web", "网页")]


def auto_icon(kind, model):
    """按 LocalSend 的 deviceType 和型号猜图标，规则和 Mac 版一样。"""
    m = model.lower()
    if kind == "web":
        return "web"
    if kind in ("server", "headless"):
        return "server"
    if "mac" in m or "book" in m:
        return "laptop"
    if kind == "desktop":
        return "desktop"
    if any(w in m for w in ("pad", "tab", "mro-", "mrx-")):
        return "tablet"
    return "phone"


def via_label(via):
    return {"lan": "局域网", "tailnet": "tailnet", "manual": "手动"}.get(via, via)


def network_line(dev):
    if not dev or not dev["online"]:
        return "离线"
    return " · ".join(dict.fromkeys(via_label(a["via"]) for a in dev["addresses"]))


def human_size(n):
    return GLib.format_size(int(n or 0))


def request_line(ev):
    files = ev.get("files") or []
    return files[0]["name"] if len(files) == 1 else f"{len(files)} 个文件"


def send_line(ev):
    who, total = ev.get("alias", ""), human_size(ev.get("total"))
    return {
        "waiting": f"等 {who} 接收…",
        "sending": f"发给 {who}：{human_size(ev.get('sent'))} / {total}",
        "done": f"已发给 {who}" + ("" if ev.get("text") else f"（{total}）"),
        "canceled": "已取消",
    }.get(ev["state"]) or f"没发出去：{ev.get('error', '')}"


def guess_mime(name):
    kind, _ = Gio.content_type_guess(name, None)
    return Gio.content_type_get_mime_type(kind) or "application/octet-stream"
