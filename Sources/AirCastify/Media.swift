import Foundation

struct CastError: LocalizedError {
    let errorDescription: String?
    init(_ message: String) { errorDescription = message }
}

struct Track: Identifiable, Hashable {
    let id: Int  // ffmpeg stream index
    let kind: String
    let codec: String
    let language: String
    let title: String

    static func languageName(_ code: String) -> String {
        Locale.current.localizedString(forLanguageCode: code) ?? code
    }

    var isImageSubtitle: Bool {
        ["hdmv_pgs_subtitle", "dvd_subtitle", "dvb_subtitle"].contains(codec)
    }

    var label: String {
        let name = language.isEmpty ? "Track \(id)" : Self.languageName(language)
        return [name, title, codec.uppercased()].filter { !$0.isEmpty }.joined(separator: " · ")
    }

    var matchesSystemLanguage: Bool {
        let system = Locale.current.language.languageCode?.identifier ?? "en"
        return !language.isEmpty && Self.languageName(language) == Self.languageName(system)
    }
}

struct MediaInfo {
    var duration: Double
    var tracks: [Track]
    var audio: [Track] { tracks.filter { $0.kind == "audio" } }
    var subtitles: [Track] { tracks.filter { $0.kind == "subtitle" } }
}

enum SubtitleChoice: Hashable {
    case none
    case embedded(Track)
    case file(URL)
}

struct CastOptions: Equatable {
    var audio: Track?
    var stereo = false
    var volume = 1.0
    var audioDelay = 0.0
    var subtitles = SubtitleChoice.none
    var subtitleDelay = 0.0

    var hasImageSubtitles: Bool {
        if case .embedded(let track) = subtitles { return track.isImageSubtitle }
        return false
    }
}

struct PreparedMedia {
    let video: URL
    let subtitles: URL?
}

enum FFmpeg {
    static func process(_ tool: String, _ arguments: [String]) -> Process {
        let process = Process()
        process.executableURL = Bundle.main.bundleURL.appendingPathComponent("Contents/Helpers/\(tool)")
        process.arguments = arguments
        process.standardInput = FileHandle.nullDevice
        return process
    }

    /// Runs a tool and returns stdout. Cancelling the task terminates the process.
    @discardableResult
    static func run(_ tool: String, _ arguments: [String]) async throws -> Data {
        let process = process(tool, arguments)
        let log = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        FileManager.default.createFile(atPath: log.path, contents: nil)
        defer { try? FileManager.default.removeItem(at: log) }
        // stderr goes to a file so a chatty tool cannot fill a pipe and deadlock
        process.standardError = try FileHandle(forWritingTo: log)
        let output = Pipe()
        process.standardOutput = output
        try Task.checkCancellation()
        try process.run()
        let data = await withTaskCancellationHandler {
            await withCheckedContinuation { done in
                DispatchQueue.global().async {
                    let data = output.fileHandleForReading.readDataToEndOfFile()
                    process.waitUntilExit()
                    done.resume(returning: data)
                }
            }
        } onCancel: {
            process.terminate()
        }
        try Task.checkCancellation()
        guard process.terminationStatus == 0 else {
            let message = (try? String(contentsOf: log, encoding: .utf8)) ?? ""
            throw CastError("\(tool) failed: \(message.suffix(400))")
        }
        return data
    }

    static func probe(_ file: URL) async throws -> MediaInfo {
        struct Output: Decodable {
            struct Stream: Decodable {
                let index: Int
                let codec_type: String?
                let codec_name: String?
                let tags: [String: String]?
            }
            struct Format: Decodable { let duration: String? }
            let streams: [Stream]
            let format: Format
        }
        let data = try await run("ffprobe", ["-v", "error", "-of", "json", "-show_streams", "-show_format", input(file)])
        let output = try JSONDecoder().decode(Output.self, from: data)
        return MediaInfo(
            duration: Double(output.format.duration ?? "") ?? 0,
            tracks: output.streams.map {
                let language = $0.tags?["language"] ?? ""
                return Track(id: $0.index, kind: $0.codec_type ?? "", codec: $0.codec_name ?? "",
                             language: language == "und" ? "" : language, title: $0.tags?["title"] ?? "")
            })
    }

