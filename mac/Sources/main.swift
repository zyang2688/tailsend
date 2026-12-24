import AppKit

// TailSend Mac 版：菜单栏小工具。兼容 LocalSend 收发（Go 核心），每台设备一个悬浮球，
// 收到的图片和文件自动复制到剪贴板（取代以前的 localsend-clipboard）。

final class AppDelegate: NSObject, NSApplicationDelegate, NSMenuDelegate {
    private var statusItem: NSStatusItem!
    private var settings: SettingsWindow?
    private var ready = false
    private var pendingURLs: [URL] = []

    /// “共享”菜单的扩展叫过来。TailSend 没开着时会先被打开，这时网址比核心先到，等启动完再处理。
    func application(_ application: NSApplication, open urls: [URL]) {
        if ready { urls.forEach(SharePicker.shared.open) } else { pendingURLs += urls }
    }

    func applicationDidFinishLaunching(_ note: Notification) {
        // 只开一个
        let me = Bundle.main.bundleIdentifier ?? ""
        if NSRunningApplication.runningApplications(withBundleIdentifier: me).count > 1 {
            NSApp.terminate(nil)
            return
        }
        let store = Store.shared
        let dir = store.support.appendingPathComponent("core").path
        if let err = Core.shared.start(dir: dir, downloads: store.saveDir) {
            let alert = NSAlert()
            alert.messageText = "TailSend 启动不了"
            alert.informativeText = err
            alert.runModal()
            NSApp.terminate(nil)
            return
        }
        store.pushConfig()
        Core.shared.onEvent = { ev in
            store.handle(ev)
            if ev["type"] as? String == "request", ev["auto"] as? Bool != true { Bubbles.shared.requestArrived(ev) }
        }
        store.observe { Bubbles.shared.refresh() }
        cleanDrops()

        statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.squareLength)
        statusItem.button?.image = NSImage(systemSymbolName: "paperplane.fill", accessibilityDescription: "TailSend")
        let menu = NSMenu()
        menu.delegate = self
        statusItem.menu = menu

