import Cocoa
import FlutterMacOS

// NSEvent.mouseEvent does not have a scroll-wheel constructor. Keep the
// coordinates local to this window and let Flutter handle hit testing.
private final class PreviewWheel: NSEvent {
    var point = NSPoint.zero
    var delta = NSPoint.zero
    var number = 0
    private let time = ProcessInfo.processInfo.systemUptime
    override var type: NSEvent.EventType { .scrollWheel }
    override var timestamp: TimeInterval { time }
    override var modifierFlags: NSEvent.ModifierFlags { [] }
    override var locationInWindow: NSPoint { point }
    override var windowNumber: Int { number }
    override var scrollingDeltaX: CGFloat { -delta.x }
    override var scrollingDeltaY: CGFloat { -delta.y }
    override var hasPreciseScrollingDeltas: Bool { true }
    override var phase: NSEvent.Phase { [] }
    override var momentumPhase: NSEvent.Phase { [] }
}

enum PreviewInput {
    // macOS virtual key codes and the corresponding AppKit characters.
    private static let keys: [String: (UInt16, String)] = [
        "left": (123, "\u{f702}"), "right": (124, "\u{f703}"), "up": (126, "\u{f700}"),
        "down": (125, "\u{f701}"), "pageUp": (116, "\u{f72c}"), "pageDown": (121, "\u{f72d}"),
        "home": (115, "\u{f729}"), "end": (119, "\u{f72b}"), "escape": (53, "\u{1b}"),
        "backspace": (51, "\u{7f}"), "delete": (117, "\u{f728}"), "enter": (36, "\r"),
        "tab": (48, "\t"), "space": (49, " "), "a": (0, "a"), "c": (8, "c"), "v": (9, "v"),
        "x": (7, "x"), "f": (3, "f"), "z": (6, "z"), "0": (29, "0"), "1": (18, "1"),
        "2": (19, "2"), "minus": (27, "-"), "equal": (24, "=")
    ]

    static func send(_ event: [String: String], to controller: FlutterViewController, in window: NSWindow) {
        guard let kind = event["state"] else { return }
        if kind == "text" {
            guard let input = window.firstResponder as? NSTextInputClient,
                  let data = Data(base64Encoded: event["data"] ?? ""),
                  let text = String(data: data, encoding: .utf8), !text.isEmpty else { return }
            input.insertText(text, replacementRange: NSRange(location: NSNotFound, length: 0))
            return
        }
        if kind == "key" {
            guard let (code, value) = keys[event["name"] ?? ""],
                  let mask = Int(event["mods"] ?? ""), let action = event["action"] else { return }
            var flags: NSEvent.ModifierFlags = []
            if mask & 1 != 0 { flags.insert(.shift) }
            if mask & 2 != 0 { flags.insert(.control) }
            if mask & 4 != 0 { flags.insert(.option) }
            if mask & 8 != 0 { flags.insert(.command) }
            if code >= 115 { flags.insert(.function) }
            if code >= 123 { flags.insert(.numericPad) }
            let up = action == "up"
            if let key = NSEvent.keyEvent(with: up ? .keyUp : .keyDown, location: .zero, modifierFlags: flags,
                    timestamp: ProcessInfo.processInfo.systemUptime, windowNumber: window.windowNumber,
                    context: nil, characters: value, charactersIgnoringModifiers: value,
                    isARepeat: action == "repeat", keyCode: code) {
                if up { controller.keyUp(with: key) } else { controller.keyDown(with: key) }
            }
            return
        }

        guard let x = Double(event["x"] ?? ""), let y = Double(event["y"] ?? ""),
              (0...1).contains(x), (0...1).contains(y) else { return }
        let bounds = controller.view.bounds
        let point = NSPoint(x: x * bounds.width, y: (1 - y) * bounds.height)
        if kind == "wheel" {
            guard let dx = Double(event["dx"] ?? ""), let dy = Double(event["dy"] ?? ""),
                  dx.isFinite, dy.isFinite else { return }
            let wheel = PreviewWheel()
            wheel.point = point
            wheel.number = window.windowNumber
            wheel.delta = NSPoint(x: dx * bounds.width, y: dy * bounds.height)
            controller.scrollWheel(with: wheel)
            return
        }
        func mouse(_ type: NSEvent.EventType) {
            guard let e = NSEvent.mouseEvent(with: type, location: point, modifierFlags: [],
                    timestamp: ProcessInfo.processInfo.systemUptime, windowNumber: window.windowNumber,
                    context: nil, eventNumber: 0, clickCount: 1, pressure: 1) else { return }
            switch type {
            case .leftMouseDown: controller.mouseDown(with: e)
            case .leftMouseDragged: controller.mouseDragged(with: e)
            case .leftMouseUp: controller.mouseUp(with: e)
            default: controller.mouseMoved(with: e)
            }
        }
        switch kind {
        case "tap": mouse(.leftMouseDown); mouse(.leftMouseUp)
        case "down": mouse(.leftMouseDown)
        case "drag": mouse(.leftMouseDragged)
        case "up": mouse(.leftMouseUp)
        case "move": mouse(.mouseMoved)
        default: break
        }
    }
}
