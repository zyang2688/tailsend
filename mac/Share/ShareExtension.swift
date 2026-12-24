import AppKit
import UniformTypeIdentifiers

// 系统“共享”菜单里的 TailSend。扩展在沙盒里跑，碰不到主程序的状态，所以只做一件事：
// 把分享来的东西放进主程序的 drops/share-<UUID>/，再用 tailsend://share?id=<UUID> 叫主程序弹出选设备的面板。
// 同一个磁盘上 copyItem 是 APFS 克隆，不占额外空间；主程序读的是副本，也就不用再要“访问桌面 / 下载”的权限。

@objc(ShareViewController)
final class ShareViewController: NSViewController {
    private var started = false

    // 不要界面：给一个空的小视图，东西交出去就结束
    override func loadView() { view = NSView(frame: NSRect(x: 0, y: 0, width: 1, height: 1)) }

    override func viewDidLoad() {
        super.viewDidLoad()
        guard !started else { return }
        started = true
        let items = extensionContext?.inputItems as? [NSExtensionItem] ?? []
        Task { @MainActor in
            await handOver(items)
            self.extensionContext?.completeRequest(returningItems: nil)
        }
    }

    private func handOver(_ items: [NSExtensionItem]) async {
        let id = UUID().uuidString
        let dir = dropsDir.appendingPathComponent("share-\(id)")
        let fm = FileManager.default
        try? fm.createDirectory(at: dir, withIntermediateDirectories: true)

        var files: [String] = []
        var texts: [String] = []
        for provider in items.flatMap({ $0.attachments ?? [] }) {
            // 每个文件单独一个文件夹，重名也不会打架
            let sub = dir.appendingPathComponent(String(files.count))
            if let name = await saveFile(provider, into: sub) {
                files.append("\(files.count)/\(name)")
            } else if let text = await readText(provider), !texts.contains(text) {
                texts.append(text)
            }
        }
        if files.isEmpty, texts.isEmpty {
            texts = items.compactMap { $0.attributedContentText?.string }.filter { !$0.isEmpty }
        }
        let manifest: [String: Any] = ["files": files, "text": texts.joined(separator: "\n")]
        if let data = try? JSONSerialization.data(withJSONObject: manifest) {
            try? data.write(to: dir.appendingPathComponent("manifest.json"), options: .atomic)
        }
        await openApp(URL(string: "tailsend://share?id=\(id)")!)
    }

    /// 主程序的 drops 文件夹。沙盒里的 home 是容器，要问系统拿真正的个人文件夹。
    private var dropsDir: URL {
        let home = getpwuid(getuid()).flatMap { String(cString: $0.pointee.pw_dir) } ?? NSHomeDirectory()
        return URL(fileURLWithPath: home).appendingPathComponent("Library/Application Support/TailSend/drops")
    }