        Bubbles.shared.sync()
        store.refresh()
        Timer.scheduledTimer(withTimeInterval: 5, repeats: true) { _ in store.refresh() }
        Core.shared.refresh()
        ready = true
        pendingURLs.forEach(SharePicker.shared.open)
        pendingURLs = []
    }

    // 每次点开菜单现做
    func menuNeedsUpdate(_ menu: NSMenu) {
        menu.removeAllItems()
        let store = Store.shared
        store.refresh()
        let st = store.status
        let tail: String
        if st["state"] as? String == "running" {
            tail = "tailnet：\(st["name"] as? String ?? "")（\(st["ip"] as? String ?? "")）"
        } else {
            tail = "tailnet：没连上（系统的 Tailscale）"
        }
        menu.addItem(disabled(tail))
        if let err = st["lanError"] as? String, !err.isEmpty {
            menu.addItem(disabled("⚠️ " + err))
        } else {
            menu.addItem(disabled(st["lan"] as? Bool == true ? "局域网：在 53317 端口接收" : "局域网：关着"))
        }
        menu.addItem(.separator())

        // 悬浮球：每台设备一行，点一下开关它的球
        menu.addItem(disabled("悬浮球（点一下显示 / 隐藏）"))
        if store.devices.isEmpty && store.bubbles.isEmpty { menu.addItem(disabled("  还没找到设备")) }
        for d in store.devices {
            let vias = d.online ? d.vias.map(viaLabel).joined(separator: "·") : "离线"
            menu.addItem(ClosureMenuItem(title: "\(store.displayName(d.key, fallback: d.name))  —  \(vias)", checked: Bubbles.shared.isOn(d.key)) { Bubbles.shared.toggle(d) })
        }
        // 开着球、但现在列表里没有的设备（离线太久）
        for (key, info) in store.bubbles where store.device(key) == nil {
            menu.addItem(ClosureMenuItem(title: "\(store.displayName(key, fallback: info["alias"] as? String ?? "设备"))  —  " + (store.hideOfflineBubbles ? "离线，在线了球会出现" : "离线"), checked: true) { Bubbles.shared.hide(key) })
        }

        if !store.devices.isEmpty {
            let sendItem = NSMenuItem(title: "发送到", action: nil, keyEquivalent: "")
            let sendMenu = NSMenu()
            for d in store.devices {
                let item = NSMenuItem(title: d.name, action: nil, keyEquivalent: "")
                let sub = NSMenu()
                sub.addItem(ClosureMenuItem(title: "发送剪贴板") { sendClipboard(to: d.key) })
                sub.addItem(ClosureMenuItem(title: "选择文件发送…") { pickAndSend(to: d.key) })
                sub.addItem(ClosureMenuItem(title: "截图发送…") { screenshotAndSend(to: d.key) })
                if d.favorite {
                    sub.addItem(.separator())
                    sub.addItem(ClosureMenuItem(title: "从手动添加里删掉") { store.removeFavorite(host: d.favHost) })
                }
                item.submenu = sub
                sendMenu.addItem(item)
            }
            sendItem.submenu = sendMenu
            menu.addItem(sendItem)
        }

        // 最近收到的文字：点一下复制
        let texts = store.history.filter { $0.text != nil }.prefix(10)
        if !texts.isEmpty {
            let item = NSMenuItem(title: "最近收到的文字", action: nil, keyEquivalent: "")
            let sub = NSMenu()
            for t in texts {
                let text = t.text ?? ""
                let one = text.replacingOccurrences(of: "\n", with: " ")
                let title = "\(t.from)：" + (one.count > 40 ? String(one.prefix(40)) + "…" : one)
                sub.addItem(ClosureMenuItem(title: title) {
                    NSPasteboard.general.clearContents()
                    NSPasteboard.general.setString(text, forType: .string)
                    Toast.show("已复制")
                })
            }
            item.submenu = sub
            menu.addItem(item)
        }
        menu.addItem(ClosureMenuItem(title: "重新找设备") { Core.shared.refresh(); Toast.show("正在找…") })
        menu.addItem(ClosureMenuItem(title: "手动添加设备…") { [weak self] in self?.addDevice() })
        menu.addItem(.separator())
        menu.addItem(ClosureMenuItem(title: "打开保存的文件夹") { NSWorkspace.shared.open(URL(fileURLWithPath: store.saveDir)) })
        menu.addItem(ClosureMenuItem(title: "设置…") { [weak self] in self?.openSettings() })
        menu.addItem(.separator())
        menu.addItem(ClosureMenuItem(title: "退出 TailSend") { NSApp.terminate(nil) })
    }

    private func disabled(_ title: String) -> NSMenuItem {
        let item = NSMenuItem(title: title, action: nil, keyEquivalent: "")
        item.isEnabled = false
        return item
    }

    private func addDevice() {
        NSApp.activate(ignoringOtherApps: true)
        let alert = NSAlert()
        alert.messageText = "手动添加设备"
        alert.informativeText = "填 tailnet IP 或名字（比如 100.64.0.2 或 my-phone-tailsend），或者局域网 IP。"
        let name = NSTextField(frame: NSRect(x: 0, y: 56, width: 260, height: 24))
        name.placeholderString = "名字，比如 平板"
        let host = NSTextField(frame: NSRect(x: 0, y: 28, width: 260, height: 24))
        host.placeholderString = "IP 或 tailnet 名字"
        let port = NSTextField(frame: NSRect(x: 0, y: 0, width: 260, height: 24))
        port.placeholderString = "端口（默认 53317）"
        let box = NSView(frame: NSRect(x: 0, y: 0, width: 260, height: 80))
        [name, host, port].forEach(box.addSubview)
        alert.accessoryView = box
        alert.addButton(withTitle: "添加")
        alert.addButton(withTitle: "取消")
        if alert.runModal() == .alertFirstButtonReturn {
            let h = host.stringValue.trimmingCharacters(in: .whitespaces)
            guard !h.isEmpty else { return }
            Store.shared.addFavorite(name: name.stringValue.isEmpty ? h : name.stringValue, host: h, port: Int(port.stringValue) ?? 53317)
        }
    }

    private func openSettings() {
        if settings == nil { settings = SettingsWindow() }
        NSApp.activate(ignoringOtherApps: true)
        settings?.show()
    }
}

