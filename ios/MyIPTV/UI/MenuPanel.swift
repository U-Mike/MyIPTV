import SwiftUI

indirect enum MenuPage: Hashable { case root, profile, code, play, reserve, audio, record, look, color(Theme.Kind), tiles, music, season, idle, system }

private struct Row: Identifiable {
    let id: String
    var icon = "", title: String, desc = "", value = ""
    var toggle: Bool?
    var more = false, check = false, info = false
    var action: () -> Void = {}
}

/// Einstellungen im Aufbau der Android-App (`ui/GlassMenu.kt`): zwei Ebenen, Symbol, Name, Erklärung, rechts Wert oder Schalter
struct MenuPanel: View {
    let close: () -> Void
    let open: (Page) -> Void
    @State private var stack: [MenuPage]
    @State private var picked = 0
    @State private var tick = 0
    @State private var asking: Profile?
    @State private var pin = false
    @State private var free = ""
    @ObservedObject private var store = Store.shared
    @ObservedObject private var sync = Sync.shared
    @ObservedObject private var theme = Theme.shared
    @ObservedObject private var rec = RecBoard.shared
    private let d = UserDefaults.standard

    init(start: MenuPage, close: @escaping () -> Void, open: @escaping (Page) -> Void) { self.close = close; self.open = open; _stack = State(initialValue: start == .root ? [.root] : [.root, start]) }
    private var page: MenuPage { stack.last ?? .root }
    private func push(_ p: MenuPage) { if case .color(let k) = p { picked = Theme.pick(k) }; stack.append(p) }
    private func back() { if stack.count > 1 { stack.removeLast() } else { close() } }

    var body: some View {
        GeometryReader { g in
            let u = max(0.86, min(1.4, g.size.width / 960))
            ZStack {
                Color.black.opacity(0.55).ignoresSafeArea().onTapGesture(perform: back)
                VStack(alignment: .leading, spacing: 0) {
                    head(u)
                    if case .color(let k) = page { ColorChoice(kind: k, index: $picked) { theme.set(k, $0); back() }.environment(\.u, u) }
                    else { ScrollView { VStack(spacing: 0) { ForEach(rows) { r in line(r, u) } }.padding(.horizontal, 8 * u).padding(.bottom, 10 * u) }.scrollBounceBehavior(.basedOnSize).fixedSize(horizontal: false, vertical: false) }
                }
                .frame(width: min(608 * u, g.size.width - 24)).frame(maxHeight: min(g.size.height - 16, contentHeight(u)))
                .background(LinearGradient(colors: theme.menu, startPoint: .topLeading, endPoint: .bottomTrailing), in: .rect(cornerRadius: 20 * u))
                .overlay(RoundedRectangle(cornerRadius: 20 * u).strokeBorder(theme.edge, lineWidth: 1.5))
                .position(x: g.size.width / 2, y: g.size.height / 2)
            }
            .environment(\.u, u)
        }
        .foregroundStyle(.white)
        .id(tick)
        .onAppear { free = Self.freeSpace(); if case .color(let k) = page { picked = Theme.pick(k) } }
        .sheet(isPresented: $pin) { PinView(change: true) { tick += 1 } }
        .confirmationDialog("Playlist „\(asking?.name ?? "")“ löschen?", isPresented: Binding(get: { asking != nil }, set: { if !$0 { asking = nil } }), titleVisibility: .visible, presenting: asking) { p in
            Button("Auf allen Geräten löschen", role: .destructive) { store.delete(p) }
        } message: { _ in Text("Sie wird beim nächsten Abgleich auch auf den anderen MyIPTV-Geräten gelöscht.") }
    }

    private func contentHeight(_ u: CGFloat) -> CGFloat {
        if case .color = page { return 420 * u }
        return (page == .root ? 62 : 80) * u + rows.reduce(0) { $0 + max(46, $1.desc.isEmpty ? 46 : 52) * u } + 14 * u
    }

    private func head(_ u: CGFloat) -> some View {
        Button(action: back) {
            HStack(spacing: 8 * u) {
                if stack.count > 1 { Icon("ic_m_more", 22).rotationEffect(.degrees(180)) }
                VStack(alignment: .leading, spacing: 0) {
                    Text(title(page)).sp(21, .medium)
                    if stack.count > 1 { Text(stack.count == 2 ? "Einstellungen" : title(stack[stack.count - 2])).sp(12.5).foregroundStyle(Color(hex: 0xB4BFD0)) }
                }
                Spacer()
            }
            .padding(EdgeInsets(top: 18 * u, leading: 24 * u, bottom: 8 * u, trailing: 24 * u)).contentShape(.rect)
        }.buttonStyle(.plain).disabled(stack.count == 1)
    }

