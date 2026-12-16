import AVFoundation
import Foundation
// Kotlin's types (StreamCacheStart, StreamCachePiece) aren't Sendable; they're
// read once on the loader's queue after the Kotlin call returns.
@preconcurrency import Shared
import UniformTypeIdentifiers

// MARK: - The stream cache's AVAssetResourceLoader (#974)
//
// One play of a plug-in stream (`PlaybackRouter.playPluginStream`) whose cache
// key isn't nil. AVPlayer asks this loader for byte ranges of a `pcstream://`
// URL; it answers from `Caches/StreamCache/<sha256>.bin` where the shared index
// (`IosStreamCache`) says the bytes are on disk, and from the real URL otherwise,
// writing what it fetches. The shared store decides what is on disk and evicts;
// this file only moves bytes.
//
// Modes, decided once per play:
// - starting: `begin` is running; requests wait.
// - probing: new or unknown entry. One GET with `Range: bytes=0-`. A 206 with a
//   total in Content-Range makes the play RANGED (the probe becomes the first
//   request's fetch). Anything else 2xx with a Content-Length makes it
//   SEQUENTIAL and the same body is the whole-file download. With no length
//   (typically a server-side transcode) the play isn't cached: the probe is
//   cancelled, nothing is recorded, and `onNeedsDirectPlayback` tells the
//   player to play the real URL directly (**direct**). AVPlayer can't play a
//   resource-loader item without a length, and waiting for the whole body
//   would delay the start. Each later play of such a track probes again.
// - ranged: each request is split by `plan` into on-disk pieces (read from the
//   file) and missing pieces (fetched with `Range: bytes=a-(b-1)`, written,
//   then `recordWritten`). A 206 that starts before the asked offset is skipped
//   to it and not written; one that starts after it is fetched again with no
//   Range header (`StreamCacheRules.checkRange`).
// - sequentialFirst: one body from 0, appended to the file; requests are
//   answered from the file as bytes arrive. Content information says no byte
//   ranges, with the server's Content-Length. At the end, only if exactly that
//   length arrived (`StreamCacheRules.isComplete`), `recordComplete`, and the
//   play becomes `complete`; a short body is discarded and passed through.
// - complete: a finished SEQUENTIAL entry, served like ranged without writing.
//
// A transient network error (connection lost, timed out, offline, host
// unreachable) is retried with the shared backoff (`StreamCacheRules.retryDelayMs`,
// 3 tries over ~10 s) before the request fails: a piece resumes at its job's
// offset; a whole-file body starts again from 0 and skips the bytes on disk.
// Errors handed to AVFoundation keep only their domain and code (no URL).
//
// Any file error (a failed write, a short read, a purged file) discards the
// entry and the loader passes the network through for the rest of the play
// (`writable` false): every request is fetched without writing. An HTTP status
// of 400 or more fails the request with that code (`lastHttpStatus`), which
// `IosAVPlayer.failedHttpStatus` reads for the plug-in settings message.
//
// All state lives on `queue`: AVFoundation calls the delegate there, and the
// URLSession's delegate queue runs on it. Kotlin calls run in order through
// one chain of tasks (`kotlin`), so `setInfo` always precedes `recordWritten`
// and `end` comes last; their results hop back to `queue`. Logs carry only the
// file name's first 8 characters and byte counts, never the URL or the key.
// @unchecked Sendable: every mutable property is touched only on `queue` (the
// resource loader's and the URLSession's delegate queue), except `status`,
// which is behind `statusLock`, and `onNeedsDirectPlayback`, set and read on main.
final class StreamCacheLoader: NSObject, AVAssetResourceLoaderDelegate, URLSessionDataDelegate, @unchecked Sendable {
    private enum Mode { case starting, probing, ranged, sequentialFirst, complete, direct }

    /// Called on the main queue when this play can't be cached (no length,
    /// not ranged): the player plays the real URL directly instead.
    var onNeedsDirectPlayback: (() -> Void)?

