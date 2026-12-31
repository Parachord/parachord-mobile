import Intents
import MediaPlayer
import Shared
import UIKit

// "Hey Siri, play X on Parachord" (#932), through SiriKit, handled in the app:
// Siri launches it in the background when it isn't running. What the request means
// and what it plays are the shared rules (`CarVoice`, `SiriPlayRules`); this file
// only translates Apple's types.

/// Siri delivers a request to the app delegate, which a SwiftUI app needs an adaptor for.
final class SiriAppDelegate: NSObject, UIApplicationDelegate {
    private let playHandler = SiriPlayHandler()

    func application(_ application: UIApplication, handlerFor intent: INIntent) -> Any? {
        intent is INPlayMediaIntent ? playHandler : nil
    }
}

final class SiriPlayHandler: NSObject, INPlayMediaIntentHandling {
    /// Siri gives up after about 10 seconds; answer before that even without sound yet.
    private static let answerWithin: TimeInterval = 8
    /// How long the app stays awake for the music to start.
    private static let holdFor: TimeInterval = 25

    private var container: IosContainer { IosContainer.companion.shared }

    // MARK: Find

    /// One item, so Siri never stops to ask which. Its identifier holds the match.
    func resolveMediaItems(for intent: INPlayMediaIntent,
                           with completion: @escaping ([INPlayMediaMediaItemResolutionResult]) -> Void) {
        if let item = intent.mediaItems?.first, let id = item.identifier, container.siriMatchFor(id: id) != nil {
            return completion(INPlayMediaMediaItemResolutionResult.successes(with: [item]))
        }
        let asked = intent.mediaSearch
        Task { @MainActor in
            let hold = BackgroundHold("siri-find")
            defer { hold.end() }
            await AppBootstrap.shared.start()
            let found = try? await container.siriMatch(
                name: asked?.mediaName,
                artist: asked?.artistName,
                album: asked?.albumName,
                kind: Self.kind(asked?.mediaType),
                currentTrack: AppPlayback.shared.coordinator.currentTrack,
                genre: asked?.genreNames?.first,
                mood: asked?.moodNames?.first,
                sortOrder: Self.sortOrder(asked?.sortOrder),
                reference: Self.reference(asked?.reference),
                releaseYearStart: Int32(asked?.releaseDate?.startDateComponents?.year ?? 0),
                releaseYearEnd: Int32(asked?.releaseDate?.endDateComponents?.year ?? 0))
            guard let found, !found.notReady else {
                NSLog("SIRI not ready")
                return completion([.unsupported(forReason: .serviceUnavailable)])
            }
            guard let match = found.match, let id = found.id else {
                if found.aiUnavailable {
                    NSLog("SIRI ai unavailable")
                    if let message = found.message, !message.isEmpty {
                        AppPlayback.shared.coordinator.notice = QueuePlaybackCoordinator.Notice(
                            message: message, showInCar: true)
                    }
                    return completion([.unsupported(forReason: .serviceUnavailable)])
                }
                NSLog("SIRI nothing found")
                return completion([.unsupported()])
            }
            NSLog("SIRI found \(match.kind.name)")
            let item = INMediaItem(identifier: id, title: match.title, type: Self.type(match.kind),
                                   artwork: nil, artist: match.artist)
            completion(INPlayMediaMediaItemResolutionResult.successes(with: [item]))
        }
    }

    // MARK: Play

    private enum Progress { case working, queued, starting, failed }

    func handle(intent: INPlayMediaIntent, completion: @escaping (INPlayMediaIntentResponse) -> Void) {
        Task { @MainActor in
            let hold = BackgroundHold("siri-play")
            let began = Date()
            let coordinator = AppPlayback.shared.coordinator
            var progress = Progress.working
            Task { @MainActor in progress = await self.play(intent) }
            func hasSound() -> Bool { progress == .starting && coordinator.isPlaying && !coordinator.isStarting }
            func wait(_ ms: Int) async {
                try? await Task.sleep(for: .milliseconds(ms))
                if progress == .starting, coordinator.startFailed { progress = .failed }
            }

            // Answer once there's sound: iOS suspends an app Siri launched right
            // after the answer, unless it's playing or held awake.
            while progress != .queued, progress != .failed, !hasSound(),
                  Date().timeIntervalSince(began) < Self.answerWithin {
                await wait(100)
            }
            NSLog("SIRI answering \(progress) after \(Int(Date().timeIntervalSince(began) * 1000)) ms, sound \(hasSound())")
            let code: INPlayMediaIntentResponseCode = switch progress {
            case .working: .inProgress
            case .queued, .starting: .success
            case .failed: .failure
            }
            let response = INPlayMediaIntentResponse(code: code, userActivity: nil)
            if progress == .starting {
                response.nowPlayingInfo = Self.nowPlayingInfo(coordinator.currentTrack)
            }
            completion(response)

            while progress == .working || (progress == .starting && !hasSound()),
                  Date().timeIntervalSince(began) < Self.holdFor {
                await wait(250)
            }
            hold.end()
        }
    }

