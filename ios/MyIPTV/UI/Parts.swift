import SwiftUI

struct SideEntry: Identifiable, Hashable {
    let id: String
    let title: String
    var dots: RecBoard.Dots = []
    static func == (a: Self, b: Self) -> Bool { a.id == b.id && a.title == b.title && a.dots.rawValue == b.dots.rawValue }
    func hash(into h: inout Hasher) { h.combine(id) }
}

/// Aufbau der Listenseiten (`activity_browse.xml`): links die Kategorien, rechts der Inhalt.
/// Im Hochformat stehen die Kategorien als Auswahl über dem Inhalt.
struct SplitPage<Trail: View, Tools: View, Main: View>: View {
    let title: String
    var detail = ""
    let entries: [SideEntry]
    let selected: String
    let choose: (String) -> Void
    var hide: ((SideEntry) -> Void)?
    /// „Sichtbare Kategorien“ – im Hochformat steht der Knopf in der Kategorieliste
    var manage: (() -> Void)?
    @ViewBuilder var trailing: () -> Trail
    @ViewBuilder var tools: () -> Tools
    @ViewBuilder var main: () -> Main
    @Environment(\.u) private var u
    @Environment(\.wide) private var wide

    var body: some View {
        VStack(spacing: wide ? 8 * u : 6) {
            if wide {
                PageHead(title: title, detail: detail) { trailing() }
                HStack(spacing: 16 * u) {
                    VStack(spacing: 8 * u) {
                        tools()
                        ScrollViewReader { r in
                            ScrollView {
                                LazyVStack(spacing: 2 * u) { ForEach(entries) { row($0).id($0.id) } }
                            }
                            .onAppear { r.scrollTo(selected) }
                        }
                    }
                    .padding(8 * u).frame(width: 230 * u).glass()
                    main().frame(maxWidth: .infinity, maxHeight: .infinity)
                }
            } else {
                // viele Kategorien: Auswahl steckt gleich in der Kopfzeile, sonst darunter nebeneinander
                if manage != nil || entries.count > 4 {
                    HStack(spacing: 2) {
                        BackButton()
                        CategoryBar(entries: entries, selected: selected, detail: detail, head: title, choose: choose, hide: hide, manage: manage).padding(.trailing, 2)
                        trailing()
                    }
                    tools()
                } else {
                    PageHead(title: title) { trailing() }
                    tools()
                    CategoryBar(entries: entries, selected: selected, detail: detail, choose: choose, hide: hide)
                }
                main().frame(maxWidth: .infinity, maxHeight: .infinity)
            }
        }
        .padding(.horizontal, wide ? 16 * u : 12).padding(.top, wide ? 10 * u : 4).padding(.bottom, wide ? 8 * u : 0)
    }

    private func row(_ e: SideEntry) -> some View {
        Button { choose(e.id) } label: {
            HStack(spacing: 6 * u) {
                Text(e.title).sp(15).lineLimit(2).multilineTextAlignment(.leading)
                Spacer(minLength: 0)
                RecDots(state: e.dots)
            }
            .padding(.horizontal, 12 * u).padding(.vertical, 9 * u).frame(minHeight: 40)
        }
        .buttonStyle(ItemStyle(soft: e.id == selected))
        .accessibilityAddTraits(e.id == selected ? .isSelected : [])
        .contextMenu { if let hide, !e.id.hasPrefix("__") { Button("Kategorie ausblenden", systemImage: "eye.slash") { hide(e) } } }
    }
}

struct SearchField: View {
    @Binding var text: String
    var prompt = "Suchen …"
    var focus = false
    @FocusState private var focused: Bool
    @Environment(\.u) private var u
    var body: some View {
        HStack(spacing: 6 * u) {
            Image(systemName: "magnifyingglass").font(.system(size: 14 * u)).foregroundStyle(Look.dim)
            TextField("", text: $text, prompt: Text(prompt).foregroundColor(Look.dim)).sp(15).autocorrectionDisabled().textInputAutocapitalization(.never).submitLabel(.search).focused($focused).onAppear { if focus { focused = true } }
            if !text.isEmpty { Button { text = "" } label: { Icon("ic_m_close", 16).frame(width: 30, height: 30) }.accessibilityLabel("Suche leeren") }
        }
        .padding(.horizontal, 10 * u).frame(height: Touch.side(u)).glass(10)
    }
}

