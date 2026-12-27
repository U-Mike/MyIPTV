import CoreText
import Network
import SwiftUI

enum Page: Hashable { case browse(Kind), favorites, guide, downloads, detail(StreamItem), weather, help, episodes(StreamItem), login(Profile?) }
extension Profile: Hashable { func hash(into h: inout Hasher) { h.combine(key) } }

/// Startseite nach `activity_home.xml`: Querformat genau wie auf dem Fire TV Stick 4K
struct HomeView: View {
    @ObservedObject private var store = Store.shared
    @ObservedObject private var wx = WeatherService.shared
    @ObservedObject private var rec = RecBoard.shared
    @ObservedObject private var theme = Theme.shared
    @ObservedObject private var player = Launcher.shared
    @State private var path: [Page] = Demo.path
    @State private var menu: MenuPage? = Demo.menu
    @State private var idle = false
    @State private var labels = false
    @State private var avoid: [String: CGRect] = [:]
    @State private var touched = Date()
    @State private var library: Date?
    @State private var syncing = false
    @State private var expiry = ""
    @State private var toast: String?
    @AppStorage("home_tile") private var selected = "live"
    @AppStorage("idle_delay") private var idleDelay = 30
    @AppStorage("idle_level") private var level = 10
    @AppStorage("idle_lines") private var lines = true
    @AppStorage("season") private var season = "auto"
    @AppStorage("snow_text") private var snow = false
    @AppStorage("tiles_off") private var tilesOff = ""
    @AppStorage("music") private var music = "amazon"
    @Environment(\.scenePhase) private var phase

    var body: some View {
        NavigationStack(path: $path) {
            GeometryReader { g in
                // iPad auch hochkant: dieselbe Anordnung wie auf dem Fernseher
                let w = g.size.width, wide = w > g.size.height || w >= 700
                ZStack {
                    if wide { tv.environment(\.u, w / 960).environment(\.wide, true) } else { tall.environment(\.u, min(1.5, w / 400)) }
                    if idle { idleView(g.size.height + g.safeAreaInsets.top + g.safeAreaInsets.bottom, g.safeAreaInsets).environment(\.u, max(w, g.size.height * 0.75) / 960 * (wide ? 1 : 1.25)) }
                    if let toast {
                        Text(toast).sp(15).padding(.horizontal, 22).padding(.vertical, 12)
                            .background(LinearGradient(colors: theme.toast, startPoint: .topLeading, endPoint: .bottomTrailing), in: .rect(cornerRadius: 18))
                            .overlay(RoundedRectangle(cornerRadius: 18).strokeBorder(theme.edge)).frame(maxHeight: .infinity, alignment: .bottom).padding(40).transition(.opacity)
                    }
                }
                .frame(width: w, height: g.size.height)
            }
            .foregroundStyle(.white)
            .background {
                SkyView(weather: wx.now, labels: idle && labels, lines: lines, avoid: idle && level > 0 ? Array(avoid.values) : [],
                        active: path.isEmpty && player.request == nil && phase == .active, season: season).ignoresSafeArea()
            }
            .overlay { if let menu { MenuPanel(start: menu, close: { self.menu = nil; touched = Date() }, open: { self.menu = nil; path.append($0) }) } }
            .contentShape(.rect)
            .simultaneousGesture(DragGesture(minimumDistance: 30).onEnded(swipe))
            .toolbar(.hidden, for: .navigationBar)
            .statusBarHidden()
            .persistentSystemOverlays(idle ? .hidden : .automatic)
            .navigationDestination(for: Page.self) { destination($0).toolbar(.hidden, for: .navigationBar) }
        }
        .modifier(PlayerHost())
        .task(id: phase) { if phase == .active { await tick() } }
        .task(id: store.activeHash) { await loadExpiry(); await refreshLibrary() }
        .task { await Demo.start() }
        .onChange(of: path) { touched = Date() }
        .onChange(of: player.request?.id) { touched = Date() }
    }

    @ViewBuilder private func destination(_ p: Page) -> some View {
        switch p {
        case .browse(let k): BrowseView(kind: k)
        case .favorites: FavoritesView()
        case .guide: GuideView()
        case .downloads: DownloadsView()
        case .detail(let i): DetailView(item: i)
        case .episodes(let i): EpisodesView(series: i)
        case .weather: WeatherView()
        case .help: HelpView()
        case .login(let p): Screen { LoginView(edit: p, first: false) }
        }
    }