    /// One AVPlayer loading request. Confined to the loader's queue.
    private final class Job: @unchecked Sendable {
        let request: AVAssetResourceLoadingRequest
        var offset: Int64
        /// Exclusive end asked for, nil for "to the end of the resource".
        let askedEnd: Int64?
        let hasData: Bool
        var pieces: [Piece] = []
        var fetchId: Int?
        var infoFilled = false
        var serving = false
        /// Retries of the current piece after transient network errors; reset when bytes arrive.
        var retries = 0

        init(_ request: AVAssetResourceLoadingRequest) {
            self.request = request
            if let data = request.dataRequest {
                hasData = true
                offset = data.requestedOffset
                askedEnd = data.requestsAllDataToEndOfResource ? nil : data.requestedOffset + Int64(data.requestedLength)
            } else {
                hasData = false
                offset = 0
                askedEnd = 0
            }
        }
    }

    /// A byte span of a request: on disk, or to fetch (end nil: to the end of the resource).
    private struct Piece {
        let start: Int64
        let end: Int64?
        let onDisk: Bool
    }

    /// One URLSession data task.
    private final class Fetch {
        enum Kind { case probe, piece, body }
        var kind: Kind
        let task: URLSessionDataTask
        var job: Job?
        /// Absolute offset of the next byte that arrives (after `skip`).
        var position: Int64
        /// Bytes still to drop: a server that ignored Range sends from 0.
        var skip: Int64 = 0
        var pieceEnd: Int64?
        var write: Bool
        /// Sent without a Range header (a range answer started past the request).
        var plain = false
        var progressed = false
        var spanStart: Int64 = 0
        var spanEnd: Int64 = 0

        init(kind: Kind, task: URLSessionDataTask, job: Job?, position: Int64, pieceEnd: Int64?, write: Bool) {
            self.kind = kind
            self.task = task
            self.job = job
            self.position = position
            self.pieceEnd = pieceEnd
            self.write = write
        }
    }

    private static let chunk: Int64 = 512 * 1024
    private static let recordEvery: Int64 = 1024 * 1024

    private let realURL: URL
    private let key: String
    private let cache: IosStreamCache
    private let queue = DispatchQueue(label: "com.parachord.streamcache.loader")
    private var session: URLSession?

    private var mode: Mode = .starting
    private var started = false
    private var finished = false
    private var writable = true
    private var file: FileHandle?
    private var logTag = "--------"
    private var totalLength: Int64?
    /// The whole-file body's Content-Length from the probe; the body is complete only at exactly this.
    private var declaredLength: Int64?
    private var contentType: String?
    private var jobs: [Job] = []
    private var fetches: [Int: Fetch] = [:]
    private var seqArrived: Int64 = 0
    private var seqDone = false
    private var pumpScheduled = false
    private var diskBytes: Int64 = 0
    private var netBytes: Int64 = 0
    private var chain: Task<Void, Never>?
    private var probeRetries = 0
    private var bodyRetries = 0
    private var retryItems: [DispatchWorkItem] = []

    private let statusLock = NSLock()
    private var status = 0
    /// The last status of 400 or more from the real server, 0 if none.
    var lastHttpStatus: Int {
        statusLock.lock(); defer { statusLock.unlock() }
        return status
    }

    init(realURL: URL, key: String, cache: IosStreamCache) {
        self.realURL = realURL
        self.key = key
        self.cache = cache
        super.init()
        let config = URLSessionConfiguration.default
        config.urlCache = nil
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        let delegateQueue = OperationQueue()
        delegateQueue.maxConcurrentOperationCount = 1
        delegateQueue.underlyingQueue = queue
        session = URLSession(configuration: config, delegate: self, delegateQueue: delegateQueue)
    }

    func makeAsset() -> AVURLAsset {
        let asset = AVURLAsset(url: URL(string: "pcstream://\(UUID().uuidString)")!)
        asset.resourceLoader.setDelegate(self, queue: queue)
        queue.async { self.start() }
        return asset
    }