struct IconButton: View {
    let icon: String, label: String
    let action: () -> Void
    @Environment(\.u) private var u
    var body: some View {
        Button(action: action) { Icon(icon, Touch.phone ? 17 : 20).frame(width: Touch.side(u), height: Touch.side(u)) }.buttonStyle(ItemStyle(soft: true)).accessibilityLabel(label)
    }
}

/// Plakate wie auf dem Fernseher: fünf Spalten, genau zwei Reihen im Bild
struct PosterGrid<ID: Hashable, Cell: View>: View {
    let count: Int
    let id: (Int) -> ID
    @ViewBuilder let cell: (Int) -> Cell
    @Environment(\.u) private var u
    @Environment(\.wide) private var wide
    var body: some View {
        GeometryReader { g in
            let n = wide ? 5 : 3, gap = 12 * u, w = (g.size.width - gap * CGFloat(n - 1)) / CGFloat(n), text = 40 * u
            let full = w * 1.5 + text, h = wide ? min(full, max((g.size.height - gap) / 2, 150)) : full
            ScrollView {
                LazyVGrid(columns: Array(repeating: GridItem(.fixed(max(20, w)), spacing: gap), count: n), spacing: gap) {
                    ForEach(Array(0..<count), id: \.self) { i in cell(i).frame(width: max(20, w), height: h).id(id(i)) }
                }
            }
            .scrollIndicators(.hidden)
        }
    }
}

