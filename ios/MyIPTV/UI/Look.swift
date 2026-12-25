import ImageIO
import SwiftUI

/// Farben der Android-App (values/themes.xml) samt der selbst gewählten (tools/farben.py)
@MainActor
final class Theme: ObservableObject {
    static let shared = Theme()
    enum Kind: String, CaseIterable { case selection = "SELECTION", background = "BACKGROUND", frame = "FRAME" }
    nonisolated static let columns = 37
    @Published private(set) var version = 0

    private(set) var selStart = Color.clear, selEnd = Color.clear, sel = Color.clear, selText = Color.clear
    private(set) var page: [Color] = [], menu: [Color] = [], info: [Color] = [], toast: [Color] = []
    private(set) var edgeFocus = Color.clear, edge = Color.clear, edgeSoft = Color.clear

    init() { build() }
    static func pick(_ k: Kind) -> Int { UserDefaults.standard.object(forKey: "look_" + k.rawValue) as? Int ?? -1 }
    func set(_ k: Kind, _ i: Int) { UserDefaults.standard.set(i, forKey: "look_" + k.rawValue); build(); version += 1 }

    private static let rows: [Kind: [Double]] = [.selection: [0.30, 0.24, 0.19, 0.145, 0.105, 0.07, 0.045], .background: [0.11, 0.075, 0.05, 0.032, 0.02, 0.012, 0.006],
                                                 .frame: [0.85, 0.66, 0.48, 0.34, 0.22, 0.13, 0.07]]
    private static func rgb(_ h: Double, _ l: Double, _ s: Double) -> (Double, Double, Double) {
        let m2 = l <= 0.5 ? l * (1 + s) : l + s - l * s, m1 = 2 * l - m2
        func v(_ x: Double) -> Double {
            let t = x - floor(x)
            return t < 1 / 6.0 ? m1 + (m2 - m1) * t * 6 : t < 0.5 ? m2 : t < 2 / 3.0 ? m1 + (m2 - m1) * (2 / 3.0 - t) * 6 : m1
        }
        return (v(h + 1 / 3.0), v(h), v(h - 1 / 3.0))
    }
    /// Farbton auf eine bestimmte Leuchtdichte bringen – so bleibt weiße Schrift lesbar
    static func tone(_ h: Double, _ s: Double, _ target: Double, _ a: Double = 1) -> Color {
        func lin(_ c: Double) -> Double { c <= 0.04045 ? c / 12.92 : pow((c + 0.055) / 1.055, 2.4) }
        var lo = 0.0, hi = 1.0
        for _ in 0..<24 { let m = (lo + hi) / 2, c = rgb(h, m, s); if 0.2126 * lin(c.0) + 0.7152 * lin(c.1) + 0.0722 * lin(c.2) < target { lo = m } else { hi = m } }
        let c = rgb(h, lo, s)
        return Color(.sRGB, red: c.0, green: c.1, blue: c.2, opacity: a)
    }
    static func scale(_ k: Kind) -> [Color] {
        rows[k]!.flatMap { t in (0..<columns).map { c in tone(Double(c) / 36, c == 36 ? 0 : k == .background ? 0.58 : k == .frame ? 0.85 : 0.82, t) } }
    }
    private func build() {
        func cell(_ k: Kind) -> (h: Double, c: Bool, t: Double)? {
            let i = Self.pick(k); guard i >= 0, i < 7 * Self.columns else { return nil }
            return (Double(i % Self.columns) / 36, i % Self.columns != 36, Self.rows[k]![i / Self.columns])
        }
        if let (h, c, t) = cell(.selection) {
            let s = c ? 0.82 : 0, p = Self.rgb(h, 0.8, c ? 0.95 : 0)
            selStart = Self.tone(h, s, t * 1.4, 0.9); selEnd = Self.tone(h, s, t * 0.68, 0.85); sel = Self.tone(h, s, t); selText = Color(.sRGB, red: p.0, green: p.1, blue: p.2)
        } else { selStart = Color(hex: 0x4C9BFF, 0.9); selEnd = Color(hex: 0x2563D9, 0.85); sel = Color(hex: 0x2F80ED); selText = Color(hex: 0x9CC4FF) }
        if let (h, c, t) = cell(.background) {
            let s = c ? 0.58 : 0
            page = [Self.tone(h, s, t * 0.3), Self.tone(h, s, t), Self.tone(h + 0.04, s, t * 1.05)]
            menu = [Self.tone(h, s, t * 1.3, 0.94), Self.tone(h + 0.04, s, t * 0.9, 0.94)]
            info = [Self.tone(h, s, t * 1.6, 0.65), Self.tone(h, s, t * 0.5, 0.65)]; toast = [Self.tone(h, s, t * 1.7, 0.85), Self.tone(h, s, t * 0.45, 0.8)]
        } else {
            page = [Color(hex: 0x0A1228), Color(hex: 0x172654), Color(hex: 0x451C5C)]; menu = [Color(hex: 0x1D2C5E, 0.94), Color(hex: 0x311F52, 0.94)]
            info = [Color(hex: 0x2A3558, 0.65), Color(hex: 0x101A33, 0.65)]; toast = [Color(hex: 0x243A66, 0.85), Color(hex: 0x0E1830, 0.8)]
        }
        if let (h, c, t) = cell(.frame) {
            let s = c ? 0.85 : 0
            edgeFocus = Self.tone(h, s, t); edge = Self.tone(h, s, t, 0.8); edgeSoft = Self.tone(h, s, t, 0.6)
        } else { edgeFocus = .white.opacity(0.95); edge = .white.opacity(0.45); edgeSoft = .white.opacity(0.35) }
    }
}

