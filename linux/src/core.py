"""Go 核心（libtailsend.so）的 Python 外壳，C 接口和 Mac 版共用（core/macbridge）。
Go 那边在任意线程回调事件，这里转到 GLib 主线程。"""
import ctypes
import json
import os

from gi.repository import GLib

_HERE = os.path.dirname(os.path.abspath(__file__))
_EVENT = ctypes.CFUNCTYPE(None, ctypes.c_char_p)


def _find():
    # 装好以后和源码放一起；在仓库里直接跑时在 linux/build/
    for path in (os.path.join(_HERE, "libtailsend.so"), os.path.join(_HERE, "..", "build", "libtailsend.so")):
        if os.path.exists(path):
            return path
    raise SystemExit("找不到 libtailsend.so，先运行 linux/build.sh")


class Core:
    def __init__(self):
        self.on_event = None
        lib = self._lib = ctypes.CDLL(_find())
        text = ctypes.c_char_p
        for name, args in {
            "ts_start": [text, text, _EVENT], "ts_set_config": [text], "ts_status": [], "ts_devices": [],
            "ts_fingerprint": [], "ts_send": [text] * 3, "ts_send_text": [text] * 3,
        }.items():
            fn = getattr(lib, name)
            fn.argtypes, fn.restype = args, ctypes.c_void_p
        for name, args in {
            "ts_free": [ctypes.c_void_p], "ts_set_save_dir": [text], "ts_refresh": [], "ts_cancel_send": [text],
            "ts_respond": [text, ctypes.c_int], "ts_cancel_receive": [],
        }.items():
            fn = getattr(lib, name)
            fn.argtypes, fn.restype = args, None
        self._callback = _EVENT(self._event)  # 要一直留着引用，不然会被回收

    def _event(self, raw):
        GLib.idle_add(self._dispatch, json.loads(raw))

    def _dispatch(self, event):
        if self.on_event:
            self.on_event(event)
        return GLib.SOURCE_REMOVE

    def _call(self, name, *args):
        """调用返回字符串的函数：取回内容并释放。"""
        p = getattr(self._lib, name)(*[a.encode() if isinstance(a, str) else a for a in args])
        try:
            return ctypes.string_at(p).decode()
        finally:
            self._lib.ts_free(p)

    def start(self, directory, downloads):
        """返回错误文字，成功是 None。"""
        return json.loads(self._call("ts_start", directory, downloads, self._callback)).get("error")

    def set_config(self, cfg):
        return json.loads(self._call("ts_set_config", json.dumps(cfg))).get("error")

    def set_save_dir(self, path):
        self._lib.ts_set_save_dir(path.encode())

    def status(self):
        """会去跑 tailscale 命令，最多 3 秒，别在主线程调。"""
        return json.loads(self._call("ts_status"))

    def devices(self):
        return json.loads(self._call("ts_devices")) or []

    def fingerprint(self):
        return self._call("ts_fingerprint")

    def refresh(self):
        self._lib.ts_refresh()

    def send(self, key, files):
        return json.loads(self._call("ts_send", key, json.dumps(files), "")).get("error")

    def send_text(self, key, text):
        return json.loads(self._call("ts_send_text", key, text, "")).get("error")

    def respond(self, request_id, accept):
        self._lib.ts_respond(request_id.encode(), int(accept))