    /// Cancels every task, closes the file and ends the cache session. Safe to call again.
    func finish() {
        queue.async {
            guard !self.finished else { return }
            self.finished = true
            for item in self.retryItems { item.cancel() }
            self.retryItems.removeAll()
            for fetch in self.fetches.values {
                self.flushSpan(fetch)
                fetch.task.cancel()
            }
            self.fetches.removeAll()
            self.session?.invalidateAndCancel()
            self.session = nil
            for job in self.jobs where !job.request.isFinished && !job.request.isCancelled {
                job.request.finishLoading(with: NSError(domain: NSURLErrorDomain, code: NSURLErrorCancelled))
            }
            self.jobs.removeAll()
            try? self.file?.close()
            self.file = nil
            NSLog("STREAMCACHE %@ end: %lld bytes disk, %lld bytes net", self.logTag, self.diskBytes, self.netBytes)
            if self.started {
                let cache = self.cache, key = self.key
                self.kotlin { _ = try? await cache.end(key: key) }
            }
        }
    }

    // MARK: Start

    private func start() {
        guard !started, !finished else { return }
        started = true
        let cache = self.cache, key = self.key
        kotlin {
            let s = try? await cache.begin(key: key)
            self.queue.async { self.didBegin(s) }
        }
    }

    private func didBegin(_ s: StreamCacheStart?) {
        guard !finished else { return }
        guard let s else {
            writable = false
            mode = .probing
            startProbe()
            return
        }
        logTag = String(s.fileName.prefix(8))
        let known = s.mode != nil && (s.totalLength?.int64Value ?? 0) > 0
        let path = cache.filePath(fileName: s.fileName)
        let exists = FileManager.default.fileExists(atPath: path)
        var reuse = known
        if known && !exists {
            // Purged by iOS: the index is wrong. Start over as a new entry.
            NSLog("STREAMCACHE %@ file missing, starting over", logTag)
            let cache = self.cache, key = self.key
            kotlin { _ = try? await cache.discard(key: key) }
            reuse = false
        }
        if !exists { FileManager.default.createFile(atPath: path, contents: nil) }
        file = FileHandle(forUpdatingAtPath: path)
        if file == nil {
            fileFailed()
            reuse = false
        }
        if reuse, let total = s.totalLength?.int64Value {
            totalLength = total
            contentType = s.contentType
            mode = s.mode == StreamCacheMode.ranged ? .ranged : .complete
            for job in jobs { serve(job) }
        } else {
            mode = .probing
            startProbe()
        }
    }

    private func startProbe() {
        guard let task = makeTask(from: 0, to: nil) else { return }
        fetches[task.taskIdentifier] = Fetch(kind: .probe, task: task, job: nil, position: 0, pieceEnd: nil, write: false)
        task.resume()
    }

    // MARK: AVAssetResourceLoaderDelegate

    func resourceLoader(_ resourceLoader: AVAssetResourceLoader,
                        shouldWaitForLoadingOfRequestedResource loadingRequest: AVAssetResourceLoadingRequest) -> Bool {
        guard !finished else { return false }
        let job = Job(loadingRequest)
        jobs.append(job)
        switch mode {
        case .starting, .direct: break
        case .probing:
            // A probe that failed (offline, an error status) is tried again for a new request.
            if !fetches.values.contains(where: { $0.kind == .probe }) { startProbe() }
        case .ranged, .complete: serve(job)
        case .sequentialFirst: pumpSequential()
        }
        return true
    }

    func resourceLoader(_ resourceLoader: AVAssetResourceLoader, didCancel loadingRequest: AVAssetResourceLoadingRequest) {
        guard let i = jobs.firstIndex(where: { $0.request === loadingRequest }) else { return }
        let job = jobs.remove(at: i)
        if let id = job.fetchId, let fetch = fetches.removeValue(forKey: id) {
            flushSpan(fetch)
            fetch.task.cancel()
        }
    }

    // MARK: Ranged and complete