@MainActor
enum Look {
    static var accent: Color { Theme.shared.sel }
    static let dim = Color(hex: 0x9AA4AF), soft = Color(hex: 0xB8C2D0)
}

// MARK: Maßstab – Querformat rechnet wie der Fernseher mit 960 Punkten Breite

private struct UnitKey: EnvironmentKey { static let defaultValue: CGFloat = 1 }
private struct WideKey: EnvironmentKey { static let defaultValue = false }
extension EnvironmentValues {
    /// Bildpunkte je „dp“ der Android-App
    var u: CGFloat { get { self[UnitKey.self] } set { self[UnitKey.self] = newValue } }
    /// Querformat bzw. iPad: Aufbau wie auf dem Fernseher
    var wide: Bool { get { self[WideKey.self] } set { self[WideKey.self] = newValue } }
}

/// Seite im Farbverlauf der App; misst den Platz und setzt den Maßstab
struct Screen<C: View>: View {
    var minimum: CGFloat = 0.84
    @ViewBuilder var content: () -> C
    @ObservedObject private var theme = Theme.shared
    var body: some View {
        GeometryReader { g in
            let w = g.size.width, wide = w >= 560 && (w > g.size.height || w >= 740)
            content().environment(\.u, wide ? max(minimum, w / 960) : 1).environment(\.wide, wide).frame(width: w, height: g.size.height)
        }
        .background(LinearGradient(colors: theme.page, startPoint: .topLeading, endPoint: .bottomTrailing).ignoresSafeArea())
        .foregroundStyle(.white)
    }
}

