import SwiftUI
import UniformTypeIdentifiers

@main
enum Main {
    static func main() async {
        if CommandLine.arguments.contains("--self-check") {
            await selfCheck()
        } else {
            AirCastifyApp.main()
        }
    }
}

struct AirCastifyApp: App {
    @StateObject private var caster = Caster()

    var body: some Scene {
        Window("AirCastify", id: "main") {
            PlayerView()
                .environmentObject(caster)
                .tint(.teal)
                .frame(minWidth: 480, minHeight: 560)
                .onReceive(NotificationCenter.default.publisher(for: NSApplication.willTerminateNotification)) { _ in caster.quit() }
        }
        .windowStyle(.hiddenTitleBar)
        .defaultSize(width: 560, height: 680)
    }
}

/// Shows an open panel and returns the chosen files.
@MainActor
func chooseFiles(_ extensions: [String], also types: [UTType] = [], multiple: Bool = true) -> [URL] {
    let panel = NSOpenPanel()
    panel.allowedContentTypes = types + extensions.compactMap { UTType(filenameExtension: $0) }
    panel.allowsMultipleSelection = multiple
    return panel.runModal() == .OK ? panel.urls : []
}

struct PlayerView: View {
    @EnvironmentObject private var caster: Caster
    @State private var pasting = false
    @State private var link = ""
    @State private var showingOptions = false

    var body: some View {
        VStack(spacing: 0) {
            Poster()
            Timeline().zIndex(1)  // its hover picture overlaps the poster
            controls
            notices
            Divider()
            playlist
        }
        .ignoresSafeArea(edges: .top)
        .dropDestination(for: URL.self) { urls, _ in
            caster.add(urls)
            return true
        }
        .onOpenURL { caster.add([$0]) }
        .task { await caster.search() }
        .alert("Paste Torrent Link", isPresented: $pasting) {
            TextField("magnet:?xt=…", text: $link)
            Button("Add") {
                caster.addLink(link)
                link = ""
            }
            Button("Cancel", role: .cancel) { link = "" }
        } message: {
            Text("Paste a magnet link or the web address of a .torrent file. Other people in the torrent can see your IP address.")
        }
        .alert("Something went wrong", isPresented: Binding(get: { caster.error != nil }, set: { if !$0 { caster.error = nil } })) {
            Button("OK") {}
        } message: { Text(caster.error ?? "") }
    }

    private var controls: some View {
        ZStack {
            HStack(spacing: 20) {
                Button("Back 10 seconds", systemImage: "gobackward.10") { caster.seek(to: caster.position - 10) }
                    .disabled(caster.media == nil)
                Button(action: caster.playPause) {
                    Label(caster.casting && !caster.paused ? "Pause" : "Play on TV", systemImage: caster.casting && !caster.paused ? "pause.circle.fill" : "play.circle.fill")
                        .font(.system(size: 44))
                        .foregroundStyle(.tint)
                }
                .keyboardShortcut(.space, modifiers: [])
                .disabled(!caster.casting && !caster.canCast)
                Button("Forward 30 seconds", systemImage: "goforward.30") { caster.seek(to: caster.position + 30) }
                    .disabled(caster.media == nil)
            }
            HStack(spacing: 16) {
                televisionMenu
                Spacer()
                Button("Stop", systemImage: "stop.fill") { caster.stop() }.disabled(!caster.casting)
                Button("Next", systemImage: "forward.end.fill") { caster.next.map(caster.play) }.disabled(caster.next == nil || caster.preparing)
                Button("Sound and Subtitles", systemImage: "slider.horizontal.3") { showingOptions = true }
                    .disabled(caster.media == nil)
                    .popover(isPresented: $showingOptions, arrowEdge: .bottom) { OptionsView().environmentObject(caster) }
            }
        }
        .labelStyle(.iconOnly)
        .buttonStyle(.borderless)
        .font(.title2)
        .padding(.horizontal, 18)
        .padding(.bottom, 12)
    }

    private var televisionMenu: some View {
        Menu {
            Picker("TV", selection: $caster.television) {
                ForEach(caster.televisions) { Text($0.name).tag(Optional($0)) }
            }
            .pickerStyle(.inline)
            Button("Search Again") { Task { await caster.search() } }.disabled(caster.searching)
        } label: {
            Label(caster.television?.name ?? (caster.searching ? "Searching…" : "No TV"), systemImage: "tv")
                .labelStyle(.titleAndIcon)
        }
        .menuStyle(.borderlessButton)
        .font(.callout)
        .frame(maxWidth: 140, alignment: .leading)
        .disabled(caster.casting || caster.preparing)
    }

