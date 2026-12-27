import Foundation

struct Television: Identifiable, Hashable {
    let id: URL  // description URL
    let name: String
    let control: URL
}

/// macOS refuses local traffic until the user allows it. Being offline looks the same.
struct NetworkBlocked: Error {}

enum DLNA {
    /// A live stream has no byte seeking (OP=00) and is converted on the fly (CI=1).
    static func features(live: Bool) -> String {
        "DLNA.ORG_OP=\(live ? "00" : "01");DLNA.ORG_CI=\(live ? 1 : 0);DLNA.ORG_FLAGS=01700000000000000000000000000000"
    }
    private static let service = "urn:schemas-upnp-org:service:AVTransport:1"
    private static let session: URLSession = {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.timeoutIntervalForRequest = 8
        return URLSession(configuration: configuration)
    }()

    // MARK: Discovery

    static func discover() async throws -> [Television] {
        let locations = try await Task.detached { try search(seconds: 3) }.value
        var found: [Television] = []
        for url in locations {
            if let (data, _) = try? await session.data(from: url), let tv = parseDescription(data, from: url) {
                found.append(tv)
            }
        }
        return found.sorted { $0.name < $1.name }
    }

    private static func search(seconds: Double) throws -> Set<URL> {
        let fd = socket(AF_INET, SOCK_DGRAM, 0)
        guard fd >= 0 else { throw CastError("Could not open a network socket.") }
        defer { close(fd) }
        var wait = timeval(tv_sec: 0, tv_usec: 300_000)
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &wait, socklen_t(MemoryLayout<timeval>.size))
        var target = address("239.255.255.250", port: 1900)
        let query = Array("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n".utf8)
        for _ in 0..<2 {
            let sent = withSockaddr(&target) { sendto(fd, query, query.count, 0, $0, $1) }
            guard sent == query.count else { throw NetworkBlocked() }
        }
        var locations = Set<URL>()
        var buffer = [UInt8](repeating: 0, count: 4096)
        let deadline = Date(timeIntervalSinceNow: seconds)
        while Date() < deadline {
            var sender = sockaddr_in()
            var length = socklen_t(MemoryLayout<sockaddr_in>.size)
            let count = withUnsafeMutablePointer(to: &sender) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { recvfrom(fd, &buffer, buffer.count, 0, $0, &length) }
            }
            guard count > 0 else { continue }
            let reply = String(decoding: buffer[..<count], as: UTF8.self)
            // Only trust a device that describes itself, not one pointing at another host
            if let url = location(in: reply), url.host == String(cString: inet_ntoa(sender.sin_addr)) {
                locations.insert(url)
            }
        }
        return locations
    }

    static func location(in reply: String) -> URL? {
        reply.components(separatedBy: "\r\n")
            .first { $0.lowercased().hasPrefix("location:") }
            .flatMap { URL(string: $0.dropFirst(9).trimmingCharacters(in: .whitespaces)) }
    }

    static func parseDescription(_ data: Data, from url: URL) -> Television? {
        guard let xml = try? XMLDocument(data: data, options: .nodeLoadExternalEntitiesNever),
              let path = text(xml, "//*[local-name()='service'][*[local-name()='serviceType']='\(service)']/*[local-name()='controlURL']"),
              let control = URL(string: path, relativeTo: url)?.absoluteURL, control.host == url.host else { return nil }
        return Television(id: url, name: text(xml, "//*[local-name()='friendlyName']") ?? url.host ?? "TV", control: control)
    }

    private static func text(_ xml: XMLDocument, _ path: String) -> String? {
        (try? xml.nodes(forXPath: path))?.first?.stringValue
    }

    // MARK: Control

    static func load(_ video: URL, subtitles: URL?, title: String, live: Bool, on tv: Television) async throws {
        try await call("SetAVTransportURI", "<CurrentURI>\(escape(video.absoluteString))</CurrentURI><CurrentURIMetaData>\(escape(metadata(video, subtitles, title, live: live)))</CurrentURIMetaData>", on: tv)
        try await play(tv)
    }

    static func play(_ tv: Television) async throws { try await call("Play", "<Speed>1</Speed>", on: tv) }
    static func pause(_ tv: Television) async throws { try await call("Pause", on: tv) }
    static func stop(_ tv: Television) async throws { try await call("Stop", on: tv) }
    static func seek(_ tv: Television, to seconds: Double) async throws {
        try await call("Seek", "<Unit>REL_TIME</Unit><Target>\(clock(seconds))</Target>", on: tv)
    }

    static func status(_ tv: Television) async throws -> (state: String, position: Double) {
        let info = try await call("GetTransportInfo", on: tv)
        let position = try await call("GetPositionInfo", on: tv)
        return (text(info, "//CurrentTransportState") ?? "", seconds(text(position, "//RelTime") ?? "") ?? 0)
    }

    @discardableResult
    private static func call(_ action: String, _ arguments: String = "", on tv: Television) async throws -> XMLDocument {
        var request = URLRequest(url: tv.control)
        request.httpMethod = "POST"
        request.setValue("text/xml; charset=\"utf-8\"", forHTTPHeaderField: "Content-Type")
        request.setValue("\"\(service)#\(action)\"", forHTTPHeaderField: "SOAPACTION")
        request.httpBody = Data("""
            <?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:\(action) xmlns:u="\(service)"><InstanceID>0</InstanceID>\(arguments)</u:\(action)></s:Body></s:Envelope>
            """.utf8)
        let (data, response) = try await session.data(for: request)
        let xml = try? XMLDocument(data: data, options: .nodeLoadExternalEntitiesNever)
        guard (response as? HTTPURLResponse)?.statusCode == 200, let xml else {
            let reason = xml.flatMap { text($0, "//*[local-name()='errorDescription']") } ?? "no reason given"
            throw CastError("The TV refused “\(action)”: \(reason)")
        }
        return xml
    }

    static func metadata(_ video: URL, _ subtitles: URL?, _ title: String, live: Bool) -> String {
        let captions = subtitles.map { "<sec:CaptionInfoEx sec:type=\"srt\">\(escape($0.absoluteString))</sec:CaptionInfoEx>" } ?? ""
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" xmlns:sec=\"http://www.sec.co.kr/\"><item id=\"1\" parentID=\"0\" restricted=\"1\"><dc:title>\(escape(title))</dc:title><upnp:class>object.item.videoItem.movie</upnp:class><res protocolInfo=\"http-get:*:video/x-matroska:\(features(live: live))\">\(escape(video.absoluteString))</res>\(captions)</item></DIDL-Lite>"
    }

    static func escape(_ text: String) -> String {
        [("&", "&amp;"), ("<", "&lt;"), (">", "&gt;"), ("\"", "&quot;")]
            .reduce(text) { $0.replacingOccurrences(of: $1.0, with: $1.1) }
    }

    static func clock(_ seconds: Double) -> String {
        let total = Int(max(0, seconds))
        return String(format: "%02d:%02d:%02d", total / 3600, total / 60 % 60, total % 60)
    }

    static func seconds(_ clock: String) -> Double? {
        let parts = clock.split(separator: ":").map { Double($0) }
        guard parts.count == 3, !parts.contains(nil) else { return nil }
        return parts.reduce(0) { $0 * 60 + $1! }
    }

    // MARK: Sockets

    /// This Mac's address as seen from the TV, which matters when a VPN or several networks are active.
    static func localAddress(towards tv: Television) throws -> String {
        let fd = socket(AF_INET, SOCK_DGRAM, 0)
        defer { close(fd) }
        var target = address(tv.control.host ?? "", port: 9)
        var local = sockaddr_in()
        var length = socklen_t(MemoryLayout<sockaddr_in>.size)
        guard withSockaddr(&target, { connect(fd, $0, $1) }) == 0,
              withUnsafeMutablePointer(to: &local, {
                  $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { getsockname(fd, $0, &length) }
              }) == 0 else { throw CastError("This Mac has no network route to the TV.") }
        return String(cString: inet_ntoa(local.sin_addr))
    }

    private static func address(_ ip: String, port: UInt16) -> sockaddr_in {
        var result = sockaddr_in()
        result.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        result.sin_family = sa_family_t(AF_INET)
        result.sin_port = port.bigEndian
        result.sin_addr.s_addr = inet_addr(ip)
        return result
    }

    private static func withSockaddr<T>(_ value: inout sockaddr_in, _ body: (UnsafePointer<sockaddr>, socklen_t) -> T) -> T {
        withUnsafePointer(to: &value) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { body($0, socklen_t(MemoryLayout<sockaddr_in>.size)) }
        }
    }
}