    @MainActor
    private func play(_ intent: INPlayMediaIntent) async -> Progress {
        await AppBootstrap.shared.start()
        let coordinator = AppPlayback.shared.coordinator
        guard let id = intent.mediaItems?.first?.identifier, let match = container.siriMatchFor(id: id) else {
            return .failed
        }
        let action = SiriPlayRulesKt.siriPlayAction(
            kind: match.kind,
            next: intent.playbackQueueLocation == .next,
            last: intent.playbackQueueLocation == .later,
            hasCurrentTrack: coordinator.currentTrack != nil,
            isPlaying: coordinator.isPlaying || coordinator.isStarting)
        if action == .keepPlaying { return .starting }
        if action == .resume {
            coordinator.togglePlayPause()
            return .starting
        }
        guard let request = try? await container.siriPlayRequest(id: id, shuffle: intent.playShuffled ?? false),
              !request.tracks.isEmpty else {
            NSLog("SIRI nothing to play for \(match.kind.name)")
            return .failed
        }
        if action == .playNext {
            coordinator.playNext(request.tracks)
            return .queued
        }
        if action == .playLast {
            coordinator.addToQueue(request.tracks)
            return .queued
        }
        coordinator.setQueue(
            request.tracks, startIndex: Int(request.startIndex),
            context: request.context ?? container.carPlaybackContext(parentId: "siri", title: match.title),
            shuffle: request.shuffle?.boolValue)
        if coordinator.repeatAllowed {
            if intent.playbackRepeatMode == .all { coordinator.repeatMode = .all }
            if intent.playbackRepeatMode == .one { coordinator.repeatMode = .one }
        }
        return .starting
    }

    private static func nowPlayingInfo(_ track: Track?) -> [String: Any]? {
        guard let track else { return nil }
        var info: [String: Any] = [MPMediaItemPropertyTitle: track.title, MPMediaItemPropertyArtist: track.artist]
        if let album = track.album, !album.isEmpty { info[MPMediaItemPropertyAlbumTitle] = album }
        return info
    }

    // MARK: Apple's kinds

    private static func kind(_ type: INMediaItemType?) -> SiriMediaKind {
        switch type {
        case .song: .song
        case .album: .album
        case .artist: .artist
        case .playlist: .playlist
        case .genre: .genre
        default: .unknown
        }
    }

    private static func sortOrder(_ order: INMediaSortOrder?) -> VoiceSortOrder {
        switch order {
        case .newest: .newest
        case .oldest: .oldest
        case .best: .best
        case .popular: .popular
        case .trending: .trending
        case .recommended: .recommended
        default: .none
        }
    }

    private static func reference(_ ref: INMediaReference?) -> VoiceReference {
        switch ref {
        case .my: .myLibrary
        case .currentlyPlaying: .currentlyPlaying
        default: .none
        }
    }

    private static func type(_ kind: CarVoiceKind) -> INMediaItemType {
        if kind == .artist { return .artist }
        if kind == .album { return .album }
        if kind == .playlist { return .playlist }
        if kind == .collectionRadio || kind == .tracks { return .station }
        return .song
    }
}

/// Keeps the app awake in the background until `end()`, or until iOS wants it back.
@MainActor
private final class BackgroundHold {
    private var id = UIBackgroundTaskIdentifier.invalid

    init(_ name: String) {
        id = UIApplication.shared.beginBackgroundTask(withName: name) { [weak self] in
            MainActor.assumeIsolated { self?.end() }
        }
    }

    func end() {
        guard id != .invalid else { return }
        UIApplication.shared.endBackgroundTask(id)
        id = .invalid
    }
}