    @ViewBuilder private var notices: some View {
        if caster.networkBlocked {
            notice("Waiting for network access. Allow AirCastify under Local Network, and check your Wi-Fi.", icon: "wifi.exclamationmark", button: "Open Settings") {
                NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:com.apple.settings.PrivacySecurity.extension?Privacy_LocalNetwork")!)
            }
        }
        if caster.openingTorrents > 0 {
            notice("Getting the torrent's file list…", button: "Cancel", action: caster.cancelTorrents)
        }
        if caster.preparing {
            notice("Getting your video ready. The picture stays in original quality.", button: "Cancel", action: caster.stop)
        }
        if caster.hasNewOptions {
            notice("Your sound and subtitle changes aren't on the TV yet.", icon: "slider.horizontal.3", button: "Apply", action: caster.cast)
        }
    }

    private func notice(_ text: String, icon: String? = nil, button: String, action: @escaping () -> Void) -> some View {
        HStack {
            if let icon { Image(systemName: icon) } else { ProgressView().controlSize(.small) }
            Text(text).font(.callout)
            Spacer()
            Button(button, action: action)
        }
        .padding(.horizontal, 18)
        .padding(.vertical, 8)
        .background(.tint.opacity(0.15))
    }

    private var playlist: some View {
        VStack(spacing: 0) {
            HStack {
                Text("Up Next").font(.headline)
                Spacer()
                Menu("Add", systemImage: "plus") {
                    Button("Videos…", systemImage: "film") { caster.add(chooseFiles(["mkv", "webm", "avi", "ts"], also: [.movie])) }
                        .keyboardShortcut("o")
                    Divider()
                    Button("Torrent File…", systemImage: "doc.badge.arrow.up") { caster.add(chooseFiles(["torrent"])) }
                    Button("Paste Torrent Link…", systemImage: "link") { pasting = true }
                }
                .fixedSize()
            }
            .padding(.horizontal, 18)
            .padding(.vertical, 10)
            List(caster.queue) { item in
                HStack {
                    Image(systemName: item == caster.selected ? (caster.casting ? "play.tv.fill" : "film.fill") : "film")
                        .foregroundStyle(item == caster.selected ? AnyShapeStyle(.tint) : AnyShapeStyle(.secondary))
                    Text(item.name).lineLimit(1).truncationMode(.middle).fontWeight(item == caster.selected ? .semibold : .regular)
                    Spacer()
                    if item.isTorrent { Image(systemName: "arrow.down.circle").foregroundStyle(.secondary).help("Streams from a torrent") }
                    Button("Remove \(item.name)", systemImage: "xmark") { caster.remove(item) }
                        .labelStyle(.iconOnly)
                        .buttonStyle(.borderless)
                }
                .contentShape(Rectangle())
                .onTapGesture(count: 2) { caster.play(item) }
                .onTapGesture { if !caster.casting && !caster.preparing { caster.select(item) } }
                .accessibilityAction { caster.play(item) }
                .help(item.name)
            }
            .scrollContentBackground(.hidden)
            .overlay {
                if caster.queue.isEmpty { Text("Drop videos or .torrent files here").foregroundStyle(.secondary) }
            }
        }
    }
}

/// Wide picture from the video with its title and status on top.
struct Poster: View {
    @EnvironmentObject private var caster: Caster
    @State private var image: NSImage?
    @State private var torrent: TorrentSession.Status?

    var body: some View {
        Color.clear
            .frame(height: 250)
            .overlay {
                if let image {
                    Image(nsImage: image).resizable().scaledToFill()
                } else {
                    LinearGradient(colors: [Color(red: 0.03, green: 0.2, blue: 0.3), Color(red: 0.05, green: 0.45, blue: 0.5)], startPoint: .topLeading, endPoint: .bottomTrailing)
                    Image(nsImage: NSApp.applicationIconImage).resizable().frame(width: 96, height: 96)
                }
            }
            .overlay { LinearGradient(colors: [.clear, .black.opacity(0.75)], startPoint: .center, endPoint: .bottom) }
            .overlay(alignment: .bottomLeading) {
                VStack(alignment: .leading, spacing: 3) {
                    Text(caster.selected?.name ?? "AirCastify").font(.title3.bold()).lineLimit(1).truncationMode(.middle)
                    Text(status).font(.callout).opacity(0.85)
                }
                .foregroundStyle(.white)
                .padding(18)
            }
            .clipped()
            .accessibilityElement(children: .combine)
            .task(id: "\(caster.selected?.id.absoluteString ?? "") \(caster.media == nil) \(caster.scrubbing) \(Int(caster.position / 20))") {
                if caster.scrubbing { return }
                if caster.media == nil { image = nil }
                // Openings are often black, so show a frame from further in until playback starts
                let moment = caster.position > 0 ? caster.position : caster.duration * 0.1
                if let new = await caster.frame(at: moment) { image = new }
            }
            .task(id: caster.selected) {
                torrent = nil
                guard let item = caster.selected, item.isTorrent else { return }
                while !Task.isCancelled {
                    torrent = await TorrentSession.status(of: item.url)
                    try? await Task.sleep(for: .seconds(2))
                }
            }
    }

