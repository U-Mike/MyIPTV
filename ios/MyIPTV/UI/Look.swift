import ImageIO
import SwiftUI

enum Look {
    static let accent = Color(red: 0.30, green: 0.61, blue: 1)
    static let page = LinearGradient(colors: [Color(red: 0.04, green: 0.07, blue: 0.16), Color(red: 0.09, green: 0.15, blue: 0.33), Color(red: 0.27, green: 0.11, blue: 0.36)],
                                     startPoint: .topLeading, endPoint: .bottomTrailing)
}

extension View {
    func glass(_ r: CGFloat = 16) -> some View {
        background(LinearGradient(colors: [.white.opacity(0.17), .white.opacity(0.06)], startPoint: .topLeading, endPoint: .bottomTrailing), in: .rect(cornerRadius: r))
            .overlay(RoundedRectangle(cornerRadius: r).strokeBorder(.white.opacity(0.18)))
    }
    func page() -> some View { background(Look.page.ignoresSafeArea()) }
}

/// Bilder klein im Speicher halten – Listen mit tausenden Plakaten
actor Images {
    static let shared = Images()
    private let memory = NSCache<NSString, UIImage>()
    private var running: [String: Task<UIImage?, Never>] = [:]
    private let session: URLSession = {
        let c = URLSessionConfiguration.default
        c.urlCache = URLCache(memoryCapacity: 8 << 20, diskCapacity: 300 << 20)
        c.requestCachePolicy = .returnCacheDataElseLoad
        c.timeoutIntervalForRequest = 15
        c.httpMaximumConnectionsPerHost = 6
        return URLSession(configuration: c)
    }()
    init() { memory.totalCostLimit = 80 << 20 }

    func load(_ address: String, _ px: CGFloat) async -> UIImage? {
        let key = "\(Int(px))|\(address)"
        if let i = memory.object(forKey: key as NSString) { return i }
        if let t = running[key] { return await t.value }
        guard let u = URL(string: address), u.scheme?.hasPrefix("http") == true else { return nil }
        let t = Task.detached { [session] () -> UIImage? in
            guard let (d, _) = try? await session.data(from: u), let s = CGImageSourceCreateWithData(d as CFData, nil),
                  let i = CGImageSourceCreateThumbnailAtIndex(s, 0, [kCGImageSourceCreateThumbnailFromImageAlways: true,
                      kCGImageSourceCreateThumbnailWithTransform: true, kCGImageSourceThumbnailMaxPixelSize: px] as CFDictionary) else { return nil }
            return UIImage(cgImage: i)
        }
        running[key] = t
        let i = await t.value
        running[key] = nil
        if let i { memory.setObject(i, forKey: key as NSString, cost: Int(i.size.width * i.size.height * 4)) }
        return i
    }
}

struct RemoteImage: View {
    let url: String
    var size: CGFloat = 480
    var fill = false
    var symbol = "photo"
    @State private var image: UIImage?
    var body: some View {
        ZStack {
            if let image {
                Image(uiImage: image).resizable().aspectRatio(contentMode: fill ? .fill : .fit).transition(.opacity)
            } else {
                Image(systemName: symbol).font(.title2).foregroundStyle(.white.opacity(0.3))
            }
        }
        .task(id: url) {
            image = nil
            let i = await Images.shared.load(url, size)
            if !Task.isCancelled { withAnimation(.easeOut(duration: 0.15)) { image = i } }
        }
        .accessibilityHidden(true)
    }
}

struct Poster: View {
    let item: StreamItem
    @ObservedObject private var store = Store.shared
    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Color.white.opacity(0.07)
                .aspectRatio(2 / 3, contentMode: .fit)
                .overlay { RemoteImage(url: item.icon, fill: true, symbol: item.kind.symbol) }
                .overlay(alignment: .topTrailing) {
                    if let r = item.ratingText { Text("★ \(r)").font(.caption2.bold()).padding(.horizontal, 6).padding(.vertical, 3).background(.black.opacity(0.65), in: .rect(bottomLeadingRadius: 8)) }
                }
                .overlay(alignment: .topLeading) {
                    if store.isWatched(item) { Image(systemName: "checkmark.circle.fill").symbolRenderingMode(.palette).foregroundStyle(.white, .green).padding(6).accessibilityLabel("Gesehen") }
                }
                .overlay(alignment: .bottom) {
                    if let p = store.progress(item), p.dur > 0 { ProgressView(value: min(1, Double(p.pos) / Double(p.dur))).tint(Look.accent).background(.black.opacity(0.5)) }
                }
                .clipShape(.rect(cornerRadius: 10))
            Text(item.displayName).font(.caption).lineLimit(2, reservesSpace: true).multilineTextAlignment(.leading)
        }
        .foregroundStyle(.white)
    }
}

let posterGrid = [GridItem(.adaptive(minimum: 104, maximum: 170), spacing: 14, alignment: .top)]

/// Startet die Wiedergabe – vorher wird nachgesehen, ob ein anderes Gerät über denselben Zugang aufnimmt.
@MainActor
final class Launcher: ObservableObject {
    static let shared = Launcher()
    @Published var request: PlayRequest?
    @Published var conflict: (text: String, request: PlayRequest)?
    @Published private(set) var checking = false

    func play(_ queue: [StreamItem], _ index: Int, fromStart: Bool = false) {
        guard queue.indices.contains(index), !checking else { return }
        let r = PlayRequest(queue: queue, index: index, fromStart: fromStart)
        guard !queue[index].url.hasPrefix("file:"), let p = Store.shared.active, let acct = RecShare.account(p) else { request = r; return }
        checking = true
        Task {
            defer { checking = false }
            if await RecShare.shared.refresh(maxAge: 20) {
                if let e = await RecShare.shared.running(acct) {
                    conflict = ("„\(e.device)“ nimmt gerade „\(e.title)“ auf (bis \(e.end.formatted(date: .omitted, time: .shortened))). Der Zugang erlaubt nur eine Verbindung: Schauen auf diesem Gerät stört die Aufnahme.", r)
                    return
                }
            } else if Date().timeIntervalSince(PlayerModel.lastClosed) > 60, Downloads.shared.list.allSatisfy({ $0.state != .running }),
                      let c = await Store.shared.source?.connections(), c.active >= c.max {
                conflict = ("Der Zugang wird laut Anbieter gerade auf einem anderen Gerät genutzt. Schauen auf diesem Gerät beendet dort die Wiedergabe oder eine Aufnahme.", r)
                return
            }
            request = r
        }
    }
}

struct PlayerHost: ViewModifier {
    @ObservedObject private var l = Launcher.shared
    func body(content: Content) -> some View {
        content
            .fullScreenCover(item: $l.request) { PlayerView($0) }
            .alert("Zugang belegt", isPresented: Binding(get: { l.conflict != nil }, set: { if !$0 { l.conflict = nil } })) {
                Button("Abbrechen", role: .cancel) {}
                Button("Trotzdem schauen", role: .destructive) {
                    guard let r = l.conflict?.request else { return }
                    // erst nach dem Schließen der Nachfrage öffnen
                    Task { try? await Task.sleep(for: .seconds(0.4)); l.request = r }
                }
            } message: { Text(l.conflict?.text ?? "") }
    }
}