    private func line(_ r: Row, _ u: CGFloat) -> some View {
        Button { r.action(); if r.toggle != nil || r.check || !r.more { tick += r.info ? 0 : 1 } } label: {
            HStack(spacing: 0) {
                if !r.icon.isEmpty { Icon(r.icon, 22).foregroundStyle(r.icon == "ic_m_record" ? Color(hex: 0xFF5A52) : Color(hex: 0xC9D8F0)).padding(.trailing, 16 * u) }
                VStack(alignment: .leading, spacing: 0) {
                    Text(r.title).sp(16)
                    if !r.desc.isEmpty { Text(r.desc).sp(12).foregroundStyle(Color(hex: 0xB4BFD0)).multilineTextAlignment(.leading) }
                }.lineLimit(2)
                Spacer(minLength: 16 * u)
                if !r.value.isEmpty { Text(r.value).sp(14).foregroundStyle(theme.selText).multilineTextAlignment(.trailing).lineLimit(2) }
                if let t = r.toggle {
                    Capsule().fill(.white.opacity(t ? 1 : 0.25)).frame(width: 36 * u, height: 20 * u)
                        .overlay(alignment: t ? .trailing : .leading) { Circle().fill(t ? theme.sel : .white.opacity(0.85)).padding(2.8 * u) }
                }
                if r.check { Icon("ic_m_check", 20).padding(.leading, 8 * u) } else if r.more { Icon("ic_m_more", 20).foregroundStyle(Color(hex: 0xC9D8F0)).padding(.leading, 8 * u) }
            }
            .padding(.horizontal, 16 * u).padding(.vertical, 7 * u).frame(minHeight: max(44, 46 * u))
        }
        .buttonStyle(ItemStyle()).disabled(r.info).accessibilityValue(r.toggle.map { $0 ? "an" : "aus" } ?? r.value)
    }

    private func title(_ p: MenuPage) -> String {
        switch p {
        case .root: "Einstellungen"
        case .profile: "Profil und Sicherheit"
        case .code: "Code"
        case .play: "Wiedergabe"
        case .reserve: "Vorrat bei Live-TV"
        case .audio: "Bevorzugte Tonspur"
        case .record: "Aufnahmen und Speicher"
        case .look: "Darstellung"
        case .color(let k): k == .selection ? "Farbe der Auswahl" : k == .background ? "Hintergrundfarbe" : "Rahmenfarbe"
        case .tiles: "Kacheln"
        case .music: "Musikdienst"
        case .season: "Jahreszeit"
        case .idle: "Ruheansicht"
        case .system: "System"
        }
    }

