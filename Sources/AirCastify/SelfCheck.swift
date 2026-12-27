import Foundation

/// Run with: AirCastify.app/Contents/MacOS/AirCastify --self-check
func selfCheck() async {
    func check(_ passed: Bool, _ name: String) {
        print(passed ? "ok    \(name)" : "FAIL  \(name)")
        if !passed { exit(1) }
    }
    check(MediaServer.parseRange("bytes=0-", size: 10) == 0..<10, "open range")
    check(MediaServer.parseRange("bytes=2-4", size: 10) == 2..<5, "closed range")
    check(MediaServer.parseRange("bytes=5-99", size: 10) == 5..<10, "range past the end")
    check(MediaServer.parseRange("bytes=-3", size: 10) == 7..<10, "suffix range")
    check(["bytes=10-", "bytes=4-2", "bytes=x-", "bytes=-0", "lines=1-2"].allSatisfy { MediaServer.parseRange($0, size: 10) == nil }, "bad ranges")
    check(DLNA.clock(1200) == "00:20:00" && DLNA.seconds("0:20:00.500") == 1200.5 && DLNA.seconds("NOT_IMPLEMENTED") == nil, "clock")
    check(DLNA.location(in: "HTTP/1.1 200 OK\r\nLocation: http://10.0.0.2:9197/dmr\r\n\r\n")?.port == 9197, "discovery reply")

    func description(_ control: String) -> Data {
        Data("<root xmlns=\"urn:schemas-upnp-org:device-1-0\"><device><friendlyName>Den</friendlyName><serviceList><service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType><controlURL>\(control)</controlURL></service></serviceList></device></root>".utf8)
    }
    let origin = URL(string: "http://10.0.0.2:9197/dmr")!
    let tv = DLNA.parseDescription(description("/control"), from: origin)
    check(tv?.name == "Den" && tv?.control.absoluteString == "http://10.0.0.2:9197/control", "TV description")
    check(DLNA.parseDescription(description("http://evil.example/x"), from: origin) == nil, "control URL on another host is rejected")
    check((try? XMLDocument(xmlString: DLNA.metadata(origin, origin, "Salt & \"<Pepper>\"", live: true))) != nil, "metadata is valid XML")

    let folder = FileManager.default.temporaryDirectory.appendingPathComponent("AirCastify-check-\(UUID().uuidString)")
    defer { try? FileManager.default.removeItem(at: folder) }
    do {
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let bytes = Data((0..<3_000_000).map { UInt8(truncatingIfNeeded: $0 &* 31) })
        let file = folder.appendingPathComponent("sample.mkv")
        try bytes.write(to: file)
        let server = MediaServer()
        let url = try await server.publish(PreparedMedia(video: file, subtitles: nil), host: "127.0.0.1").video
        let (whole, _) = try await URLSession.shared.data(from: url)
        check(whole == bytes, "server sends the whole file")
        var request = URLRequest(url: url)
        request.setValue("bytes=1500000-1500099", forHTTPHeaderField: "Range")
        let (part, response) = try await URLSession.shared.data(for: request)
        check(part == bytes[1_500_000..<1_500_100] && (response as? HTTPURLResponse)?.statusCode == 206, "server sends a range")
        let (_, missing) = try await URLSession.shared.data(from: URL(string: "/video.mkv", relativeTo: url)!)
        check((missing as? HTTPURLResponse)?.statusCode == 404, "server refuses paths without the token")

        let srt = folder.appendingPathComponent("in.srt")
        try "1\n00:00:00,500 --> 00:00:01,500\nHello\n".write(to: srt, atomically: true, encoding: .utf8)
        let source = folder.appendingPathComponent("source.mkv")
        try await FFmpeg.run("ffmpeg", ["-v", "error", "-y", "-f", "lavfi", "-i", "testsrc=d=3:s=320x240", "-f", "lavfi", "-i", "sine=d=3",
                                        "-f", "lavfi", "-i", "sine=f=880:d=3", "-i", srt.path, "-map", "0", "-map", "1", "-map", "2", "-map", "3",
                                        "-c:v", "mpeg4", "-c:a", "ac3", "-c:s", "srt", "-metadata:s:a:0", "language=ita",
                                        "-metadata:s:a:1", "language=eng", "-metadata:s:s:0", "language=eng", source.path])
        let info = try await FFmpeg.probe(source)
        let english = info.audio.first { $0.language == "eng" }
        check(info.audio.count == 2 && english != nil && info.subtitles.count == 1, "reads tracks")
        var options = CastOptions(audio: english, subtitles: .embedded(info.subtitles[0]), subtitleDelay: 1)
        let output = folder.appendingPathComponent("out")
        try FileManager.default.createDirectory(at: output, withIntermediateDirectories: true)
        let prepared = try await FFmpeg.prepare(source, options, in: output)
        let result = try await FFmpeg.probe(prepared.video)
        check(result.audio.map(\.language) == ["eng"] && result.subtitles.count == 1, "keeps only the chosen tracks")
        let text = try String(contentsOf: prepared.subtitles!, encoding: .utf8)
        check(text.contains("00:00:01,500 --> 00:00:02,500"), "applies the subtitle delay")

        // Same path a torrent takes: ffmpeg reads over HTTP and the TV reads what it writes
        let remote = try await server.publish(PreparedMedia(video: source, subtitles: nil), host: "127.0.0.1").video
        options = CastOptions(audio: english, stereo: true, volume: 1.5, audioDelay: 0.5, subtitles: .embedded(info.subtitles[0]))
        let tvServer = MediaServer()
        let live = try await tvServer.publishLive(FFmpeg.liveArguments(remote, options, from: 0), host: "127.0.0.1")
        let (stream, _) = try await URLSession.shared.data(from: live)
        let saved = folder.appendingPathComponent("live.mkv")
        try stream.write(to: saved)
        let streamed = try await FFmpeg.probe(saved)
        check(streamed.audio.map(\.language) == ["eng"] && streamed.audio[0].codec == "aac" && streamed.subtitles.count == 1, "streams the chosen tracks live")
        let later = try await tvServer.publishLive(FFmpeg.liveArguments(remote, options, from: 2), host: "127.0.0.1")
        let (tail, _) = try await URLSession.shared.data(from: later)
        check(!tail.isEmpty && tail.count < stream.count, "starts a live stream part-way")
        var middle = URLRequest(url: later)
        middle.setValue("bytes=500-", forHTTPHeaderField: "Range")
        let (_, refused) = try await URLSession.shared.data(for: middle)
        check((refused as? HTTPURLResponse)?.statusCode == 416, "live stream refuses byte seeking")
        let still = try await FFmpeg.frame(of: source, at: 1)
        check(still.starts(with: [0x89, 0x50, 0x4E, 0x47]), "makes preview pictures")
    } catch {
        check(false, "unexpected error: \(error)")
    }
}
