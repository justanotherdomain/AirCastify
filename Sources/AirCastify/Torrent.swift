import Foundation

/// One open torrent. A bundled helper downloads the parts being read and serves them on this Mac only.
final class TorrentSession {
    struct Video: Decodable {
        let url: URL
        let name: String
        let size: Int64
    }

    struct Status: Decodable {
        let done: Int64
        let size: Int64
        let peers: Int
    }

    let videos: [Video]
    private let process: Process
    private let input: Pipe  // the helper exits when this closes, even if the app crashes
    private let folder: URL

    private init(videos: [Video], process: Process, input: Pipe, folder: URL) {
        (self.videos, self.process, self.input, self.folder) = (videos, process, input, folder)
    }

    /// Waits until the torrent's file list is known. Cancelling the task gives up.
    static func open(_ source: String) async throws -> TorrentSession {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("AirCastify-torrent-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let log = folder.appendingPathComponent("log.txt")
        FileManager.default.createFile(atPath: log.path, contents: nil)
        let process = Process()
        process.executableURL = Bundle.main.bundleURL.appendingPathComponent("Contents/Helpers/aircastify-torrent")
        process.arguments = [source, folder.path]
        let (input, output) = (Pipe(), Pipe())
        process.standardInput = input
        process.standardOutput = output
        process.standardError = try FileHandle(forWritingTo: log)
        do {
            try process.run()
            let line = await withTaskCancellationHandler {
                await withCheckedContinuation { done in
                    DispatchQueue.global().async {
                        var line = Data()
                        while !line.contains(UInt8(ascii: "\n")) {
                            let chunk = output.fileHandleForReading.availableData
                            if chunk.isEmpty { break }
                            line += chunk
                        }
                        done.resume(returning: line)
                    }
                }
            } onCancel: {
                process.terminate()
            }
            try Task.checkCancellation()
            guard let videos = try? JSONDecoder().decode([Video].self, from: line) else {
                let reason = (try? String(contentsOf: log, encoding: .utf8))?.split(separator: "\n").last ?? ""
                throw CastError("Could not open the torrent. \(reason)")
            }
            return TorrentSession(videos: videos, process: process, input: input, folder: folder)
        } catch {
            if process.isRunning { process.terminate() }
            try? FileManager.default.removeItem(at: folder)
            throw error
        }
    }

    static func status(of video: URL) async -> Status? {
        guard let (data, _) = try? await URLSession.shared.data(from: video.deletingLastPathComponent().appendingPathComponent("status")) else { return nil }
        return try? JSONDecoder().decode(Status.self, from: data)
    }

    /// Stops the download and deletes what was cached.
    func close() {
        process.terminate()
        process.waitUntilExit()
        try? FileManager.default.removeItem(at: folder)
    }
}