    // MARK: Kacheln

    /// Netflix und Paramount+ sind anfangs aus und werden unter „Kacheln“ hinzugefügt
    private func hidden(_ t: String) -> Bool { ["netflix", "paramount"].contains(t) ? !tilesOff.split(separator: ",").contains { $0 == t + "_on" } : tilesOff.split(separator: ",").contains { $0 == t } }
    private func go(_ id: String, _ p: Page) { selected = id; path.append(p) }

    /// Rechts höchstens zwei übereinander, damit keine tiefer reicht als die großen; weitere in einer zweiten Spalte daneben.
    /// Auf dem iPhone bleibt es bei einer Spalte. Das Wetter steht immer oben rechts, YouTube und Prime immer links.
    private var rightTiles: (inner: [String], outer: [String]) {
        let all = ["weather", "netflix", "paramount", "music"].filter { !hidden($0) }
        if Touch.phone { return ([], all) }
        // Netflix und Paramount+ beide an: zusammen in der inneren Spalte, Wetter und Musik außen
        let pair = ["netflix", "paramount"], rest = all.filter { !pair.contains($0) }
        if !rest.isEmpty, pair.allSatisfy(all.contains) { return (pair, rest) }
        return (Array(all.dropFirst(2)), Array(all.prefix(2)))
    }
    private var tv: some View { TVHome(left: { small(["youtube", "prime"]) }, big: { bigTiles }, inner: { small(rightTiles.inner) }, right: { small(rightTiles.outer) }, footer: { footer.shade(snow) }, clock: { ClockBox().shade(snow) },
                                       showLeft: !(hidden("youtube") && hidden("prime")), showInner: !rightTiles.inner.isEmpty, showRight: !rightTiles.outer.isEmpty)
        .opacity(idle ? 0 : 1).animation(.easeInOut(duration: idle ? 1.8 : 1.2), value: idle).allowsHitTesting(!idle) }

    private var bigTiles: [AnyView] {
        [("live", "Live-TV", "ic_tile_live", Page.browse(.live)), ("movies", "Filme", "ic_tile_movie", .browse(.movie)), ("series", "Serien", "ic_tile_series", .browse(.series)),
         ("fav", "Favoriten", "ic_tile_fav", .favorites), ("downloads", "Downloads", "ic_tile_download", .downloads)].map { t in
            AnyView(BigTile(title: t.1, icon: t.2, on: t.0 == (selected == "guide" ? "live" : selected), dots: t.0 == "live" ? rec.any : []) { go(t.0, t.3) })
        }
    }

    @ViewBuilder private func small(_ ids: [String]) -> some View {
        ForEach(ids.filter { !hidden($0) }, id: \.self) { id in
            switch id {
            case "youtube": SmallTile(on: selected == id, label: "YouTube", icon: "ic_tile_youtube") { selected = id; openApp(["youtube://", "https://www.youtube.com"]) }
            case "prime": SmallTile(on: selected == id, label: "Prime", icon: "ic_tile_prime") { selected = id; openApp(["https://app.primevideo.com"]) }
            case "netflix": SmallTile(on: selected == id, label: "Netflix", icon: "ic_tile_netflix") { selected = id; openApp(["nflx://", "https://www.netflix.com"]) }
            case "paramount": SmallTile(on: selected == id, label: "Paramount", icon: "ic_tile_paramount") { selected = id; openApp(["https://www.paramountplus.com"]) }
            case "music": SmallTile(on: selected == id, label: music == "spotify" ? "Spotify" : "Music", icon: "ic_tile_music") {
                selected = id; openApp(music == "spotify" ? ["spotify:", "https://open.spotify.com"] : ["https://music.amazon.de"]) }
            default: WeatherTile(on: selected == id, weather: wx.now) { go(id, .weather) }
            }
        }
    }

    /// installierte App öffnen, sonst ihre Webseite
    private func openApp(_ urls: [String]) {
        guard let f = urls.first, let u = URL(string: f) else { return }
        UIApplication.shared.open(u) { ok in if !ok { Task { @MainActor in openApp(Array(urls.dropFirst())) } } }
    }

    private var footer: some View {
        Footer(sync: syncing, status: syncing ? "Aktualisiere Playliste …" : library.map { "Aktualisiert " + ago($0) } ?? "Playliste noch nicht geladen",
               profile: "Playliste: \(store.active?.name ?? "")" + expiry, settings: { menu = .root }, reload: { Task { await reload() } })
    }

