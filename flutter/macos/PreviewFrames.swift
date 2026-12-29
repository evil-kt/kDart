import Accelerate
import Cocoa
import CoreImage
import IOSurface

/// Only the embedded engine's Flutter layer is read. No desktop capture or app instrumentation.
final class PreviewFrames {
    private weak var view: NSView?
    private let socket: Int32
    private var timer: Timer?
    private var busy = false
    private var previous: (UInt32, UInt32, Int, Int)?
    private lazy var context = CIContext(options: [.cacheIntermediates: false])

    init?(view: NSView) {
        guard let path = ProcessInfo.processInfo.environment["KFLUTTER_PREVIEW_SOCKET"] else { return nil }
        var address = sockaddr_un()
        address.sun_family = sa_family_t(AF_UNIX)
        address.sun_len = UInt8(MemoryLayout<sockaddr_un>.size)
        let bytes = path.utf8CString
        guard bytes.count <= MemoryLayout.size(ofValue: address.sun_path) else { return nil }
        withUnsafeMutableBytes(of: &address.sun_path) { dst in bytes.withUnsafeBytes { dst.copyMemory(from: $0) } }
        let fd = Darwin.socket(AF_UNIX, SOCK_STREAM, 0)
        guard fd >= 0 else { return nil }
        var yes: Int32 = 1
        let size = socklen_t(address.sun_len)
        guard setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &yes, 4) == 0,
              withUnsafePointer(to: &address, { ptr in
                  ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { connect(fd, $0, size) }
              }) == 0 else {
            Darwin.close(fd)
            return nil
        }
        self.socket = fd
        self.view = view
        let timer = Timer(timeInterval: 1 / 60, repeats: true) { [weak self] _ in self?.present() }
        self.timer = timer
        RunLoop.main.add(timer, forMode: .common)
    }

    deinit {
        timer?.invalidate()
        Darwin.close(socket)
    }

    private func surface(_ layer: CALayer) -> IOSurfaceRef? {
        if let content = layer.contents, CFGetTypeID(content as CFTypeRef) == IOSurfaceGetTypeID() {
            return (content as! IOSurfaceRef)
        }
        for child in layer.sublayers ?? [] {
            if let found = surface(child) { return found }
        }
        return nil
    }

    private func present() {
        guard !busy, let view, let layer = view.layer, let src = surface(layer) else { return }
        let w = Int(view.bounds.width), h = Int(view.bounds.height)
        let sw = IOSurfaceGetWidth(src), sh = IOSurfaceGetHeight(src)
        guard (320...1920).contains(w), (320...1440).contains(h),
              sw >= w, sh >= h, sw * h == sh * w else { return }
        let stamp = (IOSurfaceGetID(src), IOSurfaceGetSeed(src), w, h)
        if let previous, stamp == previous { return }

        // Copy the front buffer before returning to AppKit. The engine can reuse it
        // on its next present. Limit the outstanding work to a single packed frame.
        var packet = Data(count: 12 + w * h * 4)
        let copied = packet.withUnsafeMutableBytes { (dst: UnsafeMutableRawBufferPointer) -> Bool in
            dst.storeBytes(of: UInt32(0x3146504b).littleEndian, as: UInt32.self) // KPF1
            dst.storeBytes(of: UInt32(w).littleEndian, toByteOffset: 4, as: UInt32.self)
            dst.storeBytes(of: UInt32(h).littleEndian, toByteOffset: 8, as: UInt32.self)
            let pixels = dst.baseAddress!.advanced(by: 12)
            if IOSurfaceGetPixelFormat(src) == kCVPixelFormatType_32BGRA {
                guard IOSurfaceLock(src, .readOnly, nil) == 0 else { return false }
                defer { IOSurfaceUnlock(src, .readOnly, nil) }
                var input = vImage_Buffer(data: IOSurfaceGetBaseAddress(src), height: UInt(sh),
                                          width: UInt(sw), rowBytes: IOSurfaceGetBytesPerRow(src))
                var output = vImage_Buffer(data: pixels, height: UInt(h), width: UInt(w), rowBytes: w * 4)
                return vImageScale_ARGB8888(&input, &output, nil, vImage_Flags(kvImageNoFlags)) == kvImageNoError
            }
            // Impeller can use a wide-gamut buffer. Normalize it to the same premultiplied sRGB.
            let image = CIImage(ioSurface: src).transformed(by: CGAffineTransform(
                scaleX: CGFloat(w) / CGFloat(sw), y: CGFloat(h) / CGFloat(sh)))
            context.render(image, toBitmap: pixels, rowBytes: w * 4, bounds: image.extent,
                           format: .BGRA8, colorSpace: CGColorSpace(name: CGColorSpace.sRGB))
            return true
        }
        guard copied else { return }
        if previous == nil { print("KFLUTTER_STREAM live") }
        previous = stamp
        busy = true
        let frame = packet
        DispatchQueue.global(qos: .userInitiated).async { [self] in
            let ok = frame.withUnsafeBytes { data -> Bool in
                var offset = 0
                while offset < data.count {
                    let n = Darwin.write(socket, data.baseAddress!.advanced(by: offset), data.count - offset)
                    if n < 0 && errno == EINTR { continue }
                    guard n > 0 else { return false }
                    offset += n
                }
                return true
            }
            DispatchQueue.main.async { [self] in
                busy = false
                if !ok {
                    timer?.invalidate()
                    print("KFLUTTER_STREAM stopped")
                }
            }
        }
    }
}