    /// 存成文件，返回文件名；不是文件（网址、文字）返回 nil。
    private func saveFile(_ provider: NSItemProvider, into dir: URL) async -> String? {
        if provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier) {
            guard let url = await loadURL(provider, UTType.fileURL.identifier), url.isFileURL else { return nil }
            let scoped = url.startAccessingSecurityScopedResource()
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            return Self.copy(url, into: dir, name: url.lastPathComponent)
        }
        // 照片、预览之类直接给数据的
        let types = provider.registeredTypeIdentifiers.filter { id in
            guard let t = UTType(id) else { return false }
            return (t.conforms(to: .data) || t.conforms(to: .image)) && !t.conforms(to: .url) && !t.conforms(to: .text)
        }
        // 优先要具体的格式（知道扩展名的），没有才要“图片”这种笼统的
        let type = types.first { UTType($0)?.preferredFilenameExtension != nil } ?? types.first
        guard let type else { return nil }
        if let t = UTType(type), t.conforms(to: .image), t.preferredFilenameExtension == nil {
            return await saveImageObject(provider, type, into: dir)
        }
        let suggested = provider.suggestedName
        return await withCheckedContinuation { done in
            // 临时文件在回调返回后就被删掉，要在里面复制完
            _ = provider.loadFileRepresentation(forTypeIdentifier: type) { url, _ in
                guard let url else { done.resume(returning: nil); return }
                var name = suggested ?? url.lastPathComponent
                let ext = url.pathExtension.isEmpty
                    ? (UTType(type)?.preferredFilenameExtension ?? "") : url.pathExtension
                if !ext.isEmpty, (name as NSString).pathExtension.lowercased() != ext.lowercased() { name += "." + ext }
                done.resume(returning: Self.copy(url, into: dir, name: name))
            }
        }
    }

    /// 有些程序交来的是内存里的图片对象（NSImage），不是图片文件：转成 PNG 存下来
    private func saveImageObject(_ provider: NSItemProvider, _ type: String, into dir: URL) async -> String? {
        let png: Data? = await withCheckedContinuation { done in
            provider.loadItem(forTypeIdentifier: type, options: nil) { value, _ in
                var image = value as? NSImage
                if image == nil, let data = value as? Data {
                    image = NSImage(data: data) ?? (try? NSKeyedUnarchiver.unarchivedObject(ofClass: NSImage.self, from: data))
                }
                let bitmap = image?.tiffRepresentation.flatMap(NSBitmapImageRep.init(data:))
                done.resume(returning: bitmap?.representation(using: .png, properties: [:]))
            }
        }
        guard let png else { return nil }
        let f = DateFormatter()
        f.dateFormat = "yyyyMMdd-HHmmss"
        let name = "图片-\(f.string(from: Date())).png"
        do {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            try png.write(to: dir.appendingPathComponent(name))
            return name
        } catch { return nil }
    }

    private static func copy(_ url: URL, into dir: URL, name: String) -> String? {
        let clean = name.replacingOccurrences(of: "/", with: "-")
        guard !clean.isEmpty, clean != ".", clean != ".." else { return nil }
        do {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            try FileManager.default.copyItem(at: url, to: dir.appendingPathComponent(clean))
            return clean
        } catch {
            NSLog("TailSend 共享：复制失败 %@", error.localizedDescription)
            return nil
        }
    }

    private func readText(_ provider: NSItemProvider) async -> String? {
        if provider.hasItemConformingToTypeIdentifier(UTType.url.identifier) {
            return await loadURL(provider, UTType.url.identifier)?.absoluteString
        }
        guard provider.canLoadObject(ofClass: NSString.self) else { return nil }
        return await withCheckedContinuation { done in
            _ = provider.loadObject(ofClass: NSString.self) { value, _ in
                let text = (value as? NSString).map { $0 as String } ?? ""
                done.resume(returning: text.isEmpty ? nil : text)
            }
        }
    }

    private func loadURL(_ provider: NSItemProvider, _ type: String) async -> URL? {
        await withCheckedContinuation { done in
            provider.loadItem(forTypeIdentifier: type, options: nil) { value, _ in
                if let url = value as? URL {
                    done.resume(returning: url)
                } else if let data = value as? Data {
                    done.resume(returning: URL(dataRepresentation: data, relativeTo: nil))
                } else {
                    done.resume(returning: (value as? String).flatMap(URL.init(string:)))
                }
            }
        }
    }

    /// 指明交给装着这个扩展的那个 TailSend（…/TailSend.app/Contents/PlugIns/TailSendShare.appex）
    private func openApp(_ url: URL) async {
        let app = Bundle.main.bundleURL.deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        let config = NSWorkspace.OpenConfiguration()
        config.activates = false
        do { _ = try await NSWorkspace.shared.open([url], withApplicationAt: app, configuration: config) } catch {
            NSLog("TailSend 共享：叫不起主程序 %@", error.localizedDescription)
        }
    }
}