    /// Hochformat: dieselben Bausteine untereinander
    private var tall: some View {
        GeometryReader { g in
            let u = min(1.5, g.size.width / 400), side = (g.size.width - 32 * u - 20 * u) / 3
            VStack(alignment: .leading, spacing: 10 * u) {
                ClockBox(align: .center).frame(maxWidth: .infinity).padding(.bottom, 8 * u)
                LazyVGrid(columns: Array(repeating: GridItem(.fixed(side), spacing: 10 * u, alignment: .top), count: 3), spacing: 10 * u) {
                    ForEach(bigTiles.indices, id: \.self) { bigTiles[$0].environment(\.tileSide, side) }
                    // die kleinen Kacheln teilen sich den sechsten Platz, weitere (Netflix, Paramount+) stehen darunter
                    let ids = ["youtube", "prime", "weather", "music", "netflix", "paramount"].filter { !hidden($0) }, gap = 8 * u, half = (side - gap) / 2
                    let w = ids.count > 2 ? half : side, h = ids.count > 1 ? half : side
                    LazyVGrid(columns: Array(repeating: GridItem(.fixed(w), spacing: gap), count: ids.count > 2 ? 2 : 1), alignment: .leading, spacing: gap) { small(ids) }
                        .environment(\.tileSide, w).environment(\.tileHigh, h).frame(width: side, height: ids.count > 4 ? nil : side, alignment: .top)
                }
                Spacer()
                footer.padding(.trailing, 14 * u).padding(.vertical, 6 * u).frame(maxWidth: .infinity, alignment: .leading)
                    .background(.black.opacity(0.35), in: .rect(cornerRadius: 14 * u)).glass(14)
            }
            .padding(.horizontal, 16 * u).padding(.vertical, 12 * u)
        }
        .opacity(idle ? 0 : 1).animation(.easeInOut(duration: idle ? 1.8 : 1.2), value: idle).allowsHitTesting(!idle)
    }

    // MARK: Ruheansicht

    private func idleView(_ full: CGFloat, _ safe: EdgeInsets) -> some View {
        let a = 0.9 * Double(level) / 10
        return ZStack(alignment: .top) {
            Color.black.opacity(0.001)
            TimelineView(.everyMinute) { t in
                VStack(spacing: 0) {
                    OutlineText(text: t.date.clock, size: 84, line: 1.6)
                    OutlineText(text: TVDate.short(t.date), size: 26, line: 1, spacing: 0.05)
                }
                .background(GeometryReader { g in Color.clear.preference(key: Avoid.self, value: ["uhr": g.frame(in: .global)]) })
                // Unterkante bei 47 % der Bildhöhe, knapp über dem Horizont
                .frame(height: max(60, full * 0.47 - safe.top), alignment: .bottom)
            }
            if let w = wx.now {
                OutlineText(text: "\(Int(w.temperature.rounded()))°", size: 40, line: 1.3).padding(.top, 20).padding(.trailing, 28)
                    .background(GeometryReader { g in Color.clear.preference(key: Avoid.self, value: ["grad": g.frame(in: .global)]) })
                    .frame(maxWidth: .infinity, alignment: .trailing)
            }
        }
        .opacity(a).animation(.easeInOut(duration: 0.15), value: level)
        .onPreferenceChange(Avoid.self) { avoid = $0 }
        .onTapGesture { wake() }
        .transition(.asymmetric(insertion: .opacity.animation(.easeInOut(duration: 3.6).delay(0.9)), removal: .opacity.animation(.easeInOut(duration: 0.6))))
        .accessibilityElement().accessibilityLabel("Ruheansicht").accessibilityHint("Tippen führt zur Startseite zurück").accessibilityAction { wake() }
    }
    private func wake() { withAnimation { idle = false }; labels = false; touched = Date() }
    private func rest() { guard menu == nil, path.isEmpty, player.request == nil else { return }; withAnimation { idle = true } }

    /// Wischen ersetzt das Steuerkreuz: ▲ startet die Ruheansicht; darin ▲▼ Helligkeit, ◄ Namen, ► Linien
    private func swipe(_ v: DragGesture.Value) {
        touched = Date()
        guard menu == nil, path.isEmpty else { return }
        let x = v.translation.width, y = v.translation.height
        if !idle { if y < -60, abs(y) > abs(x) * 1.5 { rest() }; return }
        if abs(y) > abs(x) { level = min(10, max(0, level + (y < 0 ? 1 : -1))) } else if x < 0 { labels.toggle() } else { lines.toggle() }
    }