private struct ScaledFont: ViewModifier {
    @Environment(\.u) private var u
    let size: CGFloat, weight: Font.Weight
    func body(content: Content) -> some View { content.font(.system(size: size * u, weight: weight)) }
}
private struct GlassBack: ViewModifier {
    @Environment(\.u) private var u
    @ObservedObject private var theme = Theme.shared
    let r: CGFloat
    func body(content: Content) -> some View {
        content.background(LinearGradient(colors: [.white.opacity(0.17), .white.opacity(0.06)], startPoint: .topLeading, endPoint: .bottomTrailing), in: .rect(cornerRadius: r * u))
            .overlay(RoundedRectangle(cornerRadius: r * u).strokeBorder(theme.edgeSoft, lineWidth: u))
    }
}
private struct TileBack: ViewModifier {
    @Environment(\.u) private var u
    @ObservedObject private var theme = Theme.shared
    let on: Bool, r: CGFloat, shine: CGFloat, active: Bool
    func body(content: Content) -> some View {
        content.background {
            let s = RoundedRectangle(cornerRadius: r * u)
            ZStack {
                s.fill(LinearGradient(colors: on ? [theme.selStart, theme.selEnd] : [.white.opacity(0.22), .white.opacity(0.08)], startPoint: .topLeading, endPoint: .bottomTrailing))
                VStack(spacing: 0) {
                    UnevenRoundedRectangle(topLeadingRadius: (r - 2) * u, topTrailingRadius: (r - 2) * u)
                        .fill(LinearGradient(colors: [.white.opacity(on ? 0.25 : 0.18), .clear], startPoint: .top, endPoint: .bottom)).padding([.top, .horizontal], 2 * u)
                    Color.clear.frame(height: shine * u)
                }
                s.strokeBorder(active ? Color(hex: 0x3DDC84) : on ? theme.edgeFocus : theme.edge, lineWidth: (active ? 3 : on ? 2 : 1.5) * u)
            }
        }
    }
}
extension View {
    /// Schriftgröße in „sp“ der Android-App
    func sp(_ s: CGFloat, _ w: Font.Weight = .regular) -> some View { modifier(ScaledFont(size: s, weight: w)) }
    func glass(_ r: CGFloat = 16) -> some View { modifier(GlassBack(r: r)) }
    func tile(on: Bool, r: CGFloat = 18, shine: CGFloat = 54, active: Bool = false) -> some View { modifier(TileBack(on: on, r: r, shine: shine, active: active)) }
}

/// Listeneintrag: gedrückt bzw. gewählt wie im Fokus der Fernbedienung, `soft` = gewählte Kategorie
struct ItemStyle: ButtonStyle {
    var on = false, soft = false
    var r: CGFloat = 10
    @Environment(\.u) private var u
    @ObservedObject private var theme = Theme.shared
    func makeBody(configuration c: Configuration) -> some View {
        let f = on || c.isPressed
        c.label.contentShape(.rect)
            .background(LinearGradient(colors: f ? [theme.selStart, theme.selEnd] : soft ? [.white.opacity(0.25), .white.opacity(0.12)] : [.clear], startPoint: .topLeading, endPoint: .bottomTrailing), in: .rect(cornerRadius: r * u))
            .overlay(RoundedRectangle(cornerRadius: r * u).strokeBorder(f ? theme.edgeFocus : soft ? theme.edge : .clear, lineWidth: (f ? 1.5 : 1) * u))
    }
}
/// Knopf im Glas-Design (`button_bg`)
struct GlassButton: ButtonStyle {
    var on = false
    @Environment(\.u) private var u
    @Environment(\.isEnabled) private var enabled
    @ObservedObject private var theme = Theme.shared
    func makeBody(configuration c: Configuration) -> some View {
        let f = on || c.isPressed
        c.label.sp(14).lineLimit(1).padding(.horizontal, 13 * u).padding(.vertical, 8 * u).frame(minHeight: 36).contentShape(.rect)
            .background(LinearGradient(colors: f ? [theme.selStart, theme.selEnd] : [.white.opacity(0.22), .white.opacity(0.08)], startPoint: .topLeading, endPoint: .bottomTrailing), in: .rect(cornerRadius: 10 * u))
            .overlay(RoundedRectangle(cornerRadius: 10 * u).strokeBorder(f ? theme.edgeFocus : theme.edge, lineWidth: u))
            .opacity(enabled ? 1 : 0.55)
    }
}

struct Icon: View {
    let name: String
    var size: CGFloat = 22
    @Environment(\.u) private var u
    init(_ n: String, _ s: CGFloat = 22) { name = n; size = s }
    var body: some View { Image(name).resizable().scaledToFit().frame(width: size * u, height: size * u).accessibilityHidden(true) }
}