/// 设置窗口。
final class SettingsWindow: NSObject, NSTextFieldDelegate {
    private let window: NSWindow
    private let alias = NSTextField()
    private let pin = NSSecureTextField()
    private let mode = NSPopUpButton()
    private let saveDir = NSTextField(labelWithString: "")
    private let modes = [("off", "每次都问"), ("tailnet", "仅自己的设备"), ("all", "谁发都收")]
    private let keepPicker = NSPopUpButton()
    private let keeps: [(TimeInterval, String)] = [(3600, "只显示 1 小时内收到的"), (6 * 3600, "只显示 6 小时内收到的"),
                                                   (86400, "只显示 24 小时内收到的"), (3 * 86400, "只显示 3 天内收到的"),
                                                   (7 * 86400, "只显示 7 天内收到的")]

    override init() {
        window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 480, height: 420), styleMask: [.titled, .closable], backing: .buffered, defer: false)
        window.title = "TailSend 设置"
        window.isReleasedWhenClosed = false
        super.init()
        let store = Store.shared
        alias.stringValue = store.alias
        alias.delegate = self
        pin.stringValue = store.pin
        pin.placeholderString = "留空不要"
        pin.delegate = self
        mode.addItems(withTitles: modes.map(\.1))
        mode.selectItem(at: modes.firstIndex { $0.0 == store.autoMode } ?? 1)
        mode.target = self
        mode.action = #selector(modeChanged)
        keepPicker.addItems(withTitles: keeps.map(\.1) + [])
        keepPicker.selectItem(at: keeps.firstIndex { $0.0 == store.panelKeep } ?? 2)
        keepPicker.target = self
        keepPicker.action = #selector(keepChanged)
        saveDir.stringValue = store.saveDir
        saveDir.lineBreakMode = .byTruncatingMiddle

        func check(_ title: String, _ on: Bool, _ set: @escaping (Bool) -> Void) -> NSButton {
            let b = ClosureCheckbox(title: title, on: on, set)
            return b
        }
        let grid = NSGridView(views: [
            [label("设备名"), alias],
            [label("PIN"), pin],
            [label("自动接收"), mode],
            [label("保存到"), NSStackView(views: [saveDir, makeButton("选择…") { [weak self] in self?.chooseDir() }])],
            [label("收到以后"), check("图片复制到剪贴板", store.copyImages) { store.copyImages = $0 }],
            [NSGridCell.emptyContentView, check("图片超过 1 MB 先压缩再复制（原图照样保存）", store.compressClipImages) { store.compressClipImages = $0 }],
            [NSGridCell.emptyContentView, check("其他文件复制到剪贴板（访达里能粘贴）", store.copyFiles) { store.copyFiles = $0 }],
            [NSGridCell.emptyContentView, check("自己设备发来的文字直接复制到剪贴板", store.copyTexts) { store.copyTexts = $0 }],
            [label("悬浮球面板"), keepPicker],
            [NSGridCell.emptyContentView, check("离线设备的球先藏起来，在线了再出现", store.hideOfflineBubbles) { store.hideOfflineBubbles = $0; Bubbles.shared.refresh() }],
            [label("网络"), check("在局域网里收发、发现设备", store.lan) { store.lan = $0 }],
            [label("启动"), check("登录 Mac 时自动打开", LoginItem.enabled) { LoginItem.enabled = $0 }],
            [label("本机指纹"), label(String(Core.shared.fingerprint().prefix(24)) + "…", size: 11, color: .secondaryLabelColor)],
        ])
        grid.column(at: 0).xPlacement = .trailing
        grid.rowSpacing = 10
        grid.columnSpacing = 12
        alias.widthAnchor.constraint(equalToConstant: 280).isActive = true
        pin.widthAnchor.constraint(equalToConstant: 280).isActive = true
        saveDir.widthAnchor.constraint(lessThanOrEqualToConstant: 220).isActive = true
        grid.translatesAutoresizingMaskIntoConstraints = false
        let root = NSView()
        root.addSubview(grid)
        NSLayoutConstraint.activate([
            grid.leadingAnchor.constraint(equalTo: root.leadingAnchor, constant: 24),
            grid.trailingAnchor.constraint(lessThanOrEqualTo: root.trailingAnchor, constant: -24),
            grid.topAnchor.constraint(equalTo: root.topAnchor, constant: 24),
            grid.bottomAnchor.constraint(equalTo: root.bottomAnchor, constant: -24),
        ])
        window.contentView = root
    }

    func show() {
        window.center()
        window.makeKeyAndOrderFront(nil)
    }

    func controlTextDidEndEditing(_ note: Notification) {
        let store = Store.shared
        if note.object as? NSTextField === alias { store.alias = alias.stringValue.isEmpty ? (Host.current().localizedName ?? "Mac") : alias.stringValue }
        if note.object as? NSTextField === pin { store.pin = pin.stringValue }
    }

    @objc private func keepChanged() { Store.shared.panelKeep = keeps[keepPicker.indexOfSelectedItem].0 }

    @objc private func modeChanged() { Store.shared.autoMode = modes[mode.indexOfSelectedItem].0 }

    private func chooseDir() {
        let open = NSOpenPanel()
        open.canChooseFiles = false
        open.canChooseDirectories = true
        open.canCreateDirectories = true
        if open.runModal() == .OK, let url = open.url {
            Store.shared.saveDir = url.path
            saveDir.stringValue = url.path
        }
    }
}