    // MARK: Hintergrundarbeit

    private func tick() async {
        touched = Date()
        var n = 0
        while !Task.isCancelled {
            if n % 30 == 0 { await wx.refresh(); await rec.refresh() }
            if n % 60 == 0 { await refreshLibrary() }
            n += 1
            try? await Task.sleep(for: .seconds(1))
            if !Task.isCancelled, !idle, idleDelay > 0, Date().timeIntervalSince(touched) > Double(idleDelay) { rest() }
            if Demo.idle, n == 3 { rest(); labels = true }
        }
    }
    private func refreshLibrary() async {
        library = await store.source?.libraryTime()
        if let l = library, Date().timeIntervalSince(l) > 6 * 3600, store.active?.type == .xtream { await reload() }
    }
    private func reload() async {
        guard !syncing, let s = store.source else { return }
        syncing = true
        await s.reload()
        var failed = false
        for k in Kind.allCases { do { _ = try await s.categories(k); _ = try await s.items(k, categoryAll) } catch { failed = true; toast = "Aktualisierung fehlgeschlagen: " + error.plain } }
        library = await s.libraryTime()
        syncing = false
        if !failed { withAnimation { toast = "Playliste aktualisiert" } }
        try? await Task.sleep(for: .seconds(2.5))
        withAnimation { toast = nil }
    }
    private func loadExpiry() async {
        expiry = ""
        guard store.active?.type == .xtream, let s = store.source else { return }
        guard let d = await s.expiry() else { return }
        let t = d.formatted(Date.FormatStyle(locale: Locale(identifier: "de_DE")).day(.twoDigits).month(.twoDigits).year())
        expiry = d < Date() ? "  ·  abgelaufen am \(t)" : "  ·  gültig bis \(t)"
    }
    private func ago(_ d: Date) -> String {
        let m = max(0, Int(Date().timeIntervalSince(d) / 60))
        return m < 1 ? "gerade eben" : m < 60 ? "vor \(m) Min." : m < 1440 ? "vor \(m / 60) Std." : m < 2880 ? "vor 1 Tag" : "vor \(m / 1440) Tagen"
    }
}

