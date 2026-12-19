import AppIntents
import MediaIntents

// The things Siri can play, in the shapes Apple's audio schemas require (iOS 27).
// They only carry names and an id: what the words mean, and what an id plays, is
// the shared `CarVoice`, as Android's voice play (#932).

@available(iOS 27.0, *)
@AppEntity(schema: .audio.artist)
struct SiriArtist {
    static let defaultQuery = ArtistQuery()
    let id: String
    var name: String
    var displayRepresentation: DisplayRepresentation { DisplayRepresentation(title: "\(name)") }

    init(id: String, name: String) {
        self.id = id
        self.name = name
    }

    struct ArtistQuery: EntityStringQuery {
        func entities(for identifiers: [String]) async throws -> [SiriArtist] {
            identifiers.map { SiriArtist(id: $0, name: $0) }
        }

        func entities(matching string: String) async throws -> [SiriArtist] {
            siriNote("string query SiriArtist \(string)")
            return []
        }
    }
}

@available(iOS 27.0, *)
@AppEntity(schema: .audio.album)
struct SiriAlbum {
    static let defaultQuery = AlbumQuery()
    let id: String
    var title: String
    var artistName: String
    var artists: [SiriArtist]
    var universalProductCode: String?
    var displayRepresentation: DisplayRepresentation {
        DisplayRepresentation(title: "\(title)", subtitle: "\(artistName)")
    }

    init(id: String, title: String, artistName: String) {
        self.id = id
        self.title = title
        self.artistName = artistName
        self.artists = []
    }

    struct AlbumQuery: EntityStringQuery {
        func entities(for identifiers: [String]) async throws -> [SiriAlbum] { [] }

        func entities(matching string: String) async throws -> [SiriAlbum] {
            siriNote("string query SiriAlbum \(string)")
            return []
        }
    }
}

@available(iOS 27.0, *)
@AppEntity(schema: .audio.song)
struct SiriSong {
    static let defaultQuery = SongQuery()
    let id: String
    var title: String
    var artistName: String
    var composerName: String?
    var albumTitle: String?
    var artists: [SiriArtist]
    var album: SiriAlbum?
    var composers: [SiriArtist]
    var internationalStandardRecordingCode: String?
    var displayRepresentation: DisplayRepresentation {
        DisplayRepresentation(title: "\(title)", subtitle: "\(artistName)")
    }

    init(id: String, title: String, artistName: String, albumTitle: String?) {
        self.id = id
        self.title = title
        self.artistName = artistName
        self.albumTitle = albumTitle
        self.artists = []
        self.composers = []
    }

    struct SongQuery: EntityStringQuery {
        func entities(for identifiers: [String]) async throws -> [SiriSong] { [] }

        func entities(matching string: String) async throws -> [SiriSong] {
            siriNote("string query SiriSong \(string)")
            return []
        }
    }
}

@available(iOS 27.0, *)
@AppEntity(schema: .audio.playlist)
struct SiriPlaylist {
    static let defaultQuery = PlaylistQuery()
    let id: String
    var title: String
    var owner: SiriPlaylistOwner?
    var createdByMe: Bool?
    var curatedForMe: Bool?
    var displayRepresentation: DisplayRepresentation { DisplayRepresentation(title: "\(title)") }

    init(id: String, title: String) {
        self.id = id
        self.title = title
    }

    struct PlaylistQuery: EntityStringQuery {
        func entities(for identifiers: [String]) async throws -> [SiriPlaylist] { [] }

        func entities(matching string: String) async throws -> [SiriPlaylist] {
            siriNote("string query SiriPlaylist \(string)")
            return []
        }
    }
}

@available(iOS 27.0, *)
@AppEntity(schema: .audio.algorithmicRadioStation)
struct SiriStation {
    static let defaultQuery = StationQuery()
    let id: String
    var title: String
    var curatedForMe: Bool?
    var displayRepresentation: DisplayRepresentation { DisplayRepresentation(title: "\(title)") }

    init(id: String, title: String) {
        self.id = id
        self.title = title
    }

    struct StationQuery: EntityStringQuery {
        func entities(for identifiers: [String]) async throws -> [SiriStation] { [] }

        func entities(matching string: String) async throws -> [SiriStation] {
            siriNote("string query SiriStation \(string)")
            return []
        }
    }
}

/// Required by the playlist schema; never set.
@available(iOS 27.0, *)
@UnionValue
enum SiriPlaylistOwner {
    case person(IntentPerson)
    case name(String)
}

/// Required by the play schema; never set (the app doesn't warm up a queue).
@available(iOS 27.0, *)
@AppEntity(schema: .audio.warmupAudioQueueResult)
struct SiriWarmQueue {
    static let defaultQuery = WarmQueueQuery()
    let id: String
    var displayRepresentation: DisplayRepresentation { DisplayRepresentation(title: "Queue") }

    struct WarmQueueQuery: EntityStringQuery {
        func entities(for identifiers: [String]) async throws -> [SiriWarmQueue] { [] }

        func entities(matching string: String) async throws -> [SiriWarmQueue] {
            siriNote("string query SiriWarmQueue \(string)")
            return []
        }
    }
}

@available(iOS 27.0, *)
@UnionValue
enum SiriItem {
    case song(SiriSong)
    case album(SiriAlbum)
    case artist(SiriArtist)
    case playlist(SiriPlaylist)
    case station(SiriStation)
}

@available(iOS 27.0, *)
@AppEnum(schema: .audio.playbackAttributes)
enum SiriPlaybackAttribute: String {
    case shuffle
    case `repeat`

    static let caseDisplayRepresentations: [Self: DisplayRepresentation] = [
        .shuffle: "Shuffle",
        .`repeat`: "Repeat",
    ]
}

@available(iOS 27.0, *)
@AppEnum(schema: .audio.queueInsertionLocation)
enum SiriQueueLocation: String {
    case next
    case tail

    static let caseDisplayRepresentations: [Self: DisplayRepresentation] = [
        .next: "Play Next",
        .tail: "Play Last",
    ]
}