/// Kopfzeile wie auf dem Fernseher, dazu der Pfeil zurück (es gibt keine Zurück-Taste)
/// Höhe der Knöpfe in Kopf- und Suchzeile: auf dem iPhone kleiner, dort zählt der Platz
enum Touch {
    static let phone = UIDevice.current.userInterfaceIdiom == .phone
    static func side(_ u: CGFloat) -> CGFloat { phone ? max(32, 34 * u) : max(38, 36 * u) }
}

struct PageHead<T: View>: View {
    let title: String
    var detail = ""
    @ViewBuilder var trailing: () -> T
    @Environment(\.u) private var u
    @Environment(\.wide) private var wide
    var body: some View {
        HStack(spacing: 6 * u) {
            BackButton()
            (Text(title).font(.system(size: (wide ? 22 : 18) * u, weight: .bold)) + Text(detail.isEmpty ? "" : "     " + detail).font(.system(size: 16 * u)).foregroundColor(Look.soft)).lineLimit(1)
            Spacer(minLength: 8)
            trailing()
        }
        .frame(minHeight: 34 * u)
    }
}
struct BackButton: View {
    @Environment(\.dismiss) private var dismiss
    var body: some View {
        Button { dismiss() } label: { Icon("ic_m_more", Touch.phone ? 22 : 26).rotationEffect(.degrees(180)).frame(width: Touch.phone ? 32 : 40, height: Touch.phone ? 34 : 36).contentShape(.rect) }.accessibilityLabel("Zurück")
    }
}
extension PageHead where T == EmptyView { init(title: String, detail: String = "") { self.init(title: title, detail: detail) { EmptyView() } } }

/// Aufnahme-Punkte: rot = läuft, gelb = geplant
struct RecDots: View {
    let state: RecBoard.Dots
    var size: CGFloat = 8
    @Environment(\.u) private var u
    var body: some View {
        HStack(spacing: 3 * u) {
            if state.contains(.planned) { Circle().fill(Color(hex: 0xFFD54F)).frame(width: size * u, height: size * u) }
            if state.contains(.running) { Circle().fill(Color(hex: 0xFF3B30)).frame(width: size * u, height: size * u) }
        }
        .accessibilityElement().accessibilityLabel(state.contains(.running) ? "Aufnahme läuft" : state.isEmpty ? "" : "Aufnahme geplant").accessibilityHidden(state.isEmpty)
    }
}