struct EmptyHint: View {
    let text: String
    var retry: (() -> Void)?
    var body: some View {
        VStack(spacing: 14) {
            Text(text).sp(17).foregroundStyle(Look.soft).multilineTextAlignment(.center)
            if let retry { Button("Erneut versuchen", action: retry).buttonStyle(GlassButton()) }
        }
        .padding(24).frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

struct FavoriteMenu: View {
    let item: StreamItem
    var recent = false
    @ObservedObject private var store = Store.shared
    var body: some View {
        Button(store.isFavorite(item) ? "Aus Favoriten entfernen" : "Zu Favoriten hinzufügen", systemImage: store.isFavorite(item) ? "star.slash" : "star") { store.toggleFavorite(item) }
        if item.kind != .live, !item.folder {
            Button(store.isWatched(item) ? "Als ungesehen markieren" : "Als gesehen markieren", systemImage: "checkmark.circle") { store.setWatched(item, !store.isWatched(item)) }
        }
        if recent { Button("Aus „Zuletzt“ entfernen", systemImage: "clock.badge.xmark") { store.removeRecent(item) } }
    }
}

struct ItemGrid: View {
    let items: [StreamItem]
    var recent = false
    var body: some View {
        PosterGrid(count: items.count, id: { items[$0].favKey }) { n in
            if items.indices.contains(n) {
                let i = items[n]
                Group {
                    // M3U-Folgen haben keine Infoseite
                    if i.kind == .series, !i.folder { Button { Launcher.shared.play(items, n) } label: { Poster(item: i) } }
                    else { NavigationLink(value: i.folder ? Page.episodes(i) : Page.detail(i)) { Poster(item: i) } }
                }
                .buttonStyle(PressScale())
                .contextMenu { FavoriteMenu(item: i, recent: recent) }
            }
        }
    }
}
struct PressScale: ButtonStyle {
    func makeBody(configuration c: Configuration) -> some View { c.label.foregroundStyle(.white).opacity(c.isPressed ? 0.75 : 1).scaleEffect(c.isPressed ? 0.98 : 1) }
}

/// Senderliste mit Programm rechts. Im Querformat wie mit der Fernbedienung: erst wählen, dann ansehen.
struct ChannelList: View {
    let items: [StreamItem]
    @State private var picked = 0
    @State private var info: StreamItem?
    @State private var next: Int?
    @Environment(\.u) private var u
    @Environment(\.wide) private var wide
    var body: some View {
        if wide {
            HStack(spacing: 16 * u) {
                ScrollView {
                    LazyVStack(spacing: 2 * u) {
                        ForEach(Array(items.enumerated()), id: \.element.favKey) { n, i in
                            Button { if n != picked { picked = n } else { Launcher.shared.play(items, n) } } label: { ChannelRow(item: i) }
                                .buttonStyle(ItemStyle(on: n == picked))
                                .contextMenu { FavoriteMenu(item: i) }
                        }
                    }
                }
                .scrollIndicators(.hidden)
                if items.indices.contains(picked) { EpgPane(item: items[picked]) { Launcher.shared.play(items, picked) }.frame(width: 250 * u) }
            }
        } else {
            ScrollView {
                LazyVStack(spacing: 0) {
                    ForEach(Array(items.enumerated()), id: \.element.favKey) { n, i in
                        ChannelCard(item: i, play: { Launcher.shared.play(items, n) }, info: { info = i }).contextMenu { FavoriteMenu(item: i) }
                    }
                }
            }
            .scrollIndicators(.hidden)
            .onAppear { if Demo.page == "senderinfo" { info = items.first } }
            .sheet(item: $info, onDismiss: { if let n = next { next = nil; Launcher.shared.play(items, n) } }) { i in
                BottomSheet(heights: [.large]) { EpgPane(item: i, bare: true) { next = items.firstIndex { $0.favKey == i.favKey }; info = nil }.padding(.top, 14) }
            }
        }
    }
}

struct ChannelRow: View {
    let item: StreamItem
    @ObservedObject private var store = Store.shared
    @ObservedObject private var rec = RecBoard.shared
    @Environment(\.u) private var u
    var body: some View {
        HStack(spacing: 12 * u) {
            RemoteImage(url: item.icon, size: 200, symbol: "tv").frame(width: 64 * u, height: 44 * u)
            Text(item.displayName).sp(16).lineLimit(1)
            Spacer(minLength: 0)
            if store.isFavorite(item) { Text("★").sp(18).foregroundStyle(Color(hex: 0xFFD54F)).accessibilityLabel("Favorit") }
            RecDots(state: rec.state([item.id]), size: 9)
        }
        .foregroundStyle(.white).padding(.horizontal, 10 * u).frame(height: max(50, 56 * u))
    }
}

private struct EpgPane: View {
    let item: StreamItem
    /// im Fenster von unten: ohne eigenen Rahmen, größere Schrift
    var bare = false
    let play: () -> Void
    @State private var list: [EpgEntry]?
    @ObservedObject private var rec = RecBoard.shared
    @Environment(\.u) private var u
    var body: some View {
        VStack(alignment: .leading, spacing: 8 * u) {
            HStack { RemoteImage(url: item.icon, size: 260, symbol: "tv").frame(width: 72 * u, height: 48 * u); Text(item.displayName).sp(17, .bold).lineLimit(2) }
            ScrollView {
                VStack(alignment: .leading, spacing: 5 * u) {
                    if let l = list {
                        if l.isEmpty { Text("Kein Programm verfügbar").sp(13).foregroundStyle(Look.dim) }
                        ForEach(l.filter { $0.end > Date() }.prefix(12)) { e in
                            (Text(e.isNow ? "▶ " : "") + Text(e.timeText).monospacedDigit() + Text("  " + e.title).bold(e.isNow)).sp(bare ? 16 : 13).foregroundStyle(e.isNow ? .white : Look.soft)
                                .contentShape(.rect).contextMenu { RecordMenu(item: item, ids: [item.id], entry: e) }
                                .padding(.vertical, bare ? 5 : 0)
                            if e.isNow, !e.text.isEmpty { Text(e.text).sp(bare ? 14.5 : 12.5).foregroundStyle(Look.dim).lineLimit(8) }
                        }
                    } else { ProgressView().frame(maxWidth: .infinity).padding() }
                }.frame(maxWidth: .infinity, alignment: .leading)
            }
            HStack(spacing: 8 * u) {
                Button(action: play) { HStack { Icon("ic_m_play", 18); Text("Ansehen") }.frame(maxWidth: .infinity) }.buttonStyle(GlassButton(on: true))
                if rec.canRecord, let n = list?.first(where: \.isNow) {
                    Menu { RecordMenu(item: item, ids: [item.id], entry: n) } label: { Icon("ic_m_record", 18).foregroundStyle(Color(hex: 0xFF5A52)) }.menuStyle(.button).buttonStyle(GlassButton()).accessibilityLabel("Aufnehmen")
                }
            }
        }
        .padding(12 * u).frame(maxHeight: .infinity, alignment: .top).background { if !bare { Color.clear.glass() } }
        .task(id: item.id) {
            list = nil
            try? await Task.sleep(for: .milliseconds(200))
            if Task.isCancelled { return }
            let l = await EpgLoader.shared.load(item, limit: 20)
            if !Task.isCancelled { list = l }
        }
    }
}
