import CarPlay
import Shared
import UIKit

// MARK: - CarPlay list artwork
//
// Loads a row's cover from an http(s) URL or a `file://` path (playlist
// mosaics), through the app's image store (`PCImageStore`, memory + disk), and
// keeps the car-sized copy in memory. A track whose own URL is missing or dead
// falls back to its resolved sources' artwork (`pcTrackArt`, as the phone's
// covers do). Anything that can't load keeps its SF Symbol placeholder.
//
// Playlist mosaics are stored as absolute `file://` paths, which go stale when
// the app's container moves (a reinstall or restore). A missing file is a miss,
// never an error: the next candidate is tried, then the placeholder stays.

@MainActor
enum CarArtwork {
    /// The car screen's scale, set when the CarPlay scene connects.
    static var displayScale: CGFloat = 2

    private static let cache: NSCache<NSString, UIImage> = {
        let c = NSCache<NSString, UIImage>()
        c.countLimit = 600
        return c
    }()
    /// URLs that definitely have no image (a missing file, HTTP 404/410, data
    /// that isn't an image), so a dead cover isn't fetched again on every visit.
    /// A transport failure (offline, timeout, a tunnel) isn't remembered: the
    /// next request for that cover tries again.
    private static var deadUrls: Set<String> = []

    private static let requestTimeout: TimeInterval = 15

    /// The URLs to try for [item], best first.
    static func candidates(for item: CarItem) -> [String] {
        // A Cover Art Archive thumbnail at the size a car shows it (shared rule).
        itemCandidates(for: item).map { CarBrowseKt.carCoverUrl(url: $0) }
    }

    private static func itemCandidates(for item: CarItem) -> [String] {
        var urls: [String] = []
        if item.kind == .track {
            let artist = item.subtitle ?? ""
            if let own = pcTrackArt(item.artworkUrl, artist: artist, title: item.title, album: item.album) {
                urls.append(own)
            }
            // The resolved sources' art, for when the row's own URL doesn't load.
            if let resolved = pcTrackArt(nil, artist: artist, title: item.title, album: item.album),
               !urls.contains(resolved) {
                urls.append(resolved)
            }
        } else if let own = item.artworkUrl, !own.isEmpty {
            urls.append(own)
        }
        return urls
    }

    /// The URLs to try for a queued [track] (Up Next), best first: its own
    /// cover, then its resolved sources' art.
    static func candidates(for track: Track) -> [String] {
        var urls: [String] = []
        if let own = pcTrackArt(track.artworkUrl, artist: track.artist, title: track.title, album: track.album) {
            urls.append(own)
        }
        if let resolved = pcTrackArt(nil, artist: track.artist, title: track.title, album: track.album),
           !urls.contains(resolved) {
            urls.append(resolved)
        }
        return urls
    }

    /// The first of [urls] that loads, or nil.
    static func image(forFirstOf urls: [String]) async -> UIImage? {
        for url in urls {
            if Task.isCancelled { return nil }
            if let image = await image(for: url) { return image }
        }
        return nil
    }

    /// The car-sized image at [url] (http(s) or `file://`), or nil when it
    /// can't be loaded.
    static func image(for url: String?) async -> UIImage? {
        guard let url, !url.isEmpty, !deadUrls.contains(url), let u = URL(string: url) else { return nil }
        guard u.isFileURL || u.scheme == "http" || u.scheme == "https" else { return nil }
        if let hit = cache.object(forKey: url as NSString) { return hit }

        let target = CPListItem.maximumImageSize
        let scale = displayScale
        let timeout = requestTimeout
        let result = await Task.detached(priority: .utility) { () -> LoadResult in
            switch await loadFull(u, timeout: timeout) {
            case .image(let full): return .image(resized(full, to: target, scale: scale))
            case let other: return other
            }
        }.value

        switch result {
        case .image(let image):
            cache.setObject(image, forKey: url as NSString)
            return image
        case .dead:
            deadUrls.insert(url)
            return nil
        case .unavailable:
            return nil
        }
    }

    /// An SF Symbol for a row with no cover (yet).
    static func placeholder(for item: CarItem) -> UIImage? {
        let name: String
        switch item.id {
        case CarIds.shared.FOR_YOU: name = "sparkles"
        case CarIds.shared.HOME: name = "house.fill"
        case CarIds.shared.RECOMMENDATIONS: name = "sparkles"
        case CarIds.shared.COLLECTION: name = "books.vertical"
        case CarIds.shared.TRACKS: name = "music.note"
        case CarIds.shared.FRIENDS: name = "person.2.fill"
        case CarIds.shared.ALBUMS: name = "square.stack"
        case CarIds.shared.ARTISTS: name = "person.fill"
        case CarIds.shared.PLAYLISTS: name = "music.note.list"
        case CarIds.shared.LOVED: name = "heart.fill"
        case CarIds.shared.COLLECTION_RADIO: name = "dot.radiowaves.left.and.right"
        default:
            // The shared rule (Android draws the same choice as desktop's icons).
            switch CarBrowseKt.carPlaceholderArt(item: item) {
            case .shuffle: name = "shuffle"
            case .radio: name = "dot.radiowaves.left.and.right"
            case .loved: name = "heart.fill"
            case .play: name = "play.fill"
            case .artist: name = "person.fill"
            case .playlist: name = "music.note.list"
            case .music: name = "music.note"
            default: name = "folder"
            }
        }
        return UIImage(systemName: name)
    }

    // MARK: Loading (off the main actor)

    private enum LoadResult {
        case image(UIImage)
        /// Definitely no image here: don't ask again this session.
        case dead
        /// Couldn't tell (offline, timeout, a server error): try again later.
        case unavailable
    }

    /// Memory or disk store first, then the file or the network.
    private nonisolated static func loadFull(_ url: URL, timeout: TimeInterval) async -> LoadResult {
        if let stored = PCImageStore.load(url) { return .image(stored) }
        let data: Data
        if url.isFileURL {
            guard FileManager.default.fileExists(atPath: url.path) else { return .dead }
            guard let read = try? Data(contentsOf: url) else { return .unavailable }
            data = read
        } else {
            var request = URLRequest(url: url)
            request.timeoutInterval = timeout
            let body: Data
            let response: URLResponse
            do {
                (body, response) = try await URLSession.shared.data(for: request)
            } catch {
                return .unavailable   // URLError: offline, timeout, cancelled
            }
            guard let status = (response as? HTTPURLResponse)?.statusCode else { return .unavailable }
            if status == 404 || status == 410 { return .dead }
            guard (200..<300).contains(status) else { return .unavailable }
            data = body
        }
        guard let image = UIImage(data: data) else { return .dead }
        PCImageStore.store(url, data, image)
        return .image(image)
    }

    /// Scale-to-fill crop into [size] points at [scale].
    private nonisolated static func resized(_ image: UIImage, to size: CGSize, scale: CGFloat) -> UIImage {
        guard size.width > 0, size.height > 0, image.size.width > 0, image.size.height > 0 else { return image }
        let format = UIGraphicsImageRendererFormat()
        format.scale = scale
        let ratio = max(size.width / image.size.width, size.height / image.size.height)
        let drawn = CGSize(width: image.size.width * ratio, height: image.size.height * ratio)
        let origin = CGPoint(x: (size.width - drawn.width) / 2, y: (size.height - drawn.height) / 2)
        return UIGraphicsImageRenderer(size: size, format: format).image { _ in
            image.draw(in: CGRect(origin: origin, size: drawn))
        }
    }
}