/// Wischen vom linken Rand geht auch ohne Navigationsleiste zurück
extension UINavigationController: @retroactive UIGestureRecognizerDelegate {
    open override func viewDidLoad() { super.viewDidLoad(); interactivePopGestureRecognizer?.delegate = self }
    public func gestureRecognizerShouldBegin(_ g: UIGestureRecognizer) -> Bool { viewControllers.count > 1 }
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

/// Bild aus dem Netz; `overlay` liegt genau auf der Bildfläche
struct RemoteImage<O: View>: View {
    let url: String
    var size: CGFloat = 480
    var fill = false
    var symbol = "photo"
    @ViewBuilder var overlay: (CGFloat) -> O
    @State private var image: UIImage?
    var body: some View {
        ZStack {
            if let image {
                Image(uiImage: image).resizable().aspectRatio(contentMode: fill ? .fill : .fit).overlay { overlay(0) }.transition(.opacity)
            } else {
                RoundedRectangle(cornerRadius: 4).fill(.white.opacity(symbol.isEmpty ? 0 : 0.06)).aspectRatio(symbol == "tv" || symbol.isEmpty ? 1.5 : 2 / 3, contentMode: .fit)
                    .overlay { if !symbol.isEmpty { Image(systemName: symbol).foregroundStyle(.white.opacity(0.3)) } }.overlay { overlay(0) }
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
extension RemoteImage where O == EmptyView {
    init(url: String, size: CGFloat = 480, fill: Bool = false, symbol: String = "photo") { self.init(url: url, size: size, fill: fill, symbol: symbol) { _ in EmptyView() } }
}

/// Plakat-Kachel wie `item_poster`
struct Poster: View {
    let item: StreamItem
    var lines = 2
    @ObservedObject private var store = Store.shared
    @Environment(\.u) private var u
    var body: some View {
        VStack(alignment: .leading, spacing: 4 * u) {
            RemoteImage(url: item.icon, symbol: item.kind.symbol) { w in
                ZStack {
                    VStack {
                        HStack(alignment: .top) {
                            if store.isFavorite(item) { Text("★").sp(18).foregroundStyle(Color(hex: 0xFFD54F)).shadow(radius: 2) }
                            Spacer(minLength: 0)
                            if let r = item.ratingText { Text("★ \(r)").sp(11, .bold).foregroundStyle(Color(hex: 0xFFD54F)).padding(.horizontal, 5 * u).padding(.vertical, u).background(.black.opacity(0.7)) }
                        }
                        Spacer(minLength: 0)
                        HStack {
                            if store.isWatched(item) { Text("✓ Gesehen").sp(11, .bold).padding(.horizontal, 6 * u).padding(.vertical, u).background(Color(hex: 0x12A594, 0.8)) }
                            Spacer(minLength: 0)
                        }
                    }
                    .padding(4 * u)
                    if let p = store.progress(item), p.dur > 0 { VStack { Spacer(); Bar(value: Double(p.pos) / Double(p.dur), height: 4) } }
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            Text(item.displayName).sp(13).lineLimit(lines, reservesSpace: true).multilineTextAlignment(.leading).frame(maxWidth: .infinity, alignment: .leading)
        }
    }
}

struct Bar: View {
    let value: Double
    var height: CGFloat = 4
    @Environment(\.u) private var u
    var body: some View {
        GeometryReader { g in
            ZStack(alignment: .leading) { Color.black.opacity(0.5); Look.accent.frame(width: g.size.width * min(1, max(0, value))) }
        }.frame(height: height * u)
    }
}

/// Startet die Wiedergabe – vorher wird nachgesehen, ob ein anderes Gerät über denselben Zugang aufnimmt.
@MainActor
final class Launcher: ObservableObject {
    static let shared = Launcher()
    @Published var request: PlayRequest?
    @Published var conflict: (text: String, request: PlayRequest, entry: RecShare.Entry?)?
    @Published private(set) var checking = false
    /// hochzählen schließt den Player (Probelauf)
    @Published var quit = 0

    func play(_ queue: [StreamItem], _ index: Int, fromStart: Bool = false) {
        guard queue.indices.contains(index), !checking else { return }
        let r = PlayRequest(queue: queue, index: index, fromStart: fromStart)
        guard !queue[index].url.hasPrefix("file:"), let p = Store.shared.active, let acct = RecShare.account(p) else { request = r; return }
        checking = true
        Task {
            defer { checking = false }
            if await RecShare.shared.refresh(maxAge: 20) {
                if let e = await RecShare.shared.running(acct) {
                    conflict = ("„\(e.device)“ nimmt gerade „\(e.title)“ auf (bis \(e.end.clock)). Der Zugang erlaubt nur eine Verbindung.", r, e)
                    return
                }
            } else if Date().timeIntervalSince(PlayerModel.lastClosed) > 60, Downloads.shared.list.allSatisfy({ $0.state != .running }),
                      let c = await Store.shared.source?.connections(), c.active >= c.max {
                conflict = ("Der Zugang wird laut Anbieter gerade auf einem anderen Gerät genutzt. Schauen auf diesem Gerät beendet dort die Wiedergabe oder eine Aufnahme.", r, nil)
                return
            }
            request = r
        }
    }

    /// erst die Aufnahme beenden lassen, dann spielen
    func takeOver(_ e: RecShare.Entry, _ r: PlayRequest) {
        checking = true
        if !e.pending { RecBoard.shared.say("Warte, bis „\(e.device)“ die Aufnahme beendet hat …") }
        Task {
            defer { checking = false }
            if let why = await RecShare.shared.release(e) { RecBoard.shared.say(why) } else { try? await Task.sleep(for: .seconds(1)); request = r }
        }
    }
}

/// Meldung im Glas-Look am unteren Bildrand
struct NoteBar: View {
    @ObservedObject private var board = RecBoard.shared
    @ObservedObject private var theme = Theme.shared
    var body: some View {
        VStack { Spacer()
            if let t = board.note {
                Text(t).font(.system(size: 15)).foregroundStyle(.white).multilineTextAlignment(.center).padding(.horizontal, 22).padding(.vertical, 12)
                    .background(LinearGradient(colors: theme.toast, startPoint: .topLeading, endPoint: .bottomTrailing), in: .rect(cornerRadius: 18))
                    .overlay(RoundedRectangle(cornerRadius: 18).strokeBorder(theme.edge)).frame(maxWidth: 560).transition(.opacity)
            }
        }
        .padding(24).animation(.easeInOut(duration: 0.25), value: board.note).allowsHitTesting(false)
    }
}

/// Aufnahme-Punkte eines Menüs zu einer Sendung – wie „OK lang“ in der Programmübersicht
struct RecordMenu: View {
    let item: StreamItem
    let ids: [String]
    let entry: EpgEntry
    var alts: () -> [RecShare.Alt] = { [] }
    @ObservedObject private var board = RecBoard.shared
    var body: some View {
        if let f = board.entries(ids, entry).first { RecordActions(entry: f) }
        else if board.canRecord, entry.end > Date() {
            ForEach(board.recorders, id: \.self) { t in
                Button(entry.isNow ? "Jetzt auf „\(t.name)“ aufnehmen (bis \(entry.end.clock))" : "Auf „\(t.name)“ aufnehmen", systemImage: "record.circle") {
                    let a = alts()
                    Task { _ = await board.order(t, item, entry, alts: a) }
                }
            }
            if board.recorders.isEmpty { Button("Aufnehmen …", systemImage: "record.circle") {
                let a = alts()
                Task { if let t = await board.findRecorder() { _ = await board.order(t, item, entry, alts: a) } }
            } }
        }
    }
}
struct RecordActions: View {
    let entry: RecShare.Entry
    var body: some View {
        if entry.running {
            Menu("Aufnahme läuft auf „\(entry.device)“ (bis \(entry.end.clock))") { Button("Jetzt beenden", systemImage: "stop.circle", role: .destructive) { RecBoard.shared.stop(entry) } }
        } else if entry.pending { Button("Auftrag an „\(entry.device)“ zurückziehen", systemImage: "arrow.uturn.backward") { RecBoard.shared.cancel(entry) } }
        else { Button("Geplante Aufnahme auf „\(entry.device)“ löschen", systemImage: "trash", role: .destructive) { RecBoard.shared.cancel(entry) } }
    }
}

struct PlayerHost: ViewModifier {
    @ObservedObject private var l = Launcher.shared
    func body(content: Content) -> some View {
        content
            .fullScreenCover(item: $l.request) { PlayerView($0) }
            .alert("Zugang belegt", isPresented: Binding(get: { l.conflict != nil }, set: { if !$0 { l.conflict = nil } })) {
                Button("Abbrechen", role: .cancel) {}
                Button(l.conflict?.entry.map { $0.pending ? "Auftrag zurückziehen und schauen" : "Aufnahme beenden und schauen" } ?? "Trotzdem schauen", role: .destructive) {
                    guard let r = l.conflict?.request else { return }
                    if let e = l.conflict?.entry { l.takeOver(e, r); return }
                    // erst nach dem Schließen der Nachfrage öffnen
                    Task { try? await Task.sleep(for: .seconds(0.4)); l.request = r }
                }
            } message: { Text(l.conflict?.text ?? "") }
    }
}
