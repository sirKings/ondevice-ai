import Foundation

/// Candidate notice evidence; component mapping and distribution review remain open.
public enum OnDeviceAINotices {
    public static var directoryURL: URL {
        Bundle.module.url(forResource: "NoticeEvidence", withExtension: nil)!
    }
}
