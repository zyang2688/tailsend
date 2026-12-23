"""拖放、剪贴板、截图：把各种来源整理成“一组文件”或“一段文字”发出去，收到的放进剪贴板。"""
import os
import shutil
import subprocess
import tempfile
import time
from datetime import datetime
from urllib.parse import unquote, urlsplit

from gi.repository import Gdk, GdkPixbuf, Gio, GLib, GObject

from datacontrol import DataControl
from store import CACHE_DIR, guess_mime, in_background

DROPS = os.path.join(CACHE_DIR, "drops")  # 拖进来的图片数据、压缩的文件夹、截图
LIMIT = 1_000_000  # 剪贴板里的图片超过这么大就压缩
DROP_TYPES = [Gdk.FileList.__gtype__, Gdk.Texture.__gtype__, GObject.TYPE_STRING]
IMAGE_EXT = {"image/png": "png", "image/jpeg": "jpg", "image/webp": "webp", "image/gif": "gif", "image/bmp": "bmp"}


def clean_drops():
    """清理一天以前的临时文件。"""
    os.makedirs(DROPS, mode=0o700, exist_ok=True)
    for entry in os.scandir(DROPS):
        if entry.is_dir(follow_symlinks=False) and entry.stat().st_mtime < time.time() - 86400:
            shutil.rmtree(entry.path, ignore_errors=True)


def fresh_path(name):
    os.makedirs(DROPS, mode=0o700, exist_ok=True)
    return os.path.join(tempfile.mkdtemp(dir=DROPS), name)


def stamp():
    return datetime.now().strftime("%Y%m%d-%H%M%S")


def is_image(path):
    return guess_mime(path).startswith("image/")


def uri_list(paths):
    return "".join(Gio.File.new_for_path(p).get_uri() + "\r\n" for p in paths).encode()


def compress_jpeg(path):
    """压到 LIMIT 以内的 JPEG，步骤和 Mac 版一样：长边先缩到 2560，再降质量，还不够再缩尺寸。"""
    full = GdkPixbuf.Pixbuf.new_from_file(path).apply_embedded_orientation()  # 按拍摄方向转正
    side, quality = min(max(full.get_width(), full.get_height()), 2560), 82
    while True:
        scale = side / max(full.get_width(), full.get_height())
        width, height = (max(1, round(n * scale)) for n in (full.get_width(), full.get_height()))
        # 透明的地方铺白底（JPEG 没有透明，不铺会变黑）
        flat = full.composite_color_simple(width, height, GdkPixbuf.InterpType.BILINEAR, 255, 16, 0xFFFFFF, 0xFFFFFF)
        data = flat.save_to_bufferv("jpeg", ["quality"], [str(quality)])[1]
        if len(data) <= LIMIT or side < 400:
            return data
        if quality > 62:
            quality -= 10
        else:
            side = int(side * 0.8)


def image_contents(path, compress):
    """一张图片放进剪贴板的内容 {格式: 内容}，和有没有压缩过。
    JPEG 不转成 PNG：照片转了会大好几倍，粘贴时很卡。浏览器、Electron 类的 App 不认 JPEG 数据，
    所以同时放文件，它们会按文件粘贴。"""
    mime = guess_mime(path)
    with open(path, "rb") as f:
        data = f.read()
    if mime not in ("image/png", "image/jpeg"):
        mime, data = "image/png", Gdk.Texture.new_from_filename(path).save_to_png_bytes().get_data()
    small = compress and len(data) > LIMIT
    if small:
        name = os.path.splitext(os.path.basename(path))[0] or "image"
        mime, data, path = "image/jpeg", compress_jpeg(path), fresh_path(name + ".jpg")
        with open(path, "wb") as f:
            f.write(data)
    if mime == "image/png":
        return {mime: data}, small
    return {mime: data, "text/uri-list": uri_list([path])}, small