/// Probelauf im Simulator: bestimmte Seite öffnen
@MainActor
enum Demo {
    static var page: String {
        #if DEBUG
        ProcessInfo.processInfo.environment["MYIPTV_PAGE"] ?? ""
        #else
        ""
        #endif
    }
    static var tab: String { ["guide2", "order", "sendung"].contains(page) ? "1" : page == "guidealle" ? categoryAll : "sport0" }
    static var idle: Bool { page == "ruhe" }
    #if DEBUG
    /// Probelauf: alter Ablauf beim Schließen, zum Vergleich
    static let old = ProcessInfo.processInfo.environment["MYIPTV_ALT"] != nil
    #endif
    static let film = StreamItem(kind: .movie, id: "1", name: "(DE) Testfilm 1 - 2024", group: "2", ext: "mp4", rating: "7.3")
    static var path: [Page] {
        switch page {
        case "live", "kategorien", "senderinfo": [.browse(.live)]
        case "movies", "filmkat": [.browse(.movie)]
        case "series": [.browse(.series)]
        case "guide", "guide2", "guidealle", "guideliste", "order", "sendung": [.guide]
        case "weather", "wetterort": [.weather]
        case "help": [.help]
        case "favorites", "listen": [.favorites]
        case "downloads", "aufnahmen": [.downloads]
        case "detail": [.detail(film)]
        case "wechsel": [.browse(.movie), .detail(film)]
        case "show": [.episodes(StreamItem(kind: .series, id: "1", name: "Testserie 1", folder: true))]
        default: []
        }
    }
    static var menu: MenuPage? { page == "settings" ? .root : page == "look" ? .look : page == "ort" ? .place : page == "color" ? .color(.selection) : nil }
    static func start() async {
        if page == "play", let l = try? await Store.shared.source?.items(.live, categoryAll) { Launcher.shared.play(l, 0) }
        if page == "order", let s = Store.shared.source, let i = try? await s.items(.live, "1").first {
            await RecBoard.shared.refresh()
            let l = await s.epg(i, limit: 10)
            if let t = RecBoard.shared.recorders.first, l.count > 1 { _ = await RecBoard.shared.order(t, i, l[1]) }
            // angenommen – wieder löschen, danach einen Auftrag gleich zurückziehen
            try? await Task.sleep(for: .seconds(22))
            if let e = RecBoard.shared.list.first(where: { $0.sid == "1" }) { RecBoard.shared.cancel(e) }
        }
        if page == "stop", let l = try? await Store.shared.source?.items(.live, categoryAll) {
            Launcher.shared.play(l, 0)
            try? await Task.sleep(for: .seconds(12))
            if let c = Launcher.shared.conflict, let e = c.entry { Launcher.shared.conflict = nil; Launcher.shared.takeOver(e, c.request) }
        }
        #if DEBUG
        // Favoriten und Kategorien über das nachgebildete GitHub: holen, eigene dazu, fremder Stand ändert sich dazwischen
        if page == "listen" {
            let s = Store.shared
            func log(_ t: String) { NSLog("MyIPTV Listen: %@ – %@ – %@", t, s.favorites.map(\.name).sorted().joined(separator: ", "), s.hidden(.live).ids.sorted().joined(separator: ",")) }
            await RecShare.shared.syncLists(); log("geholt")
            s.toggleFavorite(StreamItem(kind: .live, id: "5", name: "Hier gewählt")); s.setHidden(.movie, ["3"])
            try? await Task.sleep(for: .seconds(8)); log("eigene hochgeladen")
        }
        if page == "wechsel" { await Hang.run() }
        // Playlisten kommen vom nachgebildeten Gerät; dessen „gelöscht“ zählt nicht, eigenes Löschen bleibt
        if page == "loeschen" {
            let s = Store.shared
            func log(_ t: String) { NSLog("MyIPTV Löschen: %@ – %@", t, s.profiles.map(\.name).sorted().joined(separator: ", ")) }
            try? await Task.sleep(for: .seconds(4)); log("empfangen")
            Sync.shared.syncNow(); try? await Task.sleep(for: .seconds(4)); log("anderes Gerät hat Zwei gelöscht")
            if let p = s.profiles.first(where: { $0.name == "Zwei" }) { s.delete(p) }
            log("hier Zwei gelöscht")
            for _ in 0..<2 { Sync.shared.syncNow(); try? await Task.sleep(for: .seconds(4)) }
            log("nach weiterem Abgleich")
        }
        #endif
        if page == "film" { Launcher.shared.play([film], 0) }
        if page == "folgen" { Launcher.shared.play([film, film, film], 1) }
        if page == "downloads" { Downloads.shared.start(); try? await Task.sleep(for: .seconds(1)); Downloads.shared.add(film, title: "Testfilm 1") }
    }
}

private struct Avoid: PreferenceKey {
    static let defaultValue: [String: CGRect] = [:]
    static func reduce(value: inout [String: CGRect], nextValue: () -> [String: CGRect]) { value.merge(nextValue()) { $1 } }
}
private struct TileSide: EnvironmentKey { static let defaultValue: CGFloat? = nil }
extension EnvironmentValues { var tileSide: CGFloat? { get { self[TileSide.self] } set { self[TileSide.self] = newValue } } }

private struct TileHigh: EnvironmentKey { static let defaultValue: CGFloat? = nil }
private struct TileWide: EnvironmentKey { static let defaultValue: CGFloat? = nil }
extension EnvironmentValues { var tileWide: CGFloat? { get { self[TileWide.self] } set { self[TileWide.self] = newValue } } }
extension EnvironmentValues { var tileHigh: CGFloat? { get { self[TileHigh.self] } set { self[TileHigh.self] = newValue } } }

