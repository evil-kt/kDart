// Small debug embedder. The CLI owns compilation, VM Service and the file watcher.
import Cocoa
import FlutterMacOS

private let embedded = CommandLine.arguments.contains("--kflutter-embedded")

private final class PreviewDelegate: FlutterAppDelegate, NSToolbarDelegate {
    let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 1120, height: 720),
                          styleMask: [.titled, .closable, .miniaturizable, .resizable],
                          backing: .buffered, defer: false)
    let controller = FlutterViewController(project: nil)
    private var frames: PreviewFrames?
    private var plugin: AnyObject?
    private let status = NSButton(title: "", target: nil, action: nil)
    private var diagnostic = ""
    private let sizes = [NSSize(width: 390, height: 760), NSSize(width: 768, height: 800),
                         NSSize(width: 1120, height: 720), NSSize(width: 1440, height: 900)]
    private let sizeID = NSToolbarItem.Identifier("preview.size")
    private let liveID = NSToolbarItem.Identifier("preview.status")
    private let reloadID = NSToolbarItem.Identifier("preview.reload")
    private let restartID = NSToolbarItem.Identifier("preview.restart")

    override func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { true }
    override func applicationSupportsSecureRestorableState(_ app: NSApplication) -> Bool { true }

    private func menu(_ title: String, _ bar: NSMenu) -> NSMenu {
        let item = NSMenuItem()
        bar.addItem(item)
        let menu = NSMenu(title: title)
        item.submenu = menu
        return menu
    }

    private func makeMenus() {
        let bar = NSMenu()
        let app = menu("kFlutter Preview", bar)
        app.addItem(withTitle: "隐藏预览", action: #selector(NSApplication.hide(_:)), keyEquivalent: "h")
        app.addItem(withTitle: "退出预览", action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q")
        applicationMenu = app
        let edit = menu("编辑", bar)
        for (title, action, key) in [("撤销", "undo:", "z"), ("剪切", "cut:", "x"), ("拷贝", "copy:", "c"),
                                    ("粘贴", "paste:", "v"), ("全选", "selectAll:", "a")] {
            edit.addItem(withTitle: title, action: NSSelectorFromString(action), keyEquivalent: key)
        }
        let preview = menu("预览", bar)
        preview.addItem(withTitle: "热重载", action: #selector(reload), keyEquivalent: "r").target = self
        let restart = preview.addItem(withTitle: "重新启动应用", action: #selector(relaunch), keyEquivalent: "r")
        restart.target = self
        restart.keyEquivalentModifierMask = [.command, .shift]
        preview.addItem(.separator())
        preview.addItem(withTitle: "关闭窗口", action: #selector(NSWindow.performClose(_:)), keyEquivalent: "w")
        NSApp.mainMenu = bar
    }

    @objc private func reload() { print("KFLUTTER_COMMAND reload") }
    @objc private func relaunch() { print("KFLUTTER_COMMAND restart") }

    @objc private func details() {
        guard !diagnostic.isEmpty else { return }
        let alert = NSAlert()
        alert.messageText = "预览未更新"
        alert.informativeText = String(diagnostic.prefix(1800))
        alert.beginSheetModal(for: window)
    }

    private func sizeMenu() -> NSMenu {
        let menu = NSMenu(title: "预览尺寸")
        for (index, size) in sizes.enumerated() {
            let item = menu.addItem(withTitle: "\(Int(size.width)) × \(Int(size.height))",
                                    action: #selector(resize(_:)), keyEquivalent: "")
            item.target = self
            item.tag = index
        }
        return menu
    }

    private func resize(to size: NSSize) {
        let screen = window.screen ?? NSScreen.main
        let bounds = screen?.visibleFrame.size ?? size
        let chrome = window.frame.height - window.contentLayoutRect.height
        window.setContentSize(NSSize(width: min(size.width, bounds.width),
                                     height: min(size.height, bounds.height - chrome)))
        window.center()
    }

    @objc private func resize(_ sender: NSMenuItem) {
        resize(to: sizes[sender.tag])
    }

    func toolbarAllowedItemIdentifiers(_ toolbar: NSToolbar) -> [NSToolbarItem.Identifier] {
        [.flexibleSpace, liveID, sizeID, reloadID, restartID]
    }

    func toolbarDefaultItemIdentifiers(_ toolbar: NSToolbar) -> [NSToolbarItem.Identifier] {
        toolbarAllowedItemIdentifiers(toolbar)
    }

    func toolbar(_ toolbar: NSToolbar, itemForItemIdentifier id: NSToolbarItem.Identifier,
                 willBeInsertedIntoToolbar flag: Bool) -> NSToolbarItem? {
        if id == sizeID {
            let item = NSMenuToolbarItem(itemIdentifier: id)
            item.label = "预览尺寸"
            item.toolTip = "选择窗口尺寸"
            item.image = NSImage(systemSymbolName: "rectangle.on.rectangle", accessibilityDescription: item.label)
            item.menu = sizeMenu()
            return item
        }
        let item = NSToolbarItem(itemIdentifier: id)
        if id == liveID {
            item.label = "编译状态"
            status.isBordered = false
            status.imagePosition = .imageLeading
            status.font = .systemFont(ofSize: 12, weight: .medium)
            status.target = self
            status.action = #selector(details)
            item.view = status
            return item
        }
        let isReload = id == reloadID
        item.label = isReload ? "热重载" : "重新启动应用"
        item.toolTip = isReload ? "热重载 (⌘R)" : "重新启动并清空运行状态 (⇧⌘R)"
        item.image = NSImage(systemSymbolName: isReload ? "bolt" : "arrow.clockwise",
                             accessibilityDescription: item.label)
        item.target = self
        item.action = isReload ? #selector(reload) : #selector(relaunch)
        return item
    }

    private func update(_ event: [String: String]) {
        let state = event["state"] ?? ""
        if embedded {
            switch state {
            case "close": NSApp.terminate(nil)
            case "size":
                if let w = Int(event["width"] ?? ""), let h = Int(event["height"] ?? ""),
                   (320...1920).contains(w), (320...1440).contains(h) {
                    window.setContentSize(NSSize(width: w, height: h))
                }
            default: PreviewInput.send(event, to: controller, in: window)
            }
            return
        }
        diagnostic = event["error"] ?? ""
        status.title = " " + (event["label"] ?? "")
        status.toolTip = diagnostic.isEmpty ? event["detail"] : diagnostic
        let symbol = state == "error" ? "exclamationmark.triangle.fill" : "circle.fill"
        status.image = NSImage(systemSymbolName: symbol, accessibilityDescription: nil)?
            .withSymbolConfiguration(.init(pointSize: state == "error" ? 11 : 8, weight: .medium))
        status.contentTintColor = state == "error" ? .systemRed : state == "busy" ? .systemOrange : .systemGreen
        status.sizeToFit()
        if state == "close" { NSApp.terminate(nil) }
    }

    func show() {
        makeMenus()
        mainFlutterWindow = window
        let toolbar = NSToolbar(identifier: "kFlutterPreview")
        toolbar.delegate = self
        toolbar.displayMode = .iconOnly
        window.toolbarStyle = .unified
        window.toolbar = toolbar
        window.title = Bundle.main.object(forInfoDictionaryKey: "CFBundleDisplayName") as? String ?? "kFlutter Preview"
        window.isReleasedWhenClosed = false
        window.contentMinSize = NSSize(width: 320, height: 320)
        update(["state": "busy", "label": "启动中"])
        #if KFLUTTER_PREVIEW_PLUGIN
        plugin = PreviewPlugin.install(messenger: controller.engine.binaryMessenger, window: window)
        #endif
        // Attaching FlutterViewController can reset the content rect to its minimum.
        window.contentViewController = controller
        if embedded {
            window.toolbar = nil
            window.styleMask = [.borderless]
            window.ignoresMouseEvents = true
            window.isExcludedFromWindowsMenu = true
            window.collectionBehavior = [.ignoresCycle, .transient]
            window.alphaValue = 0
            window.setContentSize(NSSize(width: 390, height: 760))
            window.orderBack(nil)
            frames = PreviewFrames(view: controller.view)
        } else {
            resize(to: sizes[2])
            window.setFrameAutosaveName("kFlutterPreviewWindow")
            window.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps: true)
        }
        DispatchQueue.global(qos: .utility).async { [weak self] in
            while let line = readLine() {
                if let event = try? JSONDecoder().decode([String: String].self, from: Data(line.utf8)) {
                    DispatchQueue.main.async { self?.update(event) }
                }
            }
            // The parent closed its pipe. Do not leave a detached engine behind.
            DispatchQueue.main.async { NSApp.terminate(nil) }
        }
    }
}

@main
struct KFlutterPreview {
    @MainActor
    static func main() {
        setbuf(stdout, nil)
        let app = NSApplication.shared
        app.setActivationPolicy(embedded ? .accessory : .regular)
        let delegate = PreviewDelegate()
        app.delegate = delegate
        delegate.show()
        withExtendedLifetime(delegate) { app.run() }
    }
}