    /// Input, track and codec arguments shared by both ways of casting. Video is never re-encoded.
    private static func trackArguments(_ media: URL, _ options: CastOptions, from start: Double) -> (arguments: [String], subtitleMap: String?) {
        let source = input(media)
        let seek = start > 0 ? ["-ss", String(start)] : []
        var inputs = seek + ["-i", source]
        var count = 1
        // Reading the file a second time lets a delay move one track without the others
        func delayed(_ path: String, by delay: Double) -> Int {
            inputs += seek + ["-itsoffset", String(delay), "-i", path]
            count += 1
            return count - 1
        }

        var output = ["-map", "0:v:0", "-c:v", "copy"]
        if let audio = options.audio {
            let index = options.audioDelay == 0 ? 0 : delayed(source, by: options.audioDelay)
            output += ["-map", "\(index):\(audio.id)", "-disposition:a:0", "default"]
            // Many TVs, Samsung included, cannot decode these
            let unsupported = ["dts", "truehd"].contains(audio.codec)
            if options.stereo {
                output += ["-c:a", "aac", "-ac", "2", "-b:a", "256k"]
            } else {
                output += unsupported || options.volume != 1 ? ["-c:a", "ac3", "-b:a", "640k"] : ["-c:a", "copy"]
            }
            if options.volume != 1 { output += ["-filter:a", "volume=\(options.volume)"] }
        }
        var subtitleMap: String?
        switch options.subtitles {
        case .none: break
        case .embedded(let track):
            subtitleMap = "\(options.subtitleDelay == 0 ? 0 : delayed(source, by: options.subtitleDelay)):\(track.id)"
        case .file(let url):
            subtitleMap = "\(delayed(url.path, by: options.subtitleDelay)):0"
        }
        if let subtitleMap {
            output += ["-map", subtitleMap, "-c:s", options.hasImageSubtitles ? "copy" : "srt", "-disposition:s:0", "default"]
        }
        return (["-v", "error", "-nostdin", "-y"] + inputs + output, subtitleMap)
    }

    /// Writes an MKV holding only the chosen tracks, so the TV has nothing else to pick and can seek freely.
    static func prepare(_ file: URL, _ options: CastOptions, in folder: URL) async throws -> PreparedMedia {
        try checkSpace(for: Int64(try file.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0), in: folder)
        let video = folder.appendingPathComponent("video.mkv")
        let srt = folder.appendingPathComponent("subtitles.srt")
        var (arguments, subtitleMap) = trackArguments(file, options, from: 0)
        arguments.append(video.path)
        let separate = subtitleMap != nil && !options.hasImageSubtitles
        if let subtitleMap, separate { arguments += ["-map", subtitleMap, "-c:s", "srt", srt.path] }
        try await run("ffmpeg", arguments)
        return PreparedMedia(video: video, subtitles: separate ? srt : nil)
    }

    /// Arguments that write the same MKV to stdout as it is read, for videos still downloading.
    static func liveArguments(_ media: URL, _ options: CastOptions, from start: Double) -> [String] {
        trackArguments(media, options, from: start).arguments + ["-f", "matroska", "pipe:1"]
    }

    static func checkSpace(for size: Int64, in folder: URL) throws {
        let free = try folder.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey])
            .volumeAvailableCapacityForImportantUsage ?? .max
        guard free > size + 500_000_000 else {
            throw CastError("Not enough free disk space. This video needs \(size.formatted(.byteCount(style: .file))) while casting.")
        }
    }

    static func frame(of file: URL, at seconds: Double) async throws -> Data {
        try await run("ffmpeg", ["-v", "error", "-nostdin", "-ss", String(seconds), "-i", input(file), "-map", "0:v:0", "-frames:v", "1",
                                 "-vf", "scale=720:-2", "-c:v", "png", "-f", "image2pipe", "pipe:1"])
    }

    private static func input(_ media: URL) -> String { media.isFileURL ? media.path : media.absoluteString }
}
