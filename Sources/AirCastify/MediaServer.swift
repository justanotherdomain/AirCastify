import Foundation
import Network

/// Small HTTP server the TV reads from. Paths contain a random token, so other devices cannot guess them.
final class MediaServer {
    private let queue = DispatchQueue(label: "media-server")
    private var listener: NWListener?
    private enum Content {
        case file(URL)
        case live([String])  // ffmpeg arguments
    }
    private var contents: [String: Content] = [:]
    private var running: [ObjectIdentifier: Process] = [:]
    private var captionURL: String?

    func start() async throws -> UInt16 {
        if let port = listener?.port?.rawValue { return port }
        let listener = try NWListener(using: .tcp)
        listener.newConnectionHandler = { [weak self] connection in
            guard let self else { return connection.cancel() }
            connection.start(queue: self.queue)
            self.receive(connection, Data())
        }
        try await withCheckedThrowingContinuation { (done: CheckedContinuation<Void, Error>) in
            listener.stateUpdateHandler = { state in
                switch state {
                case .ready:
                    listener.stateUpdateHandler = nil
                    done.resume()
                case .failed(let error):
                    listener.stateUpdateHandler = nil
                    done.resume(throwing: error)
                default: break
                }
            }
            listener.start(queue: queue)
        }
        self.listener = listener
        return listener.port!.rawValue
    }

    func publish(_ media: PreparedMedia, host: String) async throws -> (video: URL, subtitles: URL?) {
        let base = "http://\(host):\(try await start())"
        let token = UUID().uuidString
        let video = "/\(token)/video.mkv"
        let subtitles = "/\(token)/subtitles.srt"
        queue.sync {
            replace([video: .file(media.video)])
            contents[subtitles] = media.subtitles.map(Content.file)
            captionURL = media.subtitles.map { _ in base + subtitles }
        }
        return (URL(string: base + video)!, media.subtitles.map { _ in URL(string: base + subtitles)! })
    }

    /// Publishes a stream that ffmpeg produces while the TV plays it. It cannot be rewound, only restarted.
    func publishLive(_ arguments: [String], host: String) async throws -> URL {
        let port = try await start()
        let path = "/\(UUID().uuidString)/video.mkv"
        queue.sync {
            replace([path: .live(arguments)])
            captionURL = nil
        }
        return URL(string: "http://\(host):\(port)\(path)")!
    }

    func unpublish() { queue.sync { replace([:]) } }

    private func replace(_ new: [String: Content]) {
        contents = new
        running.values.forEach { $0.terminate() }
        running = [:]
    }

    /// nil means the range cannot be satisfied.
    static func parseRange(_ header: String, size: UInt64) -> Range<UInt64>? {
        guard size > 0, header.hasPrefix("bytes=") else { return nil }
        let parts = header.dropFirst(6).split(separator: "-", omittingEmptySubsequences: false)
        guard parts.count == 2 else { return nil }
        if parts[0].isEmpty {
            guard let count = UInt64(parts[1]), count > 0 else { return nil }
            return (size - min(count, size))..<size
        }
        guard let start = UInt64(parts[0]), start < size else { return nil }
        if parts[1].isEmpty { return start..<size }
        guard let end = UInt64(parts[1]), end >= start else { return nil }
        return start..<(min(end, size - 1) + 1)
    }

