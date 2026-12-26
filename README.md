# TailSend

在自己的设备之间拖一下就传文件。兼容 [LocalSend](https://localsend.org) 协议（v2），额外支持走自建的 [Headscale](https://github.com/juanfont/headscale) / Tailscale 网络，并给每台设备一个可以自由拖动的悬浮球：把文件、图片、文字拖到哪个球上，就发给哪台设备。

*A LocalSend-compatible file sharing app for Android, macOS and Linux that also works over your own Headscale/Tailscale tailnet, with one draggable floating bubble per device — drop anything on a bubble to send it there.*

## 功能

- **每台设备一个悬浮球**：样式类似“隔空投送”，圆里是设备图标和名字；拖东西上去出现蓝色波纹，传输时外圈显示进度，完成打勾，失败摇一下。每个球可以单独打开、隐藏、改名、换图标。
- **两种网络都能用**：局域网里用 LocalSend 的组播发现，和官方 LocalSend 互相收发；不在一个网里时走 tailnet（Headscale 或 Tailscale）。
- **自己的设备自动收**：tailnet 里同一个用户、没打标签的机器算自己的，核对过证书就记进信任名单，之后不管走哪种网络都不用点确认；其他设备（包括 tailnet 里别人的机器）发来的要你点“接收”。
- **剪贴板同步**：自己设备发来的文字直接进剪贴板；收到的图片、文件也可以自动放进剪贴板（电脑上超过 1 MB 的图片先压缩再放，原图照样保存）。
- **面板**：点球（电脑上鼠标停一下就行）展开面板，看最近收到的东西，能拖出去、复制、打开；“历史”就在面板里往下展开。
- **系统“共享”菜单**（Mac）：在访达、照片、浏览器里选“共享 → TailSend”，再点要发给哪台设备。
- 全程 mTLS（LocalSend v2 的 HTTPS），不经过任何第三方服务器。

## 平台

| | 要求 | 说明 |
|---|---|---|
| Android | Android 10（API 29）以上 | 华为 MatePad Pro（HarmonyOS 4.2）上开发和测试。自带 tsnet，不需要装 Tailscale 客户端；悬浮球需要“悬浮窗”权限。 |
| macOS | macOS 13 以上，Apple 芯片 | 菜单栏 App。tailnet 直接用系统里已经装好的 Tailscale 客户端。 |
| Linux | GTK 4.14+、libadwaita 1.5+、Python 3.11+ | 托盘小工具，在 Arch Linux + niri 上开发和测试。悬浮球需要支持 wlr-layer-shell 的 Wayland 桌面，见下面“Linux 桌面支持”。tailnet 直接用系统里已经装好的 Tailscale 客户端。 |

## 目录

```
core/        Go 写的核心：LocalSend v2 协议、发现、收发、信任名单、tailnet（tsnet）
core/macbridge  给 Mac 和 Linux 用的 C 接口（cgo，Mac 编成静态库，Linux 编成 .so）
app/         Android（Kotlin），通过 gomobile 调 core
mac/         macOS（Swift / AppKit），不需要 Xcode，swiftc 直接编
linux/       Linux（Python / GTK4），通过 .so 调 core
docs/        悬浮球样式规格、交互规则
```

## 编译

需要 Go 1.27+。

**Android**：还需要 JDK 17、Android SDK 和 NDK（可以写在根目录的 `env.sh` 里，这个文件不进仓库，`build.sh` 会自动读）。

```sh
./build.sh            # 编 core.aar 和调试版 APK
./build.sh install    # 再用 adb 装到连着的设备
```

**macOS**：还需要 Xcode Command Line Tools（swiftc）。

```sh
cd mac
./build.sh            # 编出 mac/build/TailSend.app
./build.sh install    # 装到 ~/Applications 并打开
```

Mac 版是本机临时签名（ad-hoc），第一次打开如果被拦，在“系统设置 → 隐私与安全性”里点“仍要打开”。

**Linux**：还需要 gcc；界面是 Python，不用编。Arch 上：

```sh
# 编译和运行必需
sudo pacman -S --needed go gcc python-gobject python-cairo gtk4 libadwaita gtk4-layer-shell wl-clipboard
# 可选：框选截图（niri、Hyprland、Sway 等；没装就用桌面自带的截图界面）
sudo pacman -S --needed grim slurp

cd linux
./build.sh run        # 编 Go 核心并直接在仓库里跑
./build.sh install    # 装到 ~/.local，之后运行 tailsend 或从应用列表打开
./build.sh uninstall  # 删掉装的文件，设置和收到的东西不动
```

打包可以用 `DESTDIR=… PREFIX=/usr ./build.sh install`。

**测试**：

```sh
cd core && go test ./...
```

## Linux 桌面支持

| 桌面 | 悬浮球 | 截图 |
|---|---|---|
| niri | 有（在这上面测试） | grim + slurp 框选 |
| Hyprland、Sway 等 wlroots 类 | 应该有，没测过 | grim + slurp 框选 |
| KDE Plasma（Wayland） | 应该有，没测过 | 桌面自带的截图界面 |
| GNOME、X11 | 没有，把东西拖到 TailSend 窗口里的设备上发送 | 桌面自带的截图界面 |

- 第一次运行会打开窗口，在设备列表里打开开关就有球。关掉窗口后继续在托盘里收发，要退出就在托盘图标上右键；没有托盘的桌面再运行一次 `tailsend` 就能打开窗口。
- 找不到设备时，先看防火墙有没有放行 53317 的 TCP 和 UDP，官方 LocalSend 是不是还开着（占同一个端口）。
- 球拖不过屏幕边界，多个显示器时用球的右键菜单“移到下一个屏幕”。
- 剪贴板里压缩过的图片和 JPEG 由 TailSend 自己提供，退出后就粘贴不出来了。

## 用 Headscale

1. 在 Headscale 上给设备建一个预授权密钥：`headscale preauthkeys create --user <用户>`。
2. Android：App 里填你的 Headscale 地址和这个密钥登录（密钥只用一次，不保存）。节点名默认是“设备名-tailsend”，和同一台设备上的其他 Tailscale 节点区分开。
3. Mac、Linux：装好 Tailscale 客户端并登录到同一个 Headscale，TailSend 会直接用它。

自动找设备时只看你自己的机器（同一个用户、没打标签）；别人的机器和打了标签的服务器要手动添加。为了省电，在不在线主要看 Tailscale 自己的状态，对方只退出了 App 的话，最多十几分钟后才显示离线。

## 说明

- 和 LocalSend 官方 App 互通，但这不是 LocalSend 官方项目。
- 这是个人项目，主要在作者自己的设备上用和测，欢迎提 issue。

## 许可

[MIT](LICENSE)