    private func serve(_ job: Job) {
        guard !job.serving, let total = totalLength else { return }
        job.serving = true
        fillInfo(job)
        let end = min(job.askedEnd ?? total, total)
        guard job.hasData, job.offset < end else { finishJob(job); return }
        if !writable || file == nil {
            job.pieces = [Piece(start: job.offset, end: end, onDisk: false)]
            advance(job)
            return
        }
        let cache = self.cache, key = self.key, offset = job.offset
        kotlin {
            let planned = (try? await cache.plan(key: key, offset: offset, length: end - offset)) ?? []
            self.queue.async {
                guard !self.finished, self.jobs.contains(where: { $0 === job }) else { return }
                job.pieces = planned.isEmpty
                    ? [Piece(start: offset, end: end, onDisk: false)]
                    : planned.map { Piece(start: $0.start, end: $0.end, onDisk: $0.onDisk) }
                self.advance(job)
            }
        }
    }

    /// Works through the job's pieces: disk pieces one chunk per queue turn
    /// (so a cancel or a seek's new request is handled between chunks, and
    /// AVFoundation isn't handed a whole file at once), the first missing
    /// piece by a fetch.
    private func advance(_ job: Job) {
        while let piece = job.pieces.first {
            if let end = piece.end, job.offset >= end {
                job.pieces.removeFirst()
                continue
            }
            if piece.onDisk, writable, file != nil, let end = piece.end {
                if respondFromFile(job, upTo: end) {
                    queue.async {
                        guard self.isActive(job) else { return }
                        self.advance(job)
                    }
                    return
                }
                fileFailed()
                job.pieces = [Piece(start: job.offset, end: job.pieces.last?.end, onDisk: false)]
                continue
            }
            startFetch(job, to: piece.end)
            return
        }
        finishJob(job)
    }

    private func startFetch(_ job: Job, to end: Int64?, plain: Bool = false) {
        guard let task = makeTask(from: job.offset, to: end, ranged: !plain) else { return }
        let write = writable && mode == .ranged && file != nil
        let fetch = Fetch(kind: .piece, task: task, job: job, position: job.offset, pieceEnd: end, write: write)
        fetch.plain = plain
        fetches[task.taskIdentifier] = fetch
        job.fetchId = task.taskIdentifier
        task.resume()
    }

    private func makeTask(from start: Int64, to end: Int64?, ranged: Bool = true) -> URLSessionDataTask? {
        guard let session else { return nil }
        var request = URLRequest(url: realURL)
        if ranged {
            request.setValue(end.map { "bytes=\(start)-\($0 - 1)" } ?? "bytes=\(start)-", forHTTPHeaderField: "Range")
        }
        return session.dataTask(with: request)
    }

    // MARK: Sequential first play

    /// Answers each waiting request with at most one chunk from the file; when
    /// one is still behind the bytes that arrived, another turn follows.
    private func pumpSequential() {
        guard mode == .sequentialFirst else { return }
        var behind = false
        for job in jobs {
            if job.request.contentInformationRequest != nil && !job.infoFilled {
                guard totalLength != nil || seqDone else { continue }
                fillInfo(job)
            }
            let end = job.askedEnd.map { e in totalLength.map { min(e, $0) } ?? e } ?? totalLength
            guard job.hasData else { finishJob(job); continue }
            let available = min(seqArrived, end ?? seqArrived)
            if job.offset < available, !respondFromFile(job, upTo: available) {
                fileFailed()
                return
            }
            if job.offset < available {
                behind = true
            } else if let end, job.offset >= end {
                finishJob(job)
            }
        }
        if behind && !pumpScheduled {
            pumpScheduled = true
            queue.async {
                self.pumpScheduled = false
                guard !self.finished else { return }
                self.pumpSequential()
            }
        }
    }

