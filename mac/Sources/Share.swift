import AppKit

/// 系统“共享”菜单交来的东西（mac/Share 里的扩展放好文件后，用 tailsend://share?id=… 叫这边）：弹出面板选发给谁。
final class SharePicker {
    static let shared = SharePicker()
    private let panel = FloatingPanel(size: NSSize(width: 300, height: 100))
    private let stack = NSStackView()
    private var payload: Payload?
    private var folder: URL?
    private var signature = ""
    private var keyMonitor: Any?

    private init() {
        let root = NSView()
        let bg = backdrop()
        bg.translatesAutoresizingMaskIntoConstraints = false
        root.addSubview(bg)
        stack.orientation = .vertical
        stack.alignment = .leading
        stack.spacing = 8
        stack.translatesAutoresizingMaskIntoConstraints = false
        root.addSubview(stack)
        NSLayoutConstraint.activate([
            bg.leadingAnchor.constraint(equalTo: root.leadingAnchor), bg.trailingAnchor.constraint(equalTo: root.trailingAnchor),
            bg.topAnchor.constraint(equalTo: root.topAnchor), bg.bottomAnchor.constraint(equalTo: root.bottomAnchor),
            stack.leadingAnchor.constraint(equalTo: root.leadingAnchor, constant: 14),
            stack.trailingAnchor.constraint(equalTo: root.trailingAnchor, constant: -14),
            stack.topAnchor.constraint(equalTo: root.topAnchor, constant: 14),
            stack.bottomAnchor.constraint(equalTo: root.bottomAnchor, constant: -14),
            root.widthAnchor.constraint(equalToConstant: 300),
        ])
        panel.contentView = root
        _ = Store.shared.observe { [weak self] in self?.rebuild() } // 设备上线、离线时跟着变
    }

    /// 只认 tailsend://share?id=<UUID>：别的程序也能打开这个网址，但只能指到 drops 里扩展放好的文件夹，而且要用户点了设备才会发。
    func open(_ url: URL) {
        guard url.scheme == "tailsend", url.host == "share",
              let text = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.first(where: { $0.name == "id" })?.value,
              let id = UUID(uuidString: text) else { return }
        let dir = dropsDir.appendingPathComponent("share-\(id.uuidString)")
        guard let data = try? Data(contentsOf: dir.appendingPathComponent("manifest.json")),
              let info = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            Toast.show("无法识别")
            return
        }
        let base = dir.standardizedFileURL.path + "/"
        let files = (info["files"] as? [String] ?? []).map { dir.appendingPathComponent($0).standardizedFileURL }
            .filter { $0.path.hasPrefix(base) && FileManager.default.fileExists(atPath: $0.path) }
        let words = info["text"] as? String ?? ""
        if files.isEmpty, words.isEmpty {
            try? FileManager.default.removeItem(at: dir)
            Toast.show("无法识别")
            return
        }
        discard() // 上一次分享还没选设备就又来一次：以新的为准
        payload = files.isEmpty ? .text(words) : .files(files)
        folder = dir
        Core.shared.refresh()
        show()
    }

    private func show() {
        signature = ""
        rebuild()
        let mouse = NSEvent.mouseLocation
        let screen = NSScreen.screens.first { $0.frame.contains(mouse) } ?? NSScreen.main
        let f = screen?.visibleFrame ?? .zero
        let size = panel.frame.size
        panel.setFrameOrigin(NSPoint(x: f.midX - size.width / 2, y: f.midY + f.height * 0.15 - size.height / 2))
        panel.fadeIn()
        panel.makeKey()
        if keyMonitor == nil {
            keyMonitor = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { [weak self] event in
                guard let self, event.window === self.panel, event.keyCode == 53 else { return event }
                self.cancel()
                return nil
            }
        }
    }

    private func rebuild() {
        guard let payload else { return }
        let store = Store.shared
        let now = store.devices.map { "\($0.key)|\(store.displayName($0.key, fallback: $0.name))|\($0.online)|\($0.vias)" }.joined(separator: "\n")
        guard now != signature || stack.arrangedSubviews.isEmpty else { return }
        signature = now
        stack.arrangedSubviews.forEach { $0.removeFromSuperview() }

        stack.addArrangedSubview(label("用 TailSend 发送", size: 14, bold: true))
        let what = label(Self.describe(payload), size: 11, color: .secondaryLabelColor)
        what.maximumNumberOfLines = 1
        what.lineBreakMode = .byTruncatingMiddle
        what.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        stack.addArrangedSubview(what)

        if store.devices.isEmpty { stack.addArrangedSubview(label("正在找…", size: 12, color: .secondaryLabelColor)) }
        for d in store.devices {
            let row = DeviceRow(name: store.displayName(d.key, fallback: d.name),
                                line: d.online ? d.vias.map(viaLabel).joined(separator: " · ") : "离线",
                                icon: store.deviceNames[d.key]?["icon"] ?? autoIcon(type: d.type, model: d.model),
                                dim: !d.online) { [weak self] in self?.choose(d.key) }
            stack.addArrangedSubview(row)
            row.widthAnchor.constraint(equalTo: stack.widthAnchor).isActive = true
        }
        let spacer = NSView()
        spacer.setContentHuggingPriority(.init(1), for: .horizontal)
        let foot = NSStackView(views: [spacer, PillButton("取消") { [weak self] in self?.cancel() }])
        stack.addArrangedSubview(foot)
        foot.widthAnchor.constraint(equalTo: stack.widthAnchor).isActive = true

        // 顶边不动，设备多了往下长
        let size = panel.contentView!.fittingSize
        let old = panel.frame
        panel.setFrame(NSRect(x: old.minX, y: old.maxY - size.height, width: size.width, height: size.height), display: true)
    }

    private func choose(_ key: String) {
        guard let payload else { return }
        let store = Store.shared
        if !Bubbles.shared.isOn(key) { // 没有球就看不到进度，说一声
            Toast.show("正在发给 \(store.displayName(key, fallback: store.device(key)?.name ?? "设备"))")
        }
        Bubbles.shared.pop(key)
        send(payload, to: key)
        self.payload = nil
        folder = nil // 正在发，文件先留着；一天后由 cleanDrops 清掉
        hide()
    }

    private func cancel() {
        discard()
        hide()
    }

    private func discard() {
        if let folder { try? FileManager.default.removeItem(at: folder) }
        folder = nil
        payload = nil
    }

    private func hide() {
        if let keyMonitor { NSEvent.removeMonitor(keyMonitor) }
        keyMonitor = nil
        panel.fadeOut()
    }

    private static func describe(_ payload: Payload) -> String {
        switch payload {
        case .files(let urls): return urls.count == 1 ? urls[0].lastPathComponent : "\(urls.count) 个文件"
        case .text(let text): return text.replacingOccurrences(of: "\n", with: " ")
        }
    }
}

