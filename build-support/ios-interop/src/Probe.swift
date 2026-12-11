import Foundation

// Both String and Date intentionally keep real Swift/Foundation runtime usage.
@_cdecl("odi_probe_swift_utf8_count")
public func odiProbeUtf8Count(_ text: UnsafePointer<CChar>?) -> Int32 {
    guard let text else { return -1 }
    let value = String(cString: text).uppercased()
    guard Date().timeIntervalSince1970 > 0 else { return -2 }
    return Int32(value.utf8.count)
}

@_cdecl("odi_probe_swift_start")
public func odiProbeStart(
    _ context: UnsafeMutableRawPointer?,
    _ callback: @escaping @Sendable @convention(c) (UnsafeMutableRawPointer?, Int32) -> Void
) {
    // Move a value, rather than a non-Sendable raw pointer, across the Task boundary.
    let address = UInt(bitPattern: context)
    Task.detached {
        await Task.yield()
        callback(UnsafeMutableRawPointer(bitPattern: address), 17)
    }
}
