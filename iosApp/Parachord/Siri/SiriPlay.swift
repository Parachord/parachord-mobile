import AppIntents
import Darwin
import Foundation
import MediaIntents
import Shared
import UIKit

// PROOF (#932, plan task 1): any words come back as one artist, and playing it
// starts Collection Radio. It only shows that Siri reaches the app.

/// Milliseconds since this process started, for the cold-start measurement.
private func msSinceLaunch() -> Int {
    var info = kinfo_proc()
    var size = MemoryLayout<kinfo_proc>.stride
    var mib: [Int32] = [CTL_KERN, KERN_PROC, KERN_PROC_PID, getpid()]
    guard sysctl(&mib, 4, &info, &size, nil, 0) == 0 else { return -1 }
    let t = info.kp_proc.p_starttime
    let started = Double(t.tv_sec) + Double(t.tv_usec) / 1_000_000
    return Int((Date().timeIntervalSince1970 - started) * 1000)
}

/// The proof's notes, in the log and in Documents/siri-proof.log (Siri may launch
/// the app itself, where no console is attached).
func siriNote(_ text: String) {
    NSLog("SIRI %@", text)
    let state = DispatchQueue.main.sync0 { UIApplication.shared.applicationState.rawValue }
    let line = "\(Date()) +\(msSinceLaunch())ms state=\(state) \(text)\n"
    let url = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent("siri-proof.log")
    if let h = try? FileHandle(forWritingTo: url) {
        defer { try? h.close() }
        _ = try? h.seekToEnd()
        try? h.write(contentsOf: Data(line.utf8))
    } else {
        // Readable while locked, or a locked request couldn't be recorded.
        try? Data(line.utf8).write(to: url, options: .completeFileProtectionUntilFirstUserAuthentication)
    }
}

private extension DispatchQueue {
    /// `sync`, or a direct call when already on the main thread.
    func sync0<T>(_ work: () -> T) -> T { Thread.isMainThread ? work() : sync(execute: work) }
}

@available(iOS 27.0, *)
struct SiriAudioQuery: IntentValueQuery {
    func values(for input: AudioSearch) async throws -> [SiriItem] {
        siriNote("query \(input.criteria)")
        switch input.criteria {
        case .searchQuery(let words): return [.artist(SiriArtist(id: words, name: words))]
        case .unspecified: return [.station(SiriStation(id: "radio", title: "Collection Radio"))]
        case .url: return []
        @unknown default: return []
        }
    }
}

@available(iOS 27.0, *)
@AppIntent(schema: .audio.playAudio)
struct SiriPlayIntent: AudioPlaybackIntent {
    static let isAssistantOnly = true

    var audioEntity: SiriItem
    var playbackAttributes: Set<SiriPlaybackAttribute>
    var warmupAudioQueueResult: SiriWarmQueue?
    var queueLocation: SiriQueueLocation?

    @MainActor
    func perform() async throws -> some IntentResult {
        siriNote("perform \(audioEntity) attributes=\(playbackAttributes) queue=\(String(describing: queueLocation))")
        await AppBootstrap.shared.start()
        siriNote("bootstrap done")
        let container = IosContainer.companion.shared
        let request = try await container.carPlayRequest(id: CarIds.shared.COLLECTION_RADIO)
        guard let request else {
            siriNote("nothing to play")
            return .result()
        }
        AppPlayback.shared.coordinator.setQueue(
            request.tracks, startIndex: Int(request.startIndex),
            context: request.context, shuffle: request.shuffle?.boolValue)
        siriNote("playing \(request.tracks.count) tracks")
        return .result()
    }
}
