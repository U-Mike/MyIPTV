import SwiftUI

indirect enum MenuPage: Hashable { case root, profile, code, play, reserve, audio, record, look, color(Theme.Kind), tiles, music, season, idle, place, guide, system }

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
            let u = g.size.width < 560 ? 1.04 : max(0.86, min(1.4, g.size.width / 960))
            ZStack {
                Color.black.opacity(0.55).ignoresSafeArea().onTapGesture(perform: back)
                VStack(alignment: .leading, spacing: 0) {
                    head(u)
                    if case .color(let k) = page { ColorChoice(kind: k, index: $picked) { theme.set(k, $0); back() }.environment(\.u, u) }
                    else if page == .place { PlaceChoice { WeatherService.shared.move(to: $0); back() }.environment(\.u, u) }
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
            Button("Auf diesem Gerät löschen", role: .destructive) { store.delete(p) }
        } message: { _ in Text("Gilt nur auf diesem Gerät. Sie kommt hier nicht von selbst zurück, nur wenn du sie neu eintippst.") }
    }

    private func contentHeight(_ u: CGFloat) -> CGFloat {
        if case .color = page { return 350 * u }
        if page == .place { return 460 * u }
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
        }.buttonStyle(.plain).allowsHitTesting(stack.count > 1)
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
        case .place: "Ort und Hintergrundbild"
        case .guide: "Programmübersicht"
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
            var l: [Row] = []
            l.append(Row(id: "p", icon: "ic_m_person", title: "Profil und Sicherheit", desc: "Playliste, Code, Abgleich", value: store.active?.name ?? "", more: true) { push(.profile) })
            l.append(Row(id: "w", icon: "ic_m_play", title: "Wiedergabe", desc: "Tonspur, Uhrzeit, Vorrat bei Live-TV", more: true) { push(.play) })
            l.append(Row(id: "a", icon: "ic_m_record", title: "Aufnahmen und Speicher", desc: "Geräte verbinden, freier Platz", more: true) { push(.record) })
            l.append(Row(id: "d", icon: "ic_m_season", title: "Darstellung", desc: "Farben, Kacheln, Jahreszeit, Ruheansicht", more: true) { push(.look) })
            l.append(Row(id: "s", icon: "ic_m_settings", title: "System", desc: "Version, iOS-Einstellungen", value: "Version \(version)", more: true) { push(.system) })
            l.append(Row(id: "h", icon: "ic_m_help", title: "Hilfe", desc: "Bedienung und Gesten", more: true) { open(.help) })
            return l
        case .profile:
            var l: [Row] = []
            for p in store.profiles {
                let host = URL(string: p.url)?.host ?? "", kind = p.type == .xtream ? "Xtream · " + host : "M3U-Playlist"
                l.append(Row(id: p.hash, icon: "ic_m_person", title: p.name, desc: kind, check: p.hash == store.activeHash) { store.activate(p) })
            }
            if let a = store.active {
                l.append(Row(id: "e", icon: "ic_m_edit", title: "Profil bearbeiten", desc: a.name, more: true) { open(.login(a)) })
                l.append(Row(id: "x", icon: "ic_m_delete", title: "Profil löschen", desc: "Nur auf diesem Gerät", more: true) { asking = a })
            }
            l.append(Row(id: "n", icon: "ic_m_add", title: "Profil hinzufügen", more: true) { open(.login(nil)) })
            l.append(Row(id: "c", icon: "ic_m_lock", title: "Code", desc: "Schützt den Erwachsenen-Ordner", value: store.pinHash.isEmpty ? "aus" : "an", more: true) { push(.code) })
            var state = "kein Gerät gefunden"
            if sync.devices > 0 { state = "\(sync.devices) Geräte"; if let t = sync.lastSync { state += " · " + t.clock } }
            l.append(Row(id: "s", icon: "ic_m_sync", title: "Jetzt abgleichen", desc: "Favoriten und Kategorien auch unterwegs, das Übrige im Heimnetz", value: state) { sync.syncNow() })
            return l
        case .code:
            return store.pinHash.isEmpty ? [Row(id: "s", icon: "ic_m_lock", title: "Code festlegen", more: true) { pin = true }]
                : [Row(id: "c", icon: "ic_m_edit", title: "Code ändern", more: true) { pin = true }]
        case .play:
            var l: [Row] = []
            l.append(Row(id: "a", icon: "ic_m_volume", title: "Bevorzugte Tonspur", value: Self.langs.first { $0.0 == lang }?.1 ?? "", more: true) { push(.audio) })
            l.append(Row(id: "u", icon: "ic_m_clock", title: "Uhrzeit bei Wiedergabe", desc: "Kleine Uhr oben rechts im Bild", toggle: d.bool(forKey: "player_clock")) { d.set(!d.bool(forKey: "player_clock"), forKey: "player_clock") })
            l.append(Row(id: "v", icon: "ic_m_reserve", title: "Vorrat bei Live-TV", desc: "Überbrückt kurze Aussetzer", value: reserve == 0 ? "aus" : "\(reserve) Sekunden", more: true) { push(.reserve) })
            return l
        case .audio:
            var l: [Row] = []
            for x in Self.langs { l.append(Row(id: x.0, title: x.1, check: x.0 == lang) { d.set(x.0, forKey: "audio_lang") }) }
            return l
        case .reserve:
            var l: [Row] = []
            for n in [0, 5, 8, 15] {
                let name = n == 0 ? "Aus" : "\(n) Sekunden", desc = n == 0 ? "Schnellstes Umschalten" : "So viel länger dauert auch das Umschalten"
                l.append(Row(id: "\(n)", title: name, desc: desc, check: n == reserve) { d.set(n, forKey: "live_reserve") })
            }
            return l
        case .record:
            var l: [Row] = []
            l.append(Row(id: "t", icon: "ic_m_share", title: "Aufnahmen teilen", desc: "Schlüssel kommt beim Abgleich von den anderen Geräten", value: store.shareToken.isEmpty ? "nicht eingerichtet" : "verbunden · \(rec.list.count) geplant oder laufend", info: true))
            let boxes = rec.recorders.map(\.name).joined(separator: ", ")
            l.append(Row(id: "r", icon: "ic_m_record", title: "Aufnahmegerät", desc: "Dorthin gehen die Aufträge von hier", value: rec.problem ?? (boxes.isEmpty ? "noch keines gefunden" : boxes), info: true))
            l.append(Row(id: "g", icon: "ic_m_device", title: "Gerätespeicher", value: free, info: true))
            return l
        case .look:
            var l: [Row] = []
            l.append(Row(id: "a", icon: "ic_m_color", title: "Farbe der Auswahl", desc: "Ausgewählte Kacheln, Zeilen und Knöpfe", value: colorName(.selection), more: true) { push(.color(.selection)) })
            l.append(Row(id: "h", icon: "ic_m_color", title: "Hintergrundfarbe", desc: "Seiten, Menüs und Infofelder", value: colorName(.background), more: true) { push(.color(.background)) })
            l.append(Row(id: "r", icon: "ic_m_frame", title: "Rahmenfarbe", desc: "Linien um Kacheln, Fenster und Felder", value: colorName(.frame), more: true) { push(.color(.frame)) })
            l.append(Row(id: "k", icon: "ic_m_tiles", title: "Kacheln", desc: "YouTube, Prime Video, Wetter, Netflix, Paramount+, Musik", more: true) { push(.tiles) })
            l.append(Row(id: "o", icon: "ic_m_weather", title: "Ort und Hintergrundbild", desc: "Bild, Wetter, Radar und Himmel", value: Place.current.name, more: true) { push(.place) })
            l.append(Row(id: "j", icon: "ic_m_season", title: "Jahreszeit", desc: "Bild auf der Startseite", value: SkyView.seasons.first { $0.0 == season }?.1 ?? "", more: true) { push(.season) })
            let on = Programme.sportsOn.map { Programme.sportKeys[$0].1 }.joined(separator: ", ")
            l.append(Row(id: "g", icon: "ic_m_tv", title: "Programmübersicht", desc: "Reiter NFL und Champions League", value: on.isEmpty ? "aus" : on, more: true) { push(.guide) })
            l.append(Row(id: "i", icon: "ic_m_moon", title: "Ruheansicht", desc: "Nur Himmel, Uhr und Temperatur", value: delay <= 0 ? "aus" : "nach " + idleText(delay), more: true) { push(.idle) })
            return l
        case .tiles:
            let off = Set((d.string(forKey: "tiles_off") ?? "").split(separator: ",").map(String.init))
            let names = [("youtube", "ic_tile_youtube", "YouTube"), ("prime", "ic_tile_prime", "Prime Video"), ("weather", "ic_m_weather", "Wetter"), ("netflix_on", "ic_tile_netflix", "Netflix"), ("paramount_on", "ic_tile_paramount", "Paramount+"), ("music", "ic_tile_music", "Musik")]
            var l: [Row] = []
            for t in names {
                l.append(Row(id: t.0, icon: t.1, title: t.2, toggle: off.contains(t.0) == t.0.hasSuffix("_on")) { d.set(off.symmetricDifference([t.0]).sorted().joined(separator: ","), forKey: "tiles_off") })
            }
            let music = d.string(forKey: "music") == "spotify" ? "Spotify" : "Amazon Music"
            l.append(Row(id: "m", icon: "ic_m_play", title: "Musikdienst", desc: "Öffnet sich über die Kachel „Musik“", value: music, more: true) { push(.music) })
            return l
        case .guide:
            let off = Programme.sportsOff
            var l: [Row] = []
            for k in Programme.sportKeys {
                l.append(Row(id: k.0, icon: "ic_m_tv", title: k.2, desc: "Reiter mit allen Live-Übertragungen", toggle: !off.contains(k.0)) { d.set(off.symmetricDifference([k.0]).sorted().joined(separator: ","), forKey: "guide_off") })
            }
            return l
        case .music:
            let now = d.string(forKey: "music") ?? "amazon"
            var l: [Row] = []
            for x in [("amazon", "Amazon Music"), ("spotify", "Spotify")] { l.append(Row(id: x.0, title: x.1, check: now == x.0) { d.set(x.0, forKey: "music") }) }
            return l
        case .season:
            var l: [Row] = []
            for x in SkyView.seasons { l.append(Row(id: x.0, title: x.1, desc: x.0 == "auto" ? "Nach Datum und Schnee" : "", check: x.0 == season) { d.set(x.0, forKey: "season") }) }
            return l
        case .idle:
            var l: [Row] = []
            for n in Self.idleTimes { l.append(Row(id: "\(n)", title: n == 0 ? "Nie" : "Nach " + idleText(n), check: n == delay) { d.set(n, forKey: "idle_delay") }) }
            return l
        case .system:
            var l: [Row] = []
            l.append(Row(id: "v", icon: "ic_m_info", title: "Version", desc: "Wiedergabe mit VLCKit von VideoLAN (LGPL 2.1), Sternbilder d3-celestial (BSD-3), Mondaufnahme NASA/GSFC/Arizona State University", value: version, info: true))
            l.append(Row(id: "i", icon: "ic_m_settings", title: "iOS-Einstellungen", desc: "Zugriff auf das lokale Netzwerk", more: true) { if let u = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(u) } })
            return l
        case .color, .place: return []
        }
    }
}