    private var status: String {
        guard let item = caster.selected else {
            return caster.television.map { "Ready to play on \($0.name)" } ?? (caster.searching ? "Looking for your TV…" : "No TV found")
        }
        var parts = [String]()
        if caster.casting { parts.append(caster.paused ? "Paused" : "Playing on \(caster.television?.name ?? "TV")") }
        else if caster.media == nil { parts.append("Reading tracks…") }
        else { parts.append("Ready") }
        if item.isTorrent, let torrent, torrent.size > 0 {
            parts.append("\((Double(torrent.done) / Double(torrent.size)).formatted(.percent.precision(.fractionLength(0)))) downloaded")
            parts.append("\(torrent.peers) peers")
        }
        return parts.joined(separator: " · ")
    }
}

/// Seek bar. Pointing at it shows the time and picture at that spot.
struct Timeline: View {
    @EnvironmentObject private var caster: Caster
    @State private var hover: Double?
    @State private var image: NSImage?

    var body: some View {
        HStack(spacing: 10) {
            Text(DLNA.clock(caster.position))
            GeometryReader { space in
                Slider(value: $caster.position, in: 0...max(caster.duration, 1)) { editing in
                    caster.scrubbing = editing
                    if !editing { caster.seek(to: caster.position) }
                }
                .accessibilityLabel("Position")
                .accessibilityValue(DLNA.clock(caster.position))
                .onContinuousHover { phase in
                    if case .active(let point) = phase, caster.duration > 0 {
                        hover = min(max(0, point.x / space.size.width), 1) * caster.duration
                    } else {
                        hover = nil
                    }
                }
                .overlay(alignment: .bottomLeading) {
                    if let hover {
                        preview(hover).offset(x: min(max(0, space.size.width * hover / caster.duration - 90), space.size.width - 180), y: -28)
                    }
                }
            }
            .frame(height: 22)
            Text(DLNA.clock(caster.duration)).foregroundStyle(.secondary)
        }
        .font(.callout.monospacedDigit())
        .disabled(caster.media == nil)
        .padding(.horizontal, 18)
        .padding(.vertical, 10)
        .task(id: hover.map { Int($0 / 10) }) {
            guard let hover else { return image = nil }
            if let new = await caster.frame(at: hover) { image = new }
        }
    }

    private func preview(_ time: Double) -> some View {
        VStack(spacing: 4) {
            if let image { Image(nsImage: image).resizable().scaledToFit().clipShape(RoundedRectangle(cornerRadius: 6)) }
            Text(DLNA.clock(time)).font(.caption.monospacedDigit().bold())
        }
        .padding(6)
        .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 10))
        .shadow(radius: 6)
        .frame(width: 180)
        .fixedSize(horizontal: false, vertical: true)
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }
}

struct OptionsView: View {
    @EnvironmentObject private var caster: Caster

    var body: some View {
        Form {
            if let media = caster.media {
                Section("Sound") {
                    Picker("Language", selection: $caster.options.audio) {
                        if media.audio.isEmpty { Text("No audio").tag(Track?.none) }
                        ForEach(media.audio) { Text($0.label).tag(Optional($0)) }
                    }
                    Picker("Speakers", selection: $caster.options.stereo) {
                        Text("Original").tag(false)
                        Text("Stereo").tag(true)
                    }
                    Picker("Volume", selection: $caster.options.volume) {
                        Text("Normal").tag(1.0)
                        Text("Louder (150%)").tag(1.5)
                        Text("Loudest (200%)").tag(2.0)
                    }
                    delay($caster.options.audioDelay)
                }
                Section("Subtitles") {
                    Picker("Language", selection: $caster.options.subtitles) {
                        Text("Off").tag(SubtitleChoice.none)
                        if case .file(let url) = caster.options.subtitles { Text(url.lastPathComponent).tag(caster.options.subtitles) }
                        ForEach(media.subtitles) { Text($0.label).tag(SubtitleChoice.embedded($0)) }
                    }
                    if caster.options.subtitles != .none { delay($caster.options.subtitleDelay) }
                    Button("Use a Subtitle File…") {
                        if let file = chooseFiles(["srt", "ass", "ssa", "vtt"], multiple: false).first { caster.options.subtitles = .file(file) }
                    }
                }
                Label("The picture is sent in original quality, never converted.", systemImage: "sparkles.tv").foregroundStyle(.secondary)
            }
        }
        .formStyle(.grouped)
        .frame(width: 380, height: 440)
    }

    private func delay(_ value: Binding<Double>) -> some View {
        Stepper("Delay: \(value.wrappedValue, format: .number.precision(.fractionLength(1))) s", value: value, in: -60...60, step: 0.5)
    }
}