    private static let idleTimes = [30, 60, 120, 300, 600, 900, 1800, 0]
    private func idleText(_ s: Int) -> String { s <= 0 ? "nie" : s < 60 ? "\(s) Sekunden" : s == 60 ? "1 Minute" : "\(s / 60) Minuten" }
    private static let langs = [("de,deu,ger", "Deutsch"), ("en,eng", "Englisch"), ("any", "Vorgabe des Senders")]
    private var version: String { Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "" }
    private func colorName(_ k: Theme.Kind) -> String { Theme.pick(k) < 0 ? "Standard" : "eigene" }
    private static func freeSpace() -> String {
        let v = try? Downloads.folder.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey])
        return v?.volumeAvailableCapacityForImportantUsage.map { $0.formatted(.byteCount(style: .file)) + " frei" } ?? ""
    }

    private var rows: [Row] {
        let season = d.string(forKey: "season") ?? "auto", delay = d.object(forKey: "idle_delay") as? Int ?? 30, reserve = d.integer(forKey: "live_reserve"), lang = d.string(forKey: "audio_lang") ?? "de,deu,ger"
        switch page {
        case .root:
            return [Row(id: "p", icon: "ic_m_person", title: "Profil und Sicherheit", desc: "Playliste, Code, Abgleich", value: store.active?.name ?? "", more: true) { push(.profile) },
                    Row(id: "w", icon: "ic_m_play", title: "Wiedergabe", desc: "Tonspur, Uhrzeit, Vorrat bei Live-TV", more: true) { push(.play) },
                    Row(id: "a", icon: "ic_m_record", title: "Aufnahmen und Speicher", desc: "Geräte verbinden, freier Platz", more: true) { push(.record) },
                    Row(id: "d", icon: "ic_m_season", title: "Darstellung", desc: "Farben, Kacheln, Jahreszeit, Ruheansicht", more: true) { push(.look) },
                    Row(id: "s", icon: "ic_m_settings", title: "System", desc: "Version, iOS-Einstellungen", value: "Version \(version)", more: true) { push(.system) },
                    Row(id: "h", icon: "ic_m_help", title: "Hilfe", desc: "Bedienung und Gesten", more: true) { open(.help) }]
        case .profile:
            var l = store.profiles.map { p in Row(id: p.hash, icon: "ic_m_person", title: p.name, desc: p.type == .xtream ? "Xtream · \(URL(string: p.url)?.host ?? "")" : "M3U-Playlist", check: p.hash == store.activeHash) { store.activate(p) } }
            if let a = store.active {
                l.append(Row(id: "e", icon: "ic_m_edit", title: "Profil bearbeiten", desc: a.name, more: true) { open(.login(a)) })
                l.append(Row(id: "x", icon: "ic_m_delete", title: "Profil löschen", desc: "Auch auf den anderen Geräten", more: true) { asking = a })
            }
            l.append(Row(id: "n", icon: "ic_m_add", title: "Profil hinzufügen", more: true) { open(.login(nil)) })
            l.append(Row(id: "c", icon: "ic_m_lock", title: "Code", desc: "Schützt den Erwachsenen-Ordner", value: store.pinHash.isEmpty ? "aus" : "an", more: true) { push(.code) })
            l.append(Row(id: "s", icon: "ic_m_sync", title: "Jetzt abgleichen", desc: "Playliste, Favoriten und Weiterschauen im Heimnetz",
                         value: sync.devices == 0 ? "kein Gerät gefunden" : "\(sync.devices) Geräte" + (sync.lastSync.map { " · " + $0.clock } ?? "")) { sync.syncNow() })
            return l
        case .code:
            return store.pinHash.isEmpty ? [Row(id: "s", icon: "ic_m_lock", title: "Code festlegen", more: true) { pin = true }]
                : [Row(id: "c", icon: "ic_m_edit", title: "Code ändern", more: true) { pin = true }]
        case .play:
            return [Row(id: "a", icon: "ic_m_volume", title: "Bevorzugte Tonspur", value: Self.langs.first { $0.0 == lang }?.1 ?? "", more: true) { push(.audio) },
                    Row(id: "u", icon: "ic_m_clock", title: "Uhrzeit bei Wiedergabe", desc: "Kleine Uhr oben rechts im Bild", toggle: d.bool(forKey: "player_clock")) { d.set(!d.bool(forKey: "player_clock"), forKey: "player_clock") },
                    Row(id: "v", icon: "ic_m_reserve", title: "Vorrat bei Live-TV", desc: "Überbrückt kurze Aussetzer", value: reserve == 0 ? "aus" : "\(reserve) Sekunden", more: true) { push(.reserve) }]
        case .audio: return Self.langs.map { l in Row(id: l.0, title: l.1, check: l.0 == lang) { d.set(l.0, forKey: "audio_lang") } }
        case .reserve: return [0, 5, 8, 15].map { s in Row(id: "\(s)", title: s == 0 ? "Aus" : "\(s) Sekunden", desc: s == 0 ? "Schnellstes Umschalten" : "So viel länger dauert auch das Umschalten", check: s == reserve) { d.set(s, forKey: "live_reserve") } }
        case .record:
            return [Row(id: "t", icon: "ic_m_share", title: "Aufnahmen teilen", desc: "Schlüssel kommt beim Abgleich von den anderen Geräten", value: store.shareToken.isEmpty ? "nicht eingerichtet" : "verbunden · \(rec.list.count) geplant oder laufend", info: true),
                    Row(id: "g", icon: "ic_m_device", title: "Gerätespeicher", value: free, info: true)]
        case .look:
            return [Row(id: "a", icon: "ic_m_color", title: "Farbe der Auswahl", desc: "Ausgewählte Kacheln, Zeilen und Knöpfe", value: colorName(.selection), more: true) { push(.color(.selection)) },
                    Row(id: "h", icon: "ic_m_color", title: "Hintergrundfarbe", desc: "Seiten, Menüs und Infofelder", value: colorName(.background), more: true) { push(.color(.background)) },
                    Row(id: "r", icon: "ic_m_frame", title: "Rahmenfarbe", desc: "Linien um Kacheln, Fenster und Felder", value: colorName(.frame), more: true) { push(.color(.frame)) },
                    Row(id: "k", icon: "ic_m_tiles", title: "Kacheln", desc: "YouTube, Prime Video, Wetter, Musik", more: true) { push(.tiles) },
                    Row(id: "j", icon: "ic_m_season", title: "Jahreszeit", desc: "Bild von Dresden auf der Startseite", value: SkyView.seasons.first { $0.0 == season }?.1 ?? "", more: true) { push(.season) },
                    Row(id: "i", icon: "ic_m_moon", title: "Ruheansicht", desc: "Nur Himmel, Uhr und Temperatur", value: delay <= 0 ? "aus" : "nach " + idleText(delay), more: true) { push(.idle) }]
        case .tiles:
            let off = Set((d.string(forKey: "tiles_off") ?? "").split(separator: ",").map(String.init))
            return [("youtube", "ic_tile_youtube", "YouTube"), ("prime", "ic_tile_prime", "Prime Video"), ("weather", "ic_m_weather", "Wetter"), ("music", "ic_tile_music", "Musik")].map { t in
                Row(id: t.0, icon: t.1, title: t.2, toggle: !off.contains(t.0)) { d.set(off.symmetricDifference([t.0]).sorted().joined(separator: ","), forKey: "tiles_off") }
            } + [Row(id: "m", icon: "ic_m_play", title: "Musikdienst", desc: "Öffnet sich über die Kachel „Musik“", value: d.string(forKey: "music") == "spotify" ? "Spotify" : "Amazon Music", more: true) { push(.music) }]
        case .music: return [("amazon", "Amazon Music"), ("spotify", "Spotify")].map { m in Row(id: m.0, title: m.1, check: (d.string(forKey: "music") ?? "amazon") == m.0) { d.set(m.0, forKey: "music") } }
        case .season: return SkyView.seasons.map { s in Row(id: s.0, title: s.1, desc: s.0 == "auto" ? "Nach Datum und Schnee" : "", check: s.0 == season) { d.set(s.0, forKey: "season") } }
        case .idle: return Self.idleTimes.map { s in Row(id: "\(s)", title: s == 0 ? "Nie" : "Nach " + idleText(s), check: s == delay) { d.set(s, forKey: "idle_delay") } }
        case .system:
            return [Row(id: "v", icon: "ic_m_info", title: "Version", desc: "Wiedergabe mit VLCKit von VideoLAN (LGPL 2.1), Sternbilder d3-celestial (BSD-3), Mondaufnahme NASA/GSFC/Arizona State University", value: version, info: true),
                    Row(id: "i", icon: "ic_m_settings", title: "iOS-Einstellungen", desc: "Zugriff auf das lokale Netzwerk", more: true) { if let u = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(u) } }]
        case .color: return []
        }
    }
}

