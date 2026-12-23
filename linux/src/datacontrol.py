"""往 Wayland 剪贴板同时放几种格式（wl-copy 一次只能放一种）。
直接说 data-control 协议：ext-data-control-v1，或者老一点的 wlr-data-control-v1，两个的消息编号一样。
GNOME 没有这个协议，connect() 返回 None，由外面退回 wl-copy。"""
import os
import socket
import struct
import threading

MANAGERS = ("ext_data_control_manager_v1", "zwlr_data_control_manager_v1")
DISPLAY, REGISTRY, SYNC, SEAT, MANAGER, DEVICE = 1, 2, 3, 4, 5, 6


def _string(text):
    raw = text.encode() + b"\0"
    return struct.pack("=I", len(raw)) + raw + b"\0" * (-len(raw) % 4)


def _read_string(body, at):
    size = struct.unpack_from("=I", body, at)[0]
    return body[at + 4:at + 3 + size].decode(), at + 4 + (size + 3) // 4 * 4


def _uint(*values):
    return struct.pack(f"={len(values)}I", *values)


class DataControl:
    @classmethod
    def connect(cls):
        try:
            return cls()
        except (OSError, LookupError, struct.error):
            return None

    def __init__(self):
        path = os.path.join(os.environ.get("XDG_RUNTIME_DIR", ""), os.environ["WAYLAND_DISPLAY"])
        self.socket = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.alive = True
        self._lock = threading.Lock()
        self._buffer, self._fds = b"", []
        self._sources = {}  # 我们放进去的：对象号 → {格式: 内容}
        self._next = DEVICE + 1
        try:
            self.socket.settimeout(3)
            self.socket.connect(path)
            self._request(DISPLAY, 1, _uint(REGISTRY))
            self._request(DISPLAY, 0, _uint(SYNC))
            found = {}
            while True:
                sender, opcode, body = self._message()
                if sender == REGISTRY and opcode == 0:
                    interface, _ = _read_string(body, 4)
                    found.setdefault(interface, body[:4])
                elif sender == SYNC:
                    break
            manager = next(name for name in MANAGERS if name in found) if set(MANAGERS) & set(found) else None
            if not manager or "wl_seat" not in found:
                raise LookupError("没有 data-control")
            for name, number in (("wl_seat", SEAT), (manager, MANAGER)):
                self._request(REGISTRY, 0, found[name] + _string(name) + _uint(1, number))
            self._request(MANAGER, 1, _uint(DEVICE, SEAT))
            self.socket.settimeout(None)
        except BaseException:
            self.socket.close()
            raise
        threading.Thread(target=self._loop, daemon=True).start()

    def copy(self, contents):
        """contents：{格式: 内容}。连接断了会抛 OSError。"""
        with self._lock:
            if not self.alive:
                raise OSError("和合成器的连接断了")
            source, self._next = self._next, self._next + 1
            self._sources[source] = contents
            self._request(MANAGER, 0, _uint(source))
            for mime in contents:
                self._request(source, 0, _string(mime))
            self._request(DEVICE, 0, _uint(source))

    def _request(self, target, opcode, body=b""):
        self.socket.sendall(_uint(target, (8 + len(body)) << 16 | opcode) + body)

    def _message(self):
        while True:
            if len(self._buffer) >= 8:
                sender, word = struct.unpack_from("=II", self._buffer)
                size = word >> 16
                if len(self._buffer) >= size:
                    body, self._buffer = self._buffer[8:size], self._buffer[size:]
                    return sender, word & 0xFFFF, body
            data, fds, _, _ = socket.recv_fds(self.socket, 65536, 16)
            if not data:
                raise OSError("连接断了")
            self._fds += fds
            self._buffer += data

    def _loop(self):
        try:
            while True:
                sender, opcode, body = self._message()
                if sender == DEVICE and opcode == 0:  # 别人放了东西，会给一个新对象：用不着，马上还回去
                    with self._lock:
                        self._request(struct.unpack("=I", body)[0], 1)
                elif sender in self._sources and opcode == 0:  # 有人粘贴
                    contents = self._sources[sender].get(_read_string(body, 0)[0], b"")
                    threading.Thread(target=self._write, args=(self._fds.pop(0), contents), daemon=True).start()
                elif sender in self._sources and opcode == 1:  # 被别的内容顶掉了
                    with self._lock:
                        del self._sources[sender]
                        self._request(sender, 1)
                elif sender == DISPLAY and opcode == 0 or sender == DEVICE and opcode == 2:
                    raise OSError("合成器结束了这个连接")
        except OSError:
            with self._lock:
                self.alive = False
                self._sources.clear()
                self.socket.close()

    @staticmethod
    def _write(fd, contents):
        try:
            with os.fdopen(fd, "wb") as f:
                f.write(contents)
        except OSError:
            pass  # 对方没读完就关了