final class ClosureCheckbox: NSButton {
    private var handler: ((Bool) -> Void)?
    convenience init(title: String, on: Bool, _ handler: @escaping (Bool) -> Void) {
        self.init(checkboxWithTitle: title, target: nil, action: nil)
        self.handler = handler
        state = on ? .on : .off
        target = self
        action = #selector(fire)
    }
    @objc private func fire() { handler?(state == .on) }
}

/// 登录时自动打开：用 LaunchAgent（不需要签名）。
enum LoginItem {
    static var plist: URL {
        FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Library/LaunchAgents/io.github.zyang2688.tailsend.mac.plist")
    }
    static var enabled: Bool {
        get { FileManager.default.fileExists(atPath: plist.path) }
        set {
            if newValue {
                let dict: [String: Any] = [
                    "Label": "io.github.zyang2688.tailsend.mac",
                    "ProgramArguments": ["/usr/bin/open", "-a", Bundle.main.bundlePath],
                    "RunAtLoad": true,
                    "ProcessType": "Interactive",
                ]
                try? FileManager.default.createDirectory(at: plist.deletingLastPathComponent(), withIntermediateDirectories: true)
                (dict as NSDictionary).write(to: plist, atomically: true)
            } else {
                try? FileManager.default.removeItem(at: plist)
            }
        }
    }
}

let app = NSApplication.shared
let delegate = AppDelegate()
app.delegate = delegate
// TAILSEND_DOCK=1：调试用，在程序坞里显示（方便截屏工具找到它）
app.setActivationPolicy(ProcessInfo.processInfo.environment["TAILSEND_DOCK"] == nil ? .accessory : .regular)
app.run()
