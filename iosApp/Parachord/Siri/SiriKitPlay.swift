import Intents
import Shared
import UIKit

// PROOF (#932): the older Siri's route (SiriKit), handled in the app. As in
// SiriPlay.swift, any words come back as one item; it plays that
// artist's top songs.

final class SiriAppDelegate: NSObject, UIApplicationDelegate {
    private let playHandler = SiriKitPlayHandler()

    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions options: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        // Proof only: the finished feature asks at a moment that explains itself.
        INPreferences.requestSiriAuthorization { siriNote("kit authorization \($0.rawValue)") }
        return true
    }

    func application(_ application: UIApplication, handlerFor intent: INIntent) -> Any? {
        siriNote("kit handlerFor \(type(of: intent))")
        return intent is INPlayMediaIntent ? playHandler : nil
    }
}

final class SiriKitPlayHandler: NSObject, INPlayMediaIntentHandling {
    func resolveMediaItems(for intent: INPlayMediaIntent,
                           with completion: @escaping ([INPlayMediaMediaItemResolutionResult]) -> Void) {
        let s = intent.mediaSearch
        siriNote("kit resolve type=\(s?.mediaType.rawValue ?? -1) name=\(s?.mediaName ?? "nil") artist=\(s?.artistName ?? "nil") album=\(s?.albumName ?? "nil") reference=\(s?.reference.rawValue ?? -1)")
        let words = s?.mediaName ?? s?.artistName ?? s?.albumName ?? "Collection Radio"
        let item = INMediaItem(identifier: words, title: words, type: s?.mediaType ?? .music, artwork: nil)
        completion(INPlayMediaMediaItemResolutionResult.successes(with: [item]))
    }

    func handle(intent: INPlayMediaIntent, completion: @escaping (INPlayMediaIntentResponse) -> Void) {
        siriNote("kit handle items=\(intent.mediaItems?.compactMap(\.title) ?? []) shuffle=\(intent.playShuffled ?? false) repeat=\(intent.playbackRepeatMode.rawValue) queue=\(intent.playbackQueueLocation.rawValue) resume=\(intent.resumePlayback ?? false)")
        Task { @MainActor in
            let hold = UIApplication.shared.beginBackgroundTask(withName: "siri-play")
            await AppBootstrap.shared.start()
            siriNote("kit bootstrap done")
            let container = IosContainer.companion.shared
            // The artist's top songs, so an empty Collection still proves the play.
            let name = intent.mediaItems?.first?.title ?? "Radiohead"
            let queue: CatalogQueue?
            do { queue = try await container.artistTopSongsQueue(name: name) } catch {
                siriNote("kit lookup failed \(error)")
                queue = nil
            }
            guard let queue, !queue.tracks.isEmpty else {
                siriNote("kit nothing to play for \(name)")
                UIApplication.shared.endBackgroundTask(hold)
                return completion(INPlayMediaIntentResponse(code: .failure, userActivity: nil))
            }
            let coordinator = AppPlayback.shared.coordinator
            coordinator.setQueue(queue.tracks, startIndex: 0, context: queue.context)
            siriNote("kit queued \(queue.tracks.count) tracks for \(name)")
            // Answer only once there's sound: with the app just launched by Siri,
            // iOS suspends it right after the answer unless audio is playing.
            let began = Date()
            while !coordinator.isPlaying, Date().timeIntervalSince(began) < 6 {
                try? await Task.sleep(for: .milliseconds(100))
            }
            siriNote("kit answering playing=\(coordinator.isPlaying) track=\(coordinator.currentTrack?.title ?? "nil") source=\(coordinator.currentTrack?.resolver ?? "nil")")
            Task { @MainActor in
                for wait in [2, 5, 10] {
                    try? await Task.sleep(for: .seconds(wait))
                    siriNote("kit +\(wait)s playing=\(coordinator.isPlaying) track=\(coordinator.currentTrack?.title ?? "nil")")
                }
                UIApplication.shared.endBackgroundTask(hold)
            }
            completion(INPlayMediaIntentResponse(code: .success, userActivity: nil))
        }
    }
}