/// Anordnung im Querformat, Maße in dp aus activity_home.xml
private struct TVHome<L: View, I: View, R: View, F: View, C: View>: View {
    @ViewBuilder let left: () -> L
    let big: () -> [AnyView]
    @ViewBuilder let inner: () -> I
    @ViewBuilder let right: () -> R
    @ViewBuilder let footer: () -> F
    @ViewBuilder let clock: () -> C
    let showLeft, showInner, showRight: Bool
    @Environment(\.u) private var u
    /// Breite der großen Kacheln: schmaler nur, wenn die Spalten kleiner Kacheln (je 71) den Platz brauchen
    private var bigWide: CGFloat {
        let n = CGFloat([showLeft, showInner, showRight].filter { $0 }.count)
        return min(138, (960 - 31 - n * 71 - (n + 4) * 6) / 5 - 10) * u
    }
    var body: some View {
        ZStack {
            VStack(spacing: 0) {
                HStack(alignment: .top, spacing: 0) {
                    if showLeft { VStack(spacing: 16 * u) { left() }.padding(.horizontal, 5 * u); Spacer(minLength: 0) }
                    let b = big()
                    ForEach(b.indices, id: \.self) { i in
                        if i > 0 { Spacer(minLength: 0) }
                        b[i].environment(\.tileWide, bigWide).padding(.horizontal, 5 * u)
                    }
                    if showInner { Spacer(minLength: 0); VStack(spacing: 16 * u) { inner() }.padding(.horizontal, 5 * u) }
                    if showRight { Spacer(minLength: 0); VStack(spacing: 16 * u) { right() }.padding(.horizontal, 5 * u) }
                }
                .padding(.top, 28 * u).padding(.leading, 17 * u).padding(.trailing, 14 * u)
                Spacer(minLength: 0)
            }
            footer().frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomLeading).padding(.leading, 12 * u).padding(.bottom, 8 * u)
            clock().frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomTrailing).padding(.trailing, 19 * u).padding(.bottom, 12 * u)
            StatusBar().frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topTrailing).padding(.top, 4 * u).padding(.trailing, 21 * u)
        }
    }
}

private struct BigTile: View {
    let title: String, icon: String
    let on: Bool
    var dots: RecBoard.Dots = []
    let action: () -> Void
    @Environment(\.u) private var u
    @Environment(\.tileSide) private var side
    @Environment(\.tileWide) private var wide
    var body: some View {
        let s = side ?? 138 * u, k = s / 138
        Button(action: action) {
            VStack(spacing: 8 * k) {
                Image(icon).resizable().scaledToFit().frame(width: 40 * k, height: 40 * k)
                Text(title).font(.system(size: 18 * k, weight: .medium)).lineLimit(1).minimumScaleFactor(0.8)
            }
            .padding(.top, 8 * k).frame(width: wide ?? s, height: s)
            .overlay(alignment: .bottomTrailing) { RecDots(state: dots).opacity(0.75).padding(10 * k) }
            .environment(\.u, k).tile(on: on).environment(\.u, k)
        }
        .buttonStyle(PressTile(on: on))
    }
}
private struct SmallTile: View {
    let on: Bool
    let label: String, icon: String
    let action: () -> Void
    @Environment(\.tileSide) private var side
    @Environment(\.u) private var u
    @Environment(\.tileHigh) private var high
    var body: some View {
        Button(action: action) {
            VStack(spacing: 2 * u) { Icon(icon, high == nil ? 24 : 20); Text(label).sp(high == nil ? 10 : 9.5, .medium).lineLimit(1).minimumScaleFactor(0.8) }.padding(.top, 3 * u).frame(width: side ?? 61 * u, height: high ?? 61 * u).tile(on: on, r: 14, shine: 30)
        }.buttonStyle(PressTile(on: on))
    }
}
private struct WeatherTile: View {
    let on: Bool
    let weather: Weather?
    let action: () -> Void
    @Environment(\.tileSide) private var side
    @Environment(\.u) private var u
    @Environment(\.tileHigh) private var high
    var body: some View {
        Button(action: action) {
            VStack(spacing: 2 * u) {
                if let w = weather { Text(Weather.emoji(w.code, w.isDay)).sp(high == nil ? 17 : 15); Text("\(Int(w.temperature.rounded()))°").sp(high == nil ? 17 : 15, .medium).foregroundStyle(Weather.color(w.temperature)).shadow(color: .black.opacity(0.6), radius: 1.5, y: 1) }
                else { Text("–°").sp(17, .medium) }
            }
            .frame(width: side ?? 61 * u, height: high ?? 61 * u).tile(on: on, r: 14, shine: 30)
        }.buttonStyle(PressTile(on: on)).accessibilityLabel("Wetter in \(Place.current.name)" + (weather.map { ", \(Int($0.temperature.rounded())) Grad" } ?? ""))
    }
}
/// die gewählte Kachel ist wie im Fokus der Fernbedienung etwas größer
private struct PressTile: ButtonStyle {
    let on: Bool
    func makeBody(configuration c: Configuration) -> some View {
        c.label.scaleEffect(c.isPressed ? 1.03 : on ? 1.08 : 1).animation(.easeOut(duration: 0.14), value: c.isPressed).animation(.easeOut(duration: 0.14), value: on).zIndex(on ? 1 : 0)
    }
}