/// Ort: suchen und antippen; ohne Eingabe stehen alle Orte mit eigenem Bild und der eingestellte da
private struct PlaceChoice: View {
    let done: (Place) -> Void
    @State private var text = Demo.page == "ort" ? "Neustadt" : ""
    @State private var hits: [Place] = []
    @State private var note = ""
    @Environment(\.u) private var u
    private let now = Place.current
    /// der eingestellte Ort; aus der Suche hat derselbe Ort etwas andere Koordinaten
    private func same(_ p: Place) -> Bool { p == now || (p.scene != nil && p.scene == now.scene) }
    private var typed: String { text.trimmingCharacters(in: .whitespaces) }
    private var shown: [Place] { typed.count < 2 ? (Place.pictured.map { $0.place } + (Place.pictured.contains { same($0.place) } ? [] : [now])) : hits }

    var body: some View {
        VStack(alignment: .leading, spacing: 8 * u) {
            SearchField(text: $text, prompt: "Ort suchen …").padding(.horizontal, 16 * u)
            if !note.isEmpty { Text(note).sp(13).foregroundStyle(Look.soft).padding(.horizontal, 24 * u) }
            ScrollView { VStack(spacing: 0) { ForEach(shown, id: \.self, content: line) }.padding(.horizontal, 8 * u) }
                .scrollBounceBehavior(.basedOnSize).scrollDismissesKeyboard(.interactively)
        }
        .padding(.bottom, 10 * u).frame(maxHeight: .infinity, alignment: .top)
        .task(id: typed) {
            guard typed.count >= 2 else { hits = []; note = ""; return }
            // erst suchen, wenn kurz nichts getippt wurde
            try? await Task.sleep(for: .milliseconds(400))
            guard !Task.isCancelled else { return }
            if hits.isEmpty { note = "Suche …" }
            let l = try? await Place.search(typed)
            guard !Task.isCancelled else { return }
            hits = l ?? []
            note = l == nil ? "Ortssuche gerade nicht erreichbar" : hits.isEmpty ? "Kein Ort gefunden" : ""
        }
    }

    private func line(_ p: Place) -> some View {
        Button { done(p) } label: {
            HStack(spacing: 8 * u) {
                VStack(alignment: .leading, spacing: 0) {
                    Text(p.name).sp(16)
                    Text(p == .dresden || p.scene != nil ? "Mit eigenem Hintergrundbild" : p.region).sp(12).foregroundStyle(Color(hex: 0xB4BFD0))
                }.lineLimit(2).multilineTextAlignment(.leading)
                Spacer(minLength: 0)
                if same(p) { Icon("ic_m_check", 20) }
            }
            .padding(.horizontal, 16 * u).padding(.vertical, 7 * u).frame(minHeight: max(44, 46 * u))
        }.buttonStyle(ItemStyle())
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
