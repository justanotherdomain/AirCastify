import SwiftUI

struct QueueItem: Identifiable, Hashable {
    let url: URL
    let name: String
    var id: URL { url }
    var isTorrent: Bool { !url.isFileURL }
}

@MainActor
final class Caster: ObservableObject {
    @Published private(set) var queue: [QueueItem] = []
    @Published private(set) var selected: QueueItem?
    @Published private(set) var media: MediaInfo?
    @Published var options = CastOptions()
    @Published private(set) var castOptions: CastOptions?  // what the TV is playing now

    @Published private(set) var televisions: [Television] = []
    @Published var television: Television?
    @Published private(set) var searching = false
    @Published private(set) var networkBlocked = false

    @Published private(set) var openingTorrents = 0
    @Published private(set) var preparing = false
    @Published private(set) var casting = false
    @Published private(set) var paused = false
    @Published var position = 0.0
    @Published var scrubbing = false
    @Published var error: String?

    private let server = MediaServer()
    private let folder = FileManager.default.temporaryDirectory.appendingPathComponent("AirCastify-\(ProcessInfo.processInfo.processIdentifier)")
    private let frames = NSCache<NSString, NSImage>()
    private var torrents: [TorrentSession] = []
    private var torrentTasks: [Task<Void, Never>] = []
    private var loadTask: Task<Void, Never>?
    private var castTask: Task<Void, Never>?
    private var target: Television?
    private var pendingSeek: Double?

    var duration: Double { media?.duration ?? 0 }
    var canCast: Bool { media != nil && television != nil && !preparing }
    var hasNewOptions: Bool { casting && castOptions != options }
    var next: QueueItem? {
        guard let selected, let index = queue.firstIndex(of: selected), index + 1 < queue.count else { return nil }
        return queue[index + 1]
    }

    // MARK: Queue

    func add(_ urls: [URL]) {
        for url in urls {
            if url.scheme == "magnet" || url.pathExtension.lowercased() == "torrent" {
                openTorrent(url)
            } else if url.isFileURL {
                append([QueueItem(url: url, name: url.deletingPathExtension().lastPathComponent)])
            }
        }
    }

    /// Accepts a magnet link or the web address of a .torrent file.
    func addLink(_ text: String) {
        let text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let url = URL(string: text), ["magnet", "http", "https"].contains(url.scheme?.lowercased()) else {
            error = "That isn't a magnet link or the web address of a .torrent file."
            return
        }
        openTorrent(url)
    }

    private func openTorrent(_ url: URL) {
        openingTorrents += 1
        torrentTasks.append(Task {
            defer { openingTorrents -= 1 }
            var download: URL?
            defer { download.map { try? FileManager.default.removeItem(at: $0) } }
            do {
                var source = url.isFileURL ? url.path : url.absoluteString
                if url.scheme?.lowercased().hasPrefix("http") == true {
                    let (file, response) = try await URLSession.shared.download(from: url)
                    download = file
                    guard (response as? HTTPURLResponse)?.statusCode == 200 else { throw CastError("The torrent file could not be downloaded.") }
                    source = file.path
                }
                let session = try await TorrentSession.open(source)
                torrents.append(session)
                append(session.videos.map { QueueItem(url: $0.url, name: ($0.name as NSString).deletingPathExtension) })
            } catch {
                if !Task.isCancelled { self.error = error.localizedDescription }
            }
        })
    }

    func cancelTorrents() {
        torrentTasks.forEach { $0.cancel() }
        torrentTasks = []
    }

    private func append(_ items: [QueueItem]) {
        let new = items.filter { !queue.contains($0) }
        queue += new
        if selected == nil, let first = new.first { select(first) }
    }

    func remove(_ item: QueueItem) {
        let following = item == selected ? next : selected
        if item == selected { stop() }
        queue.removeAll { $0 == item }
        if item == selected { select(following ?? queue.first) }
        for (index, torrent) in torrents.enumerated().reversed() where !torrent.videos.contains(where: { video in queue.contains { $0.url == video.url } }) {
            torrents.remove(at: index)
            torrent.close()
        }
    }

    func select(_ item: QueueItem?) {
        guard item != selected else { return }
        selected = item
        media = nil
        position = 0
        loadTask?.cancel()
        guard let item else { return }
        // Keep the languages and sound settings picked for the previous episode
        let previous = options
        loadTask = Task {
            do {
                let info = try await FFmpeg.probe(item.url)
                guard !Task.isCancelled else { return }
                options.audio = info.audio.first { $0.language == previous.audio?.language }
                    ?? info.audio.first(where: \.matchesSystemLanguage) ?? info.audio.first
                options.subtitles = .none
                if case .embedded(let old) = previous.subtitles, let same = info.subtitles.first(where: { $0.language == old.language }) {
                    options.subtitles = .embedded(same)
                }
                options.audioDelay = 0
                options.subtitleDelay = 0
                media = info
            } catch {
                if !Task.isCancelled { self.error = error.localizedDescription }
            }
        }
    }

    func play(_ item: QueueItem) {
        if item != selected {
            stop()
            select(item)
        }
        Task {
            await castTask?.value
            await loadTask?.value
            if selected == item { cast() }
        }
    }

    // MARK: Pictures and download progress