/// Weicher, dunkler Schatten hinter Text vor hellem Schnee (Winterbild von Wehrsdorf)
private struct Shade: ViewModifier {
    let on: Bool
    @Environment(\.u) private var u
    func body(content: Content) -> some View {
        content.background { if on { RoundedRectangle(cornerRadius: 14 * u).fill(.black.opacity(0.6)).padding(-6 * u).blur(radius: 9 * u).allowsHitTesting(false) } }
    }
}
private extension View { func shade(_ on: Bool) -> some View { modifier(Shade(on: on)) } }

private struct Footer: View {
    let sync: Bool
    let status, profile: String
    let settings, reload: () -> Void
    @Environment(\.u) private var u
    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 0) {
                Button(action: settings) { Icon("ic_m_settings", 22).frame(width: max(40, 42 * u), height: max(38, 38 * u)) }.accessibilityLabel("Einstellungen")
                Button(action: reload) {
                    TimelineView(.animation(paused: !sync)) { t in
                        Icon("ic_sync", 22).rotationEffect(.degrees(sync ? -360 * t.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: 1) : 0))
                    }.frame(width: max(38, 36 * u), height: max(38, 38 * u))
                }.accessibilityLabel("Playliste aktualisieren")
                Text(status).sp(12).opacity(0.85).padding(.leading, 8 * u)
            }
            .buttonStyle(ItemStyle()).opacity(0.85)
            Text(profile).sp(12).opacity(0.8).padding(.leading, 10 * u)
        }
        .lineLimit(1).shadow(color: .black.opacity(0.6), radius: 2)
    }
}

enum TVDate {
    private static let f: DateFormatter = { let f = DateFormatter(); f.locale = Locale(identifier: "de_DE"); f.dateFormat = "EE dd.MM.yy"; return f }()
    static func short(_ d: Date) -> String { f.string(from: d) }
}
private struct ClockBox: View {
    var align = HorizontalAlignment.trailing
    @Environment(\.u) private var u
    var body: some View {
        TimelineView(.everyMinute) { t in
            VStack(alignment: align, spacing: -2 * u) {
                Text(t.date.clock).sp(44, .medium).monospacedDigit()
                Text(TVDate.short(t.date)).sp(16, .medium)
            }
            .foregroundStyle(LinearGradient(colors: [.white, Color(hex: 0xE6EEFF, 0.95), Color(hex: 0xF2F6FF, 0.85)], startPoint: .top, endPoint: .bottom))
            .shadow(color: .black.opacity(0.6), radius: 1.5, y: 1)
        }
    }
}

private struct StatusBar: View {
    @State private var level: Float = -1
    @State private var charging = false
    @State private var net: Bool? = true // nil = kein WLAN, aber Mobilfunk
    @Environment(\.u) private var u
    var body: some View {
        HStack(spacing: 8 * u) {
            if level >= 0 {
                HStack(spacing: 4 * u) {
                    Text("\(Int((level * 100).rounded())) %").sp(11).shadow(radius: 2)
                    HStack(spacing: 0) {
                        RoundedRectangle(cornerRadius: 2 * u).strokeBorder(.white.opacity(0.9), lineWidth: 1.3 * u).frame(width: 18 * u, height: 10 * u)
                            .overlay(alignment: .leading) {
                                Rectangle().fill(charging || level >= 0.5 ? Color(hex: 0x5BD46B) : level < 0.2 ? Color(hex: 0xFF5A4F) : Color(hex: 0xFFC94A)).frame(width: 13.4 * u * CGFloat(level), height: 5.4 * u).padding(.leading, 2.3 * u)
                            }
                        Rectangle().fill(.white.opacity(0.9)).frame(width: 2 * u, height: 3.6 * u)
                    }
                }
            }
            if net != nil { Image(systemName: net == true ? "wifi" : "wifi.slash").font(.system(size: 11 * u, weight: .semibold)).opacity(0.9) }
        }
        .frame(height: 16 * u)
        .task {
            UIDevice.current.isBatteryMonitoringEnabled = true
            let m = NWPathMonitor()
            for await p in m {
                net = p.status != .satisfied ? false : p.usesInterfaceType(.wifi) || p.usesInterfaceType(.wiredEthernet) ? true : nil
            }
        }
        .task { while !Task.isCancelled { level = UIDevice.current.batteryLevel; charging = UIDevice.current.batteryState == .charging || UIDevice.current.batteryState == .full; try? await Task.sleep(for: .seconds(5)) } }
        .accessibilityElement(children: .combine)
    }
}