    private func bodyEnded(_ error: Error?) {
        if let error {
            // The server has no ranges, so the body can't resume mid-way: a transient
            // drop starts it again from 0, dropping the bytes already on disk.
            if Self.isTransient(error), writable,
               scheduleRetry(attempt: bodyRetries, { [weak self] in self?.restartBody() }) {
                bodyRetries += 1
                NSLog("STREAMCACHE %@ body interrupted after %lld bytes, retry %d", logTag, seqArrived, bodyRetries)
                return
            }
            NSLog("STREAMCACHE %@ body failed after %lld bytes", logTag, seqArrived)
            for job in jobs { finishJob(job, error: Self.plain(error)) }
            return
        }
        seqDone = true
        guard seqArrived > 0 else {
            for job in jobs { finishJob(job, error: NSError(domain: "StreamCache", code: -1)) }
            return
        }
        guard StreamCacheRules.shared.isComplete(arrived: seqArrived, declared: declaredLength ?? -1) else {
            // Ended cleanly but not at the declared length (a proxy, a decoded body): never
            // save it as complete. Drop the entry; the rest of this play comes from the network.
            NSLog("STREAMCACHE %@ short body %lld of %lld", logTag, seqArrived, declaredLength ?? -1)
            passThrough("short body")
            return
        }
        totalLength = seqArrived
        if writable {
            let cache = self.cache, key = self.key, total = seqArrived, type = contentType
            kotlin { _ = try? await cache.recordComplete(key: key, totalLength: total, contentType: type) }
        }
        NSLog("STREAMCACHE %@ sequential complete, %lld bytes", logTag, seqArrived)
        // The rest is on disk: waiting requests are served from it like a
        // complete entry (`plan` runs after `recordComplete` in the chain).
        mode = writable ? .complete : .ranged
        for job in jobs { serve(job) }
    }

    /// A new whole-file request after a transient drop: the bytes already on disk are skipped.
    private func restartBody() {
        guard !finished, mode == .sequentialFirst, writable,
              !fetches.values.contains(where: { $0.kind == .body }),
              let task = makeTask(from: 0, to: nil) else { return }
        let fetch = Fetch(kind: .body, task: task, job: nil, position: 0, pieceEnd: nil, write: true)
        fetch.skip = seqArrived
        fetches[task.taskIdentifier] = fetch
        task.resume()
    }