    /// A still from a local video. Torrents have none, because fetching one would download extra parts.
    func frame(at seconds: Double) async -> NSImage? {
        guard let item = selected, !item.isTorrent, duration > 0 else { return nil }
        let second = Int(min(seconds, duration - 1) / 10) * 10
        let key = "\(second) \(item.url.path)" as NSString
        if let known = frames.object(forKey: key) { return known }
        try? await Task.sleep(for: .milliseconds(120))  // skip frames the pointer only passes over
        guard !Task.isCancelled, let data = try? await FFmpeg.frame(of: item.url, at: Double(second)), let image = NSImage(data: data) else { return nil }
        frames.setObject(image, forKey: key)
        return image
    }

    // MARK: Devices

    func search() async {
        guard !searching else { return }
        searching = true
        defer { searching = false }
        while !Task.isCancelled {
            do {
                televisions = try await DLNA.discover()
                networkBlocked = false
                if television == nil || !televisions.contains(television!) { television = televisions.first }
                return
            } catch is NetworkBlocked {
                networkBlocked = true
                try? await Task.sleep(for: .seconds(2))
            } catch {
                self.error = error.localizedDescription
                return
            }
        }
    }

    // MARK: Playback

    /// Sends the selected video to the TV, starting at the timeline's position.
    func cast() {
        guard canCast, let item = selected, let television else { return }
        let (start, options) = (position, options)
        let previous = castTask
        previous?.cancel()
        castTask = Task {
            await previous?.value
            guard !Task.isCancelled else { return }
            await run(item, options, television, from: start)
        }
    }

    private func run(_ item: QueueItem, _ options: CastOptions, _ tv: Television, from start: Double) async {
        let awake = ProcessInfo.processInfo.beginActivity(options: .idleSystemSleepDisabled, reason: "Casting to TV")
        defer { ProcessInfo.processInfo.endActivity(awake) }
        preparing = true
        position = start
        var finished = false
        do {
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            if item.isTorrent {
                if let status = await TorrentSession.status(of: item.url) { try FFmpeg.checkSpace(for: status.size - status.done, in: folder) }
                try await loadLive(item, options, tv, from: start)
            } else {
                let prepared = try await FFmpeg.prepare(item.url, options, in: folder)
                let urls = try await server.publish(prepared, host: DLNA.localAddress(towards: tv))
                try await DLNA.load(urls.video, subtitles: urls.subtitles, title: item.name, live: false, on: tv)
                pendingSeek = start > 0 ? start : nil
            }
            (casting, target, castOptions, paused, preparing) = (true, tv, options, false, false)
            finished = try await follow(item, options, tv, from: start)
        } catch {
            if !Task.isCancelled { self.error = error.localizedDescription }
        }
        (casting, target, castOptions, paused, preparing, pendingSeek) = (false, nil, nil, false, false, nil)
        server.unpublish()
        try? FileManager.default.removeItem(at: folder)
        if finished {
            position = 0
            // Not awaited: play() waits for this task to end
            if let next { play(next) }
        }
    }

    private func loadLive(_ item: QueueItem, _ options: CastOptions, _ tv: Television, from start: Double) async throws {
        let url = try await server.publishLive(FFmpeg.liveArguments(item.url, options, from: start), host: DLNA.localAddress(towards: tv))
        try await DLNA.load(url, subtitles: nil, title: item.name, live: true, on: tv)
    }

    /// Tracks the TV until it stops. Returns true when the video ran to its end.
    private func follow(_ item: QueueItem, _ options: CastOptions, _ tv: Television, from start: Double) async throws -> Bool {
        var offset = item.isTorrent ? start : 0  // a live stream's clock starts at 0 wherever it begins
        var (started, last, failures, refusals) = (false, start, 0, 0)
        while true {
            try await Task.sleep(for: .seconds(1))
            if let goal = pendingSeek, item.isTorrent || started {
                do {
                    if item.isTorrent {
                        try await loadLive(item, options, tv, from: goal)
                        (offset, started) = (goal, false)
                    } else {
                        try await DLNA.seek(tv, to: goal)
                    }
                    if pendingSeek == goal { pendingSeek = nil }
                    (last, refusals) = (goal, 0)
                } catch {
                    // TVs refuse to seek while they are still loading, so try again for a while
                    try Task.checkCancellation()
                    refusals += 1
                    if refusals == 10 {
                        (pendingSeek, refusals) = (nil, 0)
                        self.error = error.localizedDescription
                    }
                }
                continue
            }
            guard let status = try? await DLNA.status(tv) else {
                try Task.checkCancellation()
                failures += 1
                if failures == 5 { throw CastError("Lost contact with the TV.") }
                continue
            }
            failures = 0
            if ["STOPPED", "NO_MEDIA_PRESENT"].contains(status.state) {
                if started { return duration > 0 && last > duration - 20 }
                continue
            }
            if status.state == "PLAYING" { started = true }
            paused = status.state == "PAUSED_PLAYBACK"
            guard started, pendingSeek == nil else { continue }
            last = offset + status.position
            if !scrubbing { position = min(last, duration) }
        }
    }

    func playPause() {
        guard casting else { return cast() }
        let resume = paused
        command { try await resume ? DLNA.play($0) : DLNA.pause($0) }
    }

    func seek(to seconds: Double) {
        position = min(max(0, seconds), duration)
        if casting { pendingSeek = position }
    }

    func stop() {
        command { try await DLNA.stop($0) }
        castTask?.cancel()
    }

    private func command(_ action: @escaping (Television) async throws -> Void) {
        guard let target else { return }
        Task {
            do { try await action(target) } catch { self.error = error.localizedDescription }
        }
    }

    func quit() {
        server.unpublish()
        torrents.forEach { $0.close() }
        try? FileManager.default.removeItem(at: folder)
    }
}