class Transfer:
    def __init__(self, store):
        self.store = store
        self.control = None  # data-control 连接，第一次用到时才连
        self.wayland = bool(os.environ.get("WAYLAND_DISPLAY"))
        self.hide_bubbles = lambda hidden: None  # 界面接上：截图前把球藏起来
        self.swallow = lambda key: None  # 界面接上：球“吞”一下

    # 发送
    def send_paths(self, key, paths):
        if not self._reachable(key):
            return

        def work():
            files = []
            for path in paths:
                if os.path.isdir(path):  # 文件夹先压成 zip，各家对文件夹的支持不一样
                    parent, name = os.path.split(os.path.abspath(path))
                    path = shutil.make_archive(fresh_path(name), "zip", parent, name)
                name = os.path.basename(path)
                files.append({"name": name, "mime": guess_mime(name), "path": path})
            return self.store.core.send(key, files)
        in_background(work, self._sent)

    def send_text(self, key, text):
        if self._reachable(key):
            self._sent(self.store.core.send_text(key, text), None)

    def _reachable(self, key):
        # 手动加的设备离线也在列表里，和 Mac 版一样照发，由核心去试地址
        if self.store.device(key):
            return True
        self.store.toast(f"{self.store.display_name(key)} 不在线")
        return False

    def _sent(self, message, error):
        if message or error:
            self.store.toast(f"发送失败：{message or error}")

    def send_value(self, key, value):
        """拖放得到的值：文件列表、图片或文字。返回认不认得。"""
        if isinstance(value, Gdk.FileList):
            files = value.get_files()
            paths = [f.get_path() for f in files if f.get_path()]
            if paths:
                self.send_paths(key, paths)
            elif files:  # 网页链接之类，不是本机文件
                self.send_text(key, "\n".join(f.get_uri() for f in files))
            return bool(files)
        if isinstance(value, Gdk.Texture):
            path = fresh_path(f"图片-{stamp()}.png")
            value.save_to_png(path)
            self.send_paths(key, [path])
            return True
        if isinstance(value, str) and value.strip():
            self.send_text(key, value)
            return True
        return False

    def send_clipboard(self, key):
        def work():
            kinds = _paste("--list-types").decode(errors="replace").split()
            if "text/uri-list" in kinds:
                lines = _paste("-t", "text/uri-list").decode(errors="replace").splitlines()
                paths = [unquote(urlsplit(u).path) for u in lines if u.startswith("file:")]
                if paths:
                    return paths
            image = next((k for k in IMAGE_EXT if k in kinds), None)
            if image:
                path = fresh_path(f"图片-{stamp()}.{IMAGE_EXT[image]}")
                with open(path, "wb") as f:
                    f.write(_paste("-t", image))
                return [path]
            return _paste("--no-newline").decode(errors="replace")

        def done(content, error):
            if error:
                self.store.toast(f"读不了剪贴板：{error}")
            elif not content:
                self.store.toast("剪贴板是空的")
            else:
                self.swallow(key)
                (self.send_text if isinstance(content, str) else self.send_paths)(key, content)
        if self.wayland:
            in_background(work, done)
        else:
            self._read_gdk(done)

    def _read_gdk(self, done):
        """X11：直接用 GTK 的剪贴板。"""
        clip = Gdk.Display.get_default().get_clipboard()
        formats = clip.get_formats()
        kind = next((t for t in DROP_TYPES if formats.contain_gtype(t)), None)
        if kind is None:
            done(None, None)
            return

        def ready(_, res):
            try:
                value = clip.read_value_finish(res)
            except GLib.Error as e:
                done(None, e.message)
                return
            if isinstance(value, Gdk.FileList):
                value = [f.get_path() for f in value.get_files() if f.get_path()]
            elif isinstance(value, Gdk.Texture):
                path = fresh_path(f"图片-{stamp()}.png")
                value.save_to_png(path)
                value = [path]
            done(value, None)
        clip.read_value_async(kind, GLib.PRIORITY_DEFAULT, None, ready)

    # 放进剪贴板
    def copy_text(self, text):
        self._copy({"text/plain;charset=utf-8": text.encode()}, text)

    def copy_received(self, items):
        """一次收完：图片放图片数据（聊天软件里能直接粘贴），其他文件放文件链接。
        wl-copy 一次只能放一种内容：收到多个、或者图文混着时，统一放文件链接。"""
        s = self.store
        images = [r["path"] for r in items if is_image(r["path"])] if s.get("copyImages") else []
        others = [r["path"] for r in items if not is_image(r["path"])] if s.get("copyFiles") else []
        if len(images) == 1 and not others:
            self.copy_image(images[0])
        elif images or others:
            self.copy_files(images + others)

    def copy_files(self, paths):
        self._copy({"text/uri-list": uri_list(paths)}, Gdk.FileList.new_from_list([Gio.File.new_for_path(p) for p in paths]))

    def copy_image(self, path, compress=None):
        """放图片。compress 为空时按设置；菜单里的“复制”总是放原图。"""
        compress = self.store.get("compressImages") if compress is None else compress

        def work():
            contents, small = image_contents(path, compress)
            texture = None if self.wayland else Gdk.Texture.new_from_bytes(GLib.Bytes.new(next(iter(contents.values()))))
            return contents, small, texture

        def done(result, error):
            if error:  # 解不开的图片当普通文件放
                self.copy_files([path])
                return
            contents, small, texture = result
            self._copy(contents, texture)
            if small:
                self.store.toast(f"已复制（压缩到 {len(next(iter(contents.values()))) / 1e6:.1f} MB）")
        in_background(work, done)

    def copy_item(self, item):
        """菜单里的“复制”。"""
        if item["text"] is not None:
            self.copy_text(item["text"])
        elif not os.path.exists(item["path"]):
            self.store.toast("文件已经不在了")
            return
        elif is_image(item["path"]):
            self.copy_image(item["path"], compress=False)
        else:
            self.copy_files([item["path"]])
        self.store.toast("已复制")

    def _copy(self, contents, value):
        """contents：{格式: 内容}，最想让对方用的放最前面。value 是 X11 上给 GTK 的。"""
        if not self.wayland:
            Gdk.Display.get_default().get_clipboard().set(value)
            return
        # Wayland 上没有焦点的窗口不能写剪贴板，要走 data-control 协议

        def work():
            if len(contents) > 1:  # wl-copy 一次只能放一种，几种一起放要自己来
                if not (self.control and self.control.alive):
                    self.control = DataControl.connect()
                if self.control:
                    self.control.copy(contents)
                    return
            mime, data = next(iter(contents.items()))
            subprocess.run(["wl-copy", "--type", mime], input=data, check=True, timeout=10,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

        def done(_, error):
            if error:
                self.store.toast(f"复制失败：{error}")
        in_background(work, done)

    # 截图
    def screenshot(self, key):
        """框选截图，截好直接发给这台设备；取消就什么都不发。"""
        self.hide_bubbles(True)
        path = fresh_path(f"截图 {datetime.now():%Y-%m-%d %H.%M.%S}.png")

        def finish(ok, error=None):
            self.hide_bubbles(False)
            if error:
                self.store.toast("截图失败")
            elif ok:
                self.swallow(key)
                self.send_paths(key, [path])

        def grab():
            area = subprocess.run(["slurp"], capture_output=True, text=True)
            if area.returncode:
                return False  # 按了 Esc
            # 等框选的遮罩从屏幕上消失
            time.sleep(0.1)
            subprocess.run(["grim", "-g", area.stdout.strip(), path], check=True, capture_output=True)
            return True

        def start():
            if can_grim():
                in_background(grab, finish)
            else:
                self._portal_screenshot(path, finish)
            return GLib.SOURCE_REMOVE
        GLib.timeout_add(250, start)  # 等菜单和球淡出

    def _portal_screenshot(self, path, finish):
        """没有 grim / slurp，或者合成器不支持（KDE、GNOME）：用桌面门户自带的截图界面。"""
        bus = Gio.bus_get_sync(Gio.BusType.SESSION)
        token = "tailsend" + os.urandom(6).hex()
        handle = f"/org/freedesktop/portal/desktop/request/{bus.get_unique_name()[1:].replace('.', '_')}/{token}"

        def response(_bus, _sender, _path, _iface, _signal, params):
            bus.signal_unsubscribe(watch)
            code, result = params.unpack()
            if code == 0:
                shutil.move(Gio.File.new_for_uri(result["uri"]).get_path(), path)
            finish(code == 0, error=code == 2)

        def called(_, res):
            try:
                bus.call_finish(res)
            except GLib.Error as e:
                bus.signal_unsubscribe(watch)
                finish(False, e)
        watch = bus.signal_subscribe("org.freedesktop.portal.Desktop", "org.freedesktop.portal.Request", "Response",
                                     handle, None, Gio.DBusSignalFlags.NONE, response)
        options = {"handle_token": GLib.Variant("s", token), "interactive": GLib.Variant("b", True)}
        bus.call("org.freedesktop.portal.Desktop", "/org/freedesktop/portal/desktop", "org.freedesktop.portal.Screenshot",
                 "Screenshot", GLib.Variant("(sa{sv})", ("", options)), None, Gio.DBusCallFlags.NONE, -1, None, called)


def _paste(*args):
    """wl-paste 在剪贴板为空时返回非零，当作没有内容。"""
    return subprocess.run(["wl-paste", *args], capture_output=True, timeout=10).stdout


def can_grim():
    desktop = os.environ.get("XDG_CURRENT_DESKTOP", "").upper()
    return bool(os.environ.get("WAYLAND_DISPLAY") and shutil.which("grim") and shutil.which("slurp")
                and "KDE" not in desktop and "GNOME" not in desktop)