    private func receive(_ connection: NWConnection, _ buffer: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 16_384) { [weak self] data, _, done, error in
            guard let self, let data, error == nil else { return connection.cancel() }
            let buffer = buffer + data
            if let end = buffer.range(of: Data("\r\n\r\n".utf8)) {
                self.respond(connection, String(decoding: buffer[..<end.lowerBound], as: UTF8.self))
            } else if done || buffer.count > 16_384 {
                connection.cancel()
            } else {
                self.receive(connection, buffer)
            }
        }
    }

    private func respond(_ connection: NWConnection, _ request: String) {
        let lines = request.components(separatedBy: "\r\n")
        let start = lines[0].split(separator: " ")
        guard start.count >= 2, ["GET", "HEAD"].contains(start[0]) else {
            return finish(connection, "405 Method Not Allowed")
        }
        let range = lines.first { $0.lowercased().hasPrefix("range:") }.map { $0.dropFirst(6).trimmingCharacters(in: .whitespaces) }
        let content = contents[String(start[1])]
        if case .live(let arguments) = content {
            guard range == nil || range == "bytes=0-" else { return finish(connection, "416 Range Not Satisfiable") }
            let head = Self.head("200 OK", ["Content-Type: video/x-matroska", "transferMode.dlna.org: Streaming",
                                            "contentFeatures.dlna.org: \(DLNA.features(live: true))"])
            return start[0] == "GET" ? startLive(connection, head, arguments) : send(connection, head)
        }
        guard case .file(let file) = content, let handle = try? FileHandle(forReadingFrom: file),
              let size = try? handle.seekToEnd() else {
            return finish(connection, "404 Not Found")
        }
        var wanted = 0..<size
        var status = "200 OK"
        var headers = [
            "Content-Type: \(file.pathExtension == "srt" ? "application/x-subrip" : "video/x-matroska")",
            "Accept-Ranges: bytes",
            "transferMode.dlna.org: Streaming",
            "contentFeatures.dlna.org: \(DLNA.features(live: false))",
        ]
        if let captionURL { headers.append("CaptionInfo.sec: \(captionURL)") }
        if let range {
            guard let parsed = Self.parseRange(range, size: size) else {
                return finish(connection, "416 Range Not Satisfiable", ["Content-Range: bytes */\(size)"])
            }
            wanted = parsed
            status = "206 Partial Content"
            headers.append("Content-Range: bytes \(wanted.lowerBound)-\(wanted.upperBound - 1)/\(size)")
        }
        headers.append("Content-Length: \(wanted.count)")
        let head = Self.head(status, headers)
        guard start[0] == "GET", (try? handle.seek(toOffset: wanted.lowerBound)) != nil else {
            return send(connection, head)
        }
        connection.send(content: head, completion: .contentProcessed { [weak self] error in
            error == nil ? self?.stream(connection, handle, left: wanted.count) : connection.cancel()
        })
    }

    private func stream(_ connection: NWConnection, _ handle: FileHandle, left: Int) {
        guard left > 0, let chunk = try? handle.read(upToCount: min(left, 1 << 20)), !chunk.isEmpty else {
            return send(connection, nil)
        }
        connection.send(content: chunk, completion: .contentProcessed { [weak self] error in
            error == nil ? self?.stream(connection, handle, left: left - chunk.count) : connection.cancel()
        })
    }

    private func startLive(_ connection: NWConnection, _ head: Data, _ arguments: [String]) {
        let process = FFmpeg.process("ffmpeg", arguments)
        let output = Pipe()
        process.standardOutput = output
        process.standardError = FileHandle.nullDevice
        guard (try? process.run()) != nil else { return finish(connection, "500 Internal Server Error") }
        let id = ObjectIdentifier(process)
        running[id] = process
        func stop() {  // always called on `queue`
            process.terminate()
            running[id] = nil
        }
        func pump() {
            // Reading waits for the download, so it must not hold up `queue`
            DispatchQueue.global().async {
                let chunk = output.fileHandleForReading.availableData
                self.queue.async {
                    guard !chunk.isEmpty else {
                        stop()
                        return self.send(connection, nil)
                    }
                    connection.send(content: chunk, completion: .contentProcessed { error in
                        if error == nil { return pump() }
                        stop()
                        connection.cancel()
                    })
                }
            }
        }
        connection.send(content: head, completion: .contentProcessed { error in
            if error == nil { return pump() }
            stop()
            connection.cancel()
        })
    }

    private static func head(_ status: String, _ headers: [String]) -> Data {
        Data((["HTTP/1.1 \(status)"] + headers + ["Connection: close", "", ""]).joined(separator: "\r\n").utf8)
    }

    private func finish(_ connection: NWConnection, _ status: String, _ headers: [String] = []) {
        send(connection, Self.head(status, headers + ["Content-Length: 0"]))
    }

    private func send(_ connection: NWConnection, _ data: Data?) {
        connection.send(content: data, contentContext: .finalMessage, isComplete: true,
                        completion: .contentProcessed { _ in connection.cancel() })
    }
}