/// Farbskala wie `ui/ColorPicker.kt`: Farbtöne nebeneinander (rechts Grau), oben hell, unten dunkel
private struct ColorChoice: View {
    let kind: Theme.Kind
    @Binding var index: Int
    let done: (Int) -> Void
    @Environment(\.u) private var u
    @ObservedObject private var theme = Theme.shared
    @State private var colors: [Color] = []
    private var shown: Int { index >= 0 ? index : kind == .selection ? Theme.columns + 21 : kind == .background ? 4 * Theme.columns + 23 : Theme.columns - 1 }
    var body: some View {
        VStack(alignment: .leading, spacing: 14 * u) {
            GeometryReader { g in
                let cw = g.size.width / CGFloat(Theme.columns), ch = g.size.height / 7
                Canvas { c, _ in for (i, k) in colors.enumerated() { c.fill(Path(CGRect(x: CGFloat(i % Theme.columns) * cw, y: CGFloat(i / Theme.columns) * ch, width: cw + 0.5, height: ch + 0.5)), with: .color(k)) } }
                    .overlay(alignment: .topLeading) {
                        RoundedRectangle(cornerRadius: 4).stroke(.black.opacity(0.8), lineWidth: 5).overlay(RoundedRectangle(cornerRadius: 4).stroke(.white, lineWidth: 2.5))
                            .frame(width: cw + 6, height: ch + 4).offset(x: CGFloat(shown % Theme.columns) * cw - 3, y: CGFloat(shown / Theme.columns) * ch - 2)
                    }
                    .contentShape(.rect)
                    .gesture(DragGesture(minimumDistance: 0).onChanged { v in
                        index = min(6, max(0, Int(v.location.y / ch))) * Theme.columns + min(Theme.columns - 1, max(0, Int(v.location.x / cw)))
                    })
            }
            .frame(height: 150 * u)
            HStack(spacing: 12 * u) {
                RoundedRectangle(cornerRadius: 11 * u).fill(colors.indices.contains(shown) ? colors[shown] : .clear).frame(width: 90 * u, height: 60 * u).overlay(RoundedRectangle(cornerRadius: 11 * u).strokeBorder(theme.edge))
                Text("Vorschau der gewählten Farbe").sp(13).foregroundStyle(Look.soft)
            }
            HStack { Button("Standard") { done(-1) }.buttonStyle(GlassButton()); Spacer(); Button("Übernehmen") { done(shown) }.buttonStyle(GlassButton(on: true)) }
        }
        .padding(.horizontal, 24 * u).padding(.bottom, 20 * u)
        .onAppear { colors = Theme.scale(kind) }
    }
}