    // MARK: URLSessionDataDelegate

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        guard !finished, let fetch = fetches[dataTask.taskIdentifier] else { completionHandler(.cancel); return }
        let http = response as? HTTPURLResponse
        let code = http?.statusCode ?? 200
        if code >= 400 {
            statusLock.lock(); status = code; statusLock.unlock()
            NSLog("STREAMCACHE %@ HTTP %d", logTag, code)
            fetches.removeValue(forKey: dataTask.taskIdentifier)
            completionHandler(.cancel)
            let error = NSError(domain: "StreamCache", code: code)
            if let job = fetch.job { finishJob(job, error: error) } else { for job in jobs { finishJob(job, error: error) } }
            return
        }
        let contentRange = http?.value(forHTTPHeaderField: "Content-Range")
        if fetch.kind == .probe {
            completionHandler(probeAnswered(fetch, http: http, code: code) ? .allow : .cancel)
            return
        }
        if fetch.kind == .body {
            // A restarted whole-file body must be the same file again.
            let p = StreamCacheRules.shared.probe(status: Int32(code), contentRange: contentRange,
                                                  contentLength: http?.expectedContentLength ?? -1)
            if p.kind != StreamCacheProbeKind.direct && p.length == (declaredLength ?? -1) {
                completionHandler(.allow)
            } else {
                fetches.removeValue(forKey: dataTask.taskIdentifier)
                completionHandler(.cancel)
                passThrough("body changed on retry")
            }
            return
        }
        let check = StreamCacheRules.shared.checkRange(status: Int32(code), contentRange: contentRange,
                                                       requested: fetch.position)
        if check.refetchWhole {
            // The answer starts past the request: its bytes can't serve it.
            fetches.removeValue(forKey: dataTask.taskIdentifier)
            completionHandler(.cancel)
            guard let job = fetch.job, jobs.contains(where: { $0 === job }) else { return }
            job.fetchId = nil
            if fetch.plain {
                finishJob(job, error: NSError(domain: "StreamCache", code: -1))
                return
            }
            NSLog("STREAMCACHE %@ range answer past the request, fetching without a range", logTag)
            startFetch(job, to: fetch.pieceEnd, plain: true)
            return
        }
        fetch.skip = check.skip
        if !check.write {
            fetch.write = false
            fetch.spanEnd = fetch.spanStart
        }
        completionHandler(.allow)
    }

    /// Decides the mode from the probe. True when its body is still wanted.
    private func probeAnswered(_ fetch: Fetch, http: HTTPURLResponse?, code: Int) -> Bool {
        contentType = http?.mimeType
        let probe = StreamCacheRules.shared.probe(status: Int32(code),
                                                  contentRange: http?.value(forHTTPHeaderField: "Content-Range"),
                                                  contentLength: http?.expectedContentLength ?? -1)
        if probe.kind == StreamCacheProbeKind.direct {
            // No length (a server-side transcode): don't cache this play. The
            // player swaps in the real URL; finish() cancels the waiting requests.
            mode = .direct
            fetches.removeValue(forKey: fetch.task.taskIdentifier)
            NSLog("STREAMCACHE %@ no length, playing directly", logTag)
            DispatchQueue.main.async { self.onNeedsDirectPlayback?() }
            return false
        }
        let total = probe.length
        if probe.kind == StreamCacheProbeKind.sequential && writable {
            mode = .sequentialFirst
            totalLength = total
            declaredLength = total
            fetch.kind = .body
            fetch.write = true
            let cache = self.cache, key = self.key, type = contentType
            kotlin { _ = try? await cache.setInfo(key: key, totalLength: total, contentType: type, sequential: true) }
            NSLog("STREAMCACHE %@ sequential, length %lld", logTag, total)
            pumpSequential()
            return true
        }
        // Ranged, or a whole body passed through (not writable): each request fetches its own range.
        mode = .ranged
        totalLength = total
        if writable {
            let cache = self.cache, key = self.key, type = contentType
            kotlin { _ = try? await cache.setInfo(key: key, totalLength: total, contentType: type, sequential: false) }
        }
        NSLog("STREAMCACHE %@ ranged, length %lld", logTag, total)
        var keep = false
        if let first = jobs.first(where: { $0.hasData && $0.offset == 0 && !$0.serving }) {
            first.serving = true
            fillInfo(first)
            let end = min(first.askedEnd ?? total, total)
            first.pieces = [Piece(start: 0, end: end, onDisk: false)]
            fetch.kind = .piece
            fetch.job = first
            fetch.pieceEnd = end
            fetch.write = writable && file != nil
            first.fetchId = fetch.task.taskIdentifier
            keep = true
        } else {
            fetches.removeValue(forKey: fetch.task.taskIdentifier)
        }
        for job in jobs where !job.serving { serve(job) }
        return keep
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard !finished, let fetch = fetches[dataTask.taskIdentifier] else { return }
        var bytes = data
        if fetch.skip > 0 {
            let n = Int(min(fetch.skip, Int64(bytes.count)))
            bytes = bytes.subdata(in: n..<bytes.count)
            fetch.skip -= Int64(n)
            if bytes.isEmpty { return }
        }
        netBytes += Int64(bytes.count)
        fetch.progressed = true
        if fetch.kind == .body {
            if writable, !write(bytes, at: seqArrived) {
                fileFailed()
                return
            }
            seqArrived += Int64(bytes.count)
            pumpSequential()
            return
        }
        let start = fetch.position
        if let end = fetch.pieceEnd, start + Int64(bytes.count) > end {
            bytes = bytes.prefix(Int(max(0, end - start)))
        }
        let stop = start + Int64(bytes.count)
        if fetch.write {
            if write(bytes, at: start) {
                noteWritten(fetch, start, stop)
            } else {
                fileFailed()
            }
        }
        fetch.position = stop
        if let job = fetch.job, stop > job.offset, start <= job.offset {
            job.request.dataRequest?.respond(with: bytes.subdata(in: Int(job.offset - start)..<bytes.count))
            job.offset = stop
            job.retries = 0
        }
        if let end = fetch.pieceEnd, stop >= end {
            fetches.removeValue(forKey: dataTask.taskIdentifier)
            flushSpan(fetch)
            dataTask.cancel()
            if let job = fetch.job, jobs.contains(where: { $0 === job }) {
                job.fetchId = nil
                advance(job)
            }
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard !finished, let fetch = fetches.removeValue(forKey: task.taskIdentifier) else { return }
        flushSpan(fetch)
        if let error = error as NSError?, error.domain == NSURLErrorDomain, error.code == NSURLErrorCancelled { return }
        switch fetch.kind {
        case .body:
            bodyEnded(error)
        case .probe:
            if let error, Self.isTransient(error),
               scheduleRetry(attempt: probeRetries, { [weak self] in self?.retryProbe() }) {
                probeRetries += 1
                NSLog("STREAMCACHE %@ probe interrupted, retry %d", logTag, probeRetries)
                return
            }
            for job in jobs { finishJob(job, error: error.map(Self.plain) ?? NSError(domain: "StreamCache", code: -1)) }
        case .piece:
            guard let job = fetch.job, jobs.contains(where: { $0 === job }) else { return }
            job.fetchId = nil
            if let error {
                // Resume from where the bytes stopped; what was written stays recorded.
                if Self.isTransient(error),
                   scheduleRetry(attempt: job.retries, { [weak self] in self?.retryPiece(job) }) {
                    job.retries += 1
                    NSLog("STREAMCACHE %@ fetch interrupted at %lld, retry %d", logTag, job.offset, job.retries)
                    return
                }
                finishJob(job, error: Self.plain(error))
                return
            }
            if fetch.pieceEnd == nil {
                job.pieces.removeAll()   // read to the end of the resource
            } else if !fetch.progressed {
                finishJob(job, error: NSError(domain: "StreamCache", code: -1))
                return
            }
            advance(job)
        }
    }

    // MARK: Files

    private func write(_ data: Data, at offset: Int64) -> Bool {
        guard let file else { return false }
        do {
            try file.seek(toOffset: UInt64(offset))
            try file.write(contentsOf: data)
            return true
        } catch {
            return false
        }
    }

    /// Answers the job with one chunk (at most 512 KB) from the file, below [end].
    /// False on a read error or a short read.
    private func respondFromFile(_ job: Job, upTo end: Int64) -> Bool {
        guard let file else { return false }
        guard job.offset < end else { return true }
        let count = Int(min(Self.chunk, end - job.offset))
        guard (try? file.seek(toOffset: UInt64(job.offset))) != nil,
              let data = try? file.read(upToCount: count), data.count == count else { return false }
        job.request.dataRequest?.respond(with: data)
        job.offset += Int64(count)
        diskBytes += Int64(count)
        return true
    }

    /// Still waiting for bytes: not finished, cancelled or replaced.
    private func isActive(_ job: Job) -> Bool {
        !finished && !job.request.isCancelled && !job.request.isFinished && jobs.contains { $0 === job }
    }

    /// A file error: drop the entry and pass the network through from here on.
    private func fileFailed() { passThrough("file error") }

    /// Drops the entry and passes the network through for the rest of the play.
    private func passThrough(_ reason: String) {
        guard writable else { return }
        writable = false
        NSLog("STREAMCACHE %@ %@, passing through", logTag, reason)
        try? file?.close()
        file = nil
        for fetch in fetches.values {
            fetch.write = false
            fetch.spanEnd = fetch.spanStart
        }
        let cache = self.cache, key = self.key
        kotlin { _ = try? await cache.discard(key: key) }
        guard mode == .sequentialFirst else { return }
        // The body can't answer bytes it has passed: each request fetches its own.
        for (id, fetch) in fetches where fetch.kind == .body {
            fetches.removeValue(forKey: id)
            fetch.task.cancel()
        }
        mode = .ranged
        for job in jobs {
            if totalLength == nil && job.request.contentInformationRequest != nil && !job.infoFilled {
                finishJob(job, error: NSError(domain: "StreamCache", code: -1))
                continue
            }
            fillInfo(job)
            job.serving = true
            let end = job.askedEnd.map { e in totalLength.map { min(e, $0) } ?? e } ?? totalLength
            guard job.hasData else { finishJob(job); continue }
            job.pieces = [Piece(start: job.offset, end: end, onDisk: false)]
            advance(job)
        }
    }

    private func noteWritten(_ fetch: Fetch, _ start: Int64, _ end: Int64) {
        if fetch.spanEnd != start || fetch.spanEnd == fetch.spanStart {
            flushSpan(fetch)
            fetch.spanStart = start
        }
        fetch.spanEnd = end
        if fetch.spanEnd - fetch.spanStart >= Self.recordEvery { flushSpan(fetch) }
    }

    private func flushSpan(_ fetch: Fetch) {
        let start = fetch.spanStart, end = fetch.spanEnd
        fetch.spanStart = end
        guard end > start, writable else { return }
        let cache = self.cache, key = self.key
        kotlin { _ = try? await cache.recordWritten(key: key, start: start, end: end) }
    }

    // MARK: Helpers

    private func fillInfo(_ job: Job) {
        guard !job.infoFilled, let info = job.request.contentInformationRequest else { return }
        job.infoFilled = true
        info.contentType = Self.uti(contentType)
        if let totalLength { info.contentLength = totalLength }
        info.isByteRangeAccessSupported = mode != .sequentialFirst
    }

    private func finishJob(_ job: Job, error: Error? = nil) {
        guard let i = jobs.firstIndex(where: { $0 === job }) else { return }
        jobs.remove(at: i)
        if let id = job.fetchId, let fetch = fetches.removeValue(forKey: id) {
            flushSpan(fetch)
            fetch.task.cancel()
        }
        guard !job.request.isFinished, !job.request.isCancelled else { return }
        if let error { job.request.finishLoading(with: error) } else { job.request.finishLoading() }
    }

    /// Runs Kotlin calls one after another, in the order they were asked for.
    private func kotlin(_ op: @escaping @MainActor () async -> Void) {
        let previous = chain
        chain = Task { @MainActor in
            await previous?.value
            await op()
        }
    }

    /// Runs [block] on the queue after the shared retry delay for [attempt]; false when out of retries.
    /// `finish()` cancels a pending retry.
    private func scheduleRetry(attempt: Int, _ block: @escaping () -> Void) -> Bool {
        let delay = StreamCacheRules.shared.retryDelayMs(attempt: Int32(attempt))
        guard delay >= 0, !finished else { return false }
        let item = DispatchWorkItem { [weak self] in
            guard let self, !self.finished else { return }
            block()
        }
        retryItems.append(item)
        queue.asyncAfter(deadline: .now() + .milliseconds(Int(delay)), execute: item)
        return true
    }

    private func retryProbe() {
        guard mode == .probing, !fetches.values.contains(where: { $0.kind == .probe }) else { return }
        startProbe()
    }

    private func retryPiece(_ job: Job) {
        guard isActive(job), job.fetchId == nil else { return }
        advance(job)
    }

    /// The network drops that a retry can ride out.
    private static func isTransient(_ error: Error) -> Bool {
        let ns = error as NSError
        guard ns.domain == NSURLErrorDomain else { return false }
        return [NSURLErrorNetworkConnectionLost, NSURLErrorTimedOut,
                NSURLErrorNotConnectedToInternet, NSURLErrorCannotConnectToHost].contains(ns.code)
    }

    /// The error without its userInfo: URLSession's carries the real URL (with credentials).
    private static func plain(_ error: Error) -> NSError {
        let ns = error as NSError
        return NSError(domain: ns.domain, code: ns.code)
    }

    private static func uti(_ mime: String?) -> String {
        if let mime, let type = UTType(mimeType: mime), type.conforms(to: .audiovisualContent) {
            return type.identifier
        }
        return "public.mp3"
    }
}