/// Umriss-Schrift der Ruheansicht: nur der Rand, innen scheint der Himmel durch
private struct OutlineText: View {
    let text: String
    let size: CGFloat, line: CGFloat
    var spacing: CGFloat = 0
    @Environment(\.u) private var u
    var body: some View {
        let p = path(size * u), b = p.boundingRect, m = (line + 4) * u
        Canvas { c, s in
            c.addFilter(.shadow(color: .black.opacity(0.33), radius: 2 * u))
            c.drawLayer { l in
                l.translateBy(x: m - b.minX, y: m - b.minY)
                l.stroke(p, with: .color(.white), style: StrokeStyle(lineWidth: line * 2 * u, lineJoin: .round))
                l.fill(p, with: .color(.white))
                l.blendMode = .destinationOut
                l.fill(p, with: .color(.white))
            }
        }
        .frame(width: b.width + 2 * m, height: b.height + 2 * m)
        .accessibilityLabel(text)
    }
    private func path(_ s: CGFloat) -> Path {
        let f = UIFont.monospacedDigitSystemFont(ofSize: s, weight: .medium)
        let l = CTLineCreateWithAttributedString(NSAttributedString(string: text, attributes: [.font: f, .kern: s * spacing]))
        let out = CGMutablePath()
        for run in CTLineGetGlyphRuns(l) as! [CTRun] {
            let n = CTRunGetGlyphCount(run), font = (CTRunGetAttributes(run) as NSDictionary)[kCTFontAttributeName] as! CTFont
            var g = [CGGlyph](repeating: 0, count: n), q = [CGPoint](repeating: .zero, count: n)
            CTRunGetGlyphs(run, CFRange(), &g); CTRunGetPositions(run, CFRange(), &q)
            for i in 0..<n { if let x = CTFontCreatePathForGlyph(font, g[i], nil) { out.addPath(x, transform: CGAffineTransform(a: 1, b: 0, c: 0, d: -1, tx: q[i].x, ty: 0)) } }
        }
        return Path(out)
    }
}

#if DEBUG
/// Probelauf: Filme und Sender immer wieder öffnen und schließen; ein eigener Faden misst, wie lange die Oberfläche steht.
enum Hang {
    nonisolated(unsafe) private static var beat = Date()
    nonisolated(unsafe) private static var worst = 0.0
    @MainActor static func run() async {
        guard let s = Store.shared.source, let films = try? await s.items(.movie, categoryAll), let live = try? await s.items(.live, categoryAll) else { return }
        try? await Task.sleep(for: .seconds(5))
        NSLog("MyIPTV Wechsel: %d Filme, %@", films.count, Demo.old ? "alt" : "neu")
        beat = Date()
        Thread.detachNewThread {
            var told = 0.0
            while true {
                DispatchQueue.main.async { beat = Date() }
                Thread.sleep(forTimeInterval: 0.05)
                let d = Date().timeIntervalSince(beat)
                worst = max(worst, d)
                if d < 1 { told = 0 } else if d > told + 5 { told = d; NSLog("MyIPTV Wechsel: Oberfläche steht seit %.0f s", d) }
            }
        }
        // „7“ liefert der nachgebildete Anbieter nur zur Hälfte und lässt dann die Verbindung hängen
        let slow = films.first { $0.id == "7" } ?? films[0]
        for (n, d) in [3.0, 0.3, 0.6, 0.9, 1.2, 1.5, 4, 0.4, 0.7, 1.0, 1.3, 2, 17, 0.5, 0.8, 1.1, 1.4, 5, 3, 3].enumerated() {
            let q = n % 4 == 3 ? [live[n % 9]] : n % 5 == 4 ? [slow] : [films[n]]
            worst = 0
            Launcher.shared.request = PlayRequest(queue: q, index: 0, fromStart: true)
            try? await Task.sleep(for: .seconds(0.7 + d))
            let start = worst
            worst = 0
            Launcher.shared.quit += 1
            try? await Task.sleep(for: .seconds(3))
            NSLog("MyIPTV Wechsel %d (%@, %.1f s): beim Öffnen %.2f s, beim Schließen %.2f s", n + 1, q[0].kind == .live ? "Sender" : q[0].id == "7" ? "hängender Film" : "Film", d, start, worst)
        }
        NSLog("MyIPTV Wechsel: fertig")
    }
}
#endif