/// 选设备面板里的一行：图标、名字、走哪条网。
final class DeviceRow: NSView {
    private let action: () -> Void
    private var hover = false { didSet { restyle() } }

    init(name: String, line: String, icon: String, dim: Bool, _ action: @escaping () -> Void) {
        self.action = action
        super.init(frame: .zero)
        wantsLayer = true
        layer?.cornerRadius = 10
        let image = NSImageView()
        image.image = NSImage(systemSymbolName: icon, accessibilityDescription: nil)?.withSymbolConfiguration(.init(pointSize: 20, weight: .regular))
        image.contentTintColor = .labelColor
        let title = label(name, size: 13)
        title.maximumNumberOfLines = 1
        title.lineBreakMode = .byTruncatingTail
        title.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        let words = NSStackView(views: [title, label(line, size: 11, color: .secondaryLabelColor)])
        words.orientation = .vertical
        words.alignment = .leading
        words.spacing = 1
        for v in [image, words] as [NSView] {
            v.translatesAutoresizingMaskIntoConstraints = false
            addSubview(v)
        }
        NSLayoutConstraint.activate([
            heightAnchor.constraint(equalToConstant: 46),
            image.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 10),
            image.widthAnchor.constraint(equalToConstant: 28),
            image.centerYAnchor.constraint(equalTo: centerYAnchor),
            words.leadingAnchor.constraint(equalTo: image.trailingAnchor, constant: 10),
            words.trailingAnchor.constraint(lessThanOrEqualTo: trailingAnchor, constant: -10),
            words.centerYAnchor.constraint(equalTo: centerYAnchor),
        ])
        if dim { alphaValue = 0.5 }
        setAccessibilityElement(true)
        setAccessibilityRole(.button)
        setAccessibilityLabel(name)
        addTrackingArea(NSTrackingArea(rect: .zero, options: [.mouseEnteredAndExited, .activeAlways, .inVisibleRect], owner: self))
        restyle()
    }
    required init?(coder: NSCoder) { fatalError() }

    private func restyle() {
        effectiveAppearance.performAsCurrentDrawingAppearance {
            layer?.backgroundColor = NSColor.labelColor.withAlphaComponent(hover ? 0.14 : 0.06).cgColor
        }
    }
    override func viewDidChangeEffectiveAppearance() { super.viewDidChangeEffectiveAppearance(); restyle() }
    override func acceptsFirstMouse(for event: NSEvent?) -> Bool { true }
    override func hitTest(_ point: NSPoint) -> NSView? { super.hitTest(point) == nil ? nil : self }
    override func mouseEntered(with event: NSEvent) { hover = true }
    override func mouseExited(with event: NSEvent) { hover = false }
    override func mouseDown(with event: NSEvent) {}
    override func mouseUp(with event: NSEvent) {
        if bounds.contains(convert(event.locationInWindow, from: nil)) { action() }
    }
    override func accessibilityPerformPress() -> Bool { action(); return true }
}
