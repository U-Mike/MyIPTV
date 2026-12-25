import SwiftUI

// Bausteine nur für das iPhone im Hochformat: wenige Bedienzeilen, große Listen, Einzelheiten in Fenstern von unten.

/// Symbol in der Kopfzeile
struct HeadIcon: View {
    let symbol: String, label: String
    var on = false
    @ObservedObject private var theme = Theme.shared
    var body: some View {
        Image(systemName: symbol).font(.system(size: 15, weight: .medium)).foregroundStyle(on ? theme.selText : .white).frame(width: 34, height: 36).contentShape(.rect).accessibilityLabel(label)
    }
}

/// Auswahl der Kategorie: bis vier nebeneinander, sonst eine Zeile, die eine durchsuchbare Liste öffnet
struct CategoryBar: View {
    let entries: [SideEntry]
    let selected: String
    var detail = ""
    /// Seitentitel: steht klein unter der Kategorie, die Zeile gehört dann in den Kopf der Seite
    var head: String?
    let choose: (String) -> Void
    var hide: ((SideEntry) -> Void)?
    var manage: (() -> Void)?
    /// auch bei wenigen Einträgen als Liste
    var always = false
    /// Aufschrift, solange nichts aus der Liste gewählt ist
    var none = "Alle Kategorien"
    /// Überschrift der Liste
    var title = "Kategorien"
    /// ohne Fläche, solange etwas daneben gewählt ist
    var bare = false
    @State private var open = false
    @State private var then: (() -> Void)?
    var body: some View {
        if entries.isEmpty, head == nil { EmptyView() }
        else if entries.count <= 4, manage == nil, !always, head == nil {
            HStack(spacing: 6) {
                ForEach(entries) { e in
                    Button { choose(e.id) } label: {
                        HStack(spacing: 5) { Text(e.title).font(.system(size: 13, weight: e.id == selected ? .semibold : .regular)).lineLimit(1).minimumScaleFactor(0.8); RecDots(state: e.dots, size: 6) }
                            .foregroundStyle(.white).padding(.horizontal, 6).frame(maxWidth: .infinity, minHeight: 33)
                    }.buttonStyle(ItemStyle(soft: e.id == selected)).accessibilityAddTraits(e.id == selected ? .isSelected : [])
                }
            }
        } else {
            Button { open = true } label: {
                HStack(spacing: 6) {
                    let name = entries.first { $0.id == selected }?.title ?? (entries.isEmpty ? head ?? "" : none)
                    // lange Namen über zwei Zeilen statt abgeschnitten, dafür ohne Seitentitel
                    ViewThatFits(in: .horizontal) {
                        VStack(alignment: .leading, spacing: 0) {
                            Text(name).font(.system(size: 16, weight: bare ? .regular : .semibold))
                            if let head { Text(head + (detail.isEmpty ? "" : "  ·  " + detail)).font(.system(size: 11)).foregroundStyle(Look.soft) }
                        }.lineLimit(1)
                        Text(name).font(.system(size: 14.5, weight: .semibold)).lineLimit(2).minimumScaleFactor(0.75).multilineTextAlignment(.leading)
                    }
                    Spacer(minLength: 2)
                    Image(systemName: "chevron.down").font(.system(size: 11, weight: .semibold)).foregroundStyle(Look.soft)
                }
                .foregroundStyle(.white).padding(.horizontal, 10).frame(height: head == nil ? 38 : 42).contentShape(.rect)
            }
            .buttonStyle(.plain).onAppear { if ["kategorien", "guideliste"].contains(Demo.page) { open = true } }.background { if !bare { Color.clear.glass(10) } }.disabled(entries.isEmpty).accessibilityHint("Öffnet die Liste der Kategorien")
            // erst schließen, dann handeln – zwei Fenster gleichzeitig zeigt iOS nicht
            .sheet(isPresented: $open, onDismiss: { then?(); then = nil }) {
                CategorySheet(title: title, entries: entries, selected: selected, hide: hide, manage: manage.map { m in { then = m; open = false } }) { id in then = { choose(id) }; open = false }
            }
        }
    }
}

private struct CategorySheet: View {
    let title: String
    let entries: [SideEntry]
    let selected: String
    let hide: ((SideEntry) -> Void)?
    let manage: (() -> Void)?
    let choose: (String) -> Void
    @State private var query = ""
    @ObservedObject private var theme = Theme.shared
    private var shown: [SideEntry] { let q = Titles.simple(query); return q.isEmpty ? entries : entries.filter { Titles.simple($0.title).contains(q) } }
    var body: some View {
        SheetPage(title: title) {
            VStack(spacing: 8) {
                HStack(spacing: 8) {
                    SearchField(text: $query, prompt: title == "Kategorien" ? "Kategorie suchen …" : "Suchen …")
                    if let manage { Button("Verwalten", action: manage).buttonStyle(GlassButton()) }
                }.padding(.horizontal, 20)
                ScrollViewReader { r in
                    ScrollView {
                        LazyVStack(spacing: 0) {
                            ForEach(shown) { e in
                                Button { choose(e.id) } label: {
                                    HStack(spacing: 10) {
                                        Text(e.title).font(.system(size: 17, weight: e.id == selected ? .semibold : .regular)).multilineTextAlignment(.leading)
                                        Spacer(minLength: 0)
                                        RecDots(state: e.dots)
                                        if e.id == selected { Image(systemName: "checkmark").foregroundStyle(theme.selText) }
                                    }.foregroundStyle(.white).padding(.horizontal, 14).padding(.vertical, 8).frame(minHeight: 48)
                                }
                                .buttonStyle(ItemStyle(soft: e.id == selected)).id(e.id)
                                .contextMenu { if let hide, !e.id.hasPrefix("__") { Button("Kategorie ausblenden", systemImage: "eye.slash") { hide(e) } } }
                            }
                        }.padding(.horizontal, 10).padding(.bottom, 20)
                    }
                    .scrollDismissesKeyboard(.immediately)
                    .onAppear { r.scrollTo(selected, anchor: .center) }
                }
            }
        }.presentationDetents([.large])
    }
}

/// Zeile der Senderliste: was läuft, wie weit es ist und was danach kommt
struct ChannelCard: View {
    let item: StreamItem
    let play: () -> Void
    let info: () -> Void
    @ObservedObject private var store = Store.shared
    @ObservedObject private var rec = RecBoard.shared
    @State private var list: [EpgEntry]?
    var body: some View {
        HStack(spacing: 0) {
            Button(action: play) {
                HStack(spacing: 12) {
                    RemoteImage(url: item.icon, size: 200, symbol: "tv").frame(width: 58, height: 44)
                    VStack(alignment: .leading, spacing: 3) {
                        HStack(spacing: 6) {
                            Text(item.displayName).font(.system(size: 13)).foregroundStyle(Look.soft).lineLimit(1)
                            if store.isFavorite(item) { Text("★").font(.system(size: 12)).foregroundStyle(Color(hex: 0xFFD54F)).accessibilityLabel("Favorit") }
                            RecDots(state: rec.state([item.id]), size: 7)
                        }
                        if let n = list?.first(where: \.isNow) {
                            Text(n.title).font(.system(size: 16, weight: .medium)).lineLimit(1)
                            HStack(spacing: 8) {
                                NowBar(entry: n).frame(width: 70)
                                Text("bis \(n.end.clock)" + (list?.first { $0.start >= n.end }.map { "  ·  dann \($0.title)" } ?? "")).font(.system(size: 12)).foregroundStyle(Look.dim).lineLimit(1)
                            }
                        } else { Text(list == nil ? " " : "Kein Programm verfügbar").font(.system(size: 14)).foregroundStyle(Look.dim) }
                    }
                    Spacer(minLength: 0)
                }.padding(.leading, 6).frame(height: 74).contentShape(.rect)
            }
            .buttonStyle(ItemStyle())
            Button(action: info) { HeadIcon(symbol: "info.circle", label: "Programm von \(item.displayName)").opacity(0.75) }
        }
        .foregroundStyle(.white)
        .overlay(alignment: .bottom) { Color.white.opacity(0.09).frame(height: 1).padding(.leading, 76) }
        .task(id: item.id) {
            // beim schnellen Blättern nicht für jeden Sender anfragen
            try? await Task.sleep(for: .milliseconds(350))
            if Task.isCancelled { return }
            let l = await EpgLoader.shared.load(item, limit: 4)
            if !Task.isCancelled { list = l }
        }
    }
}
struct NowBar: View {
    let entry: EpgEntry
    var body: some View {
        GeometryReader { g in
            ZStack(alignment: .leading) {
                Capsule().fill(.white.opacity(0.18))
                Capsule().fill(Look.accent).frame(width: g.size.width * min(1, max(0, Date().timeIntervalSince(entry.start) / max(1, entry.end.timeIntervalSince(entry.start)))))
            }
        }.frame(height: 3).accessibilityHidden(true)
    }
}

/// Fenster von unten im Farbverlauf der Menüs; Meldungen erscheinen darüber
struct BottomSheet<C: View>: View {
    var heights: Set<PresentationDetent> = [.medium, .large]
    @ViewBuilder let content: () -> C
    var body: some View {
        content().foregroundStyle(.white).overlay { NoteBar() }
            .presentationDetents(heights).presentationDragIndicator(.visible)
            .presentationBackground { LinearGradient(colors: Theme.shared.menu, startPoint: .topLeading, endPoint: .bottomTrailing).background(.black) }
    }
}

/// Eine Sendung mit Beschreibung, Ansehen und Aufnehmen
struct ShowSheet: View {
    let item: StreamItem
    let ids: [String]
    let entry: EpgEntry
    let alts: () -> [RecShare.Alt]
    let play: () -> Void
    @ObservedObject private var rec = RecBoard.shared
    var body: some View {
        BottomSheet {
            VStack(alignment: .leading, spacing: 12) {
                HStack(spacing: 12) {
                    RemoteImage(url: item.icon, size: 200, symbol: "tv").frame(width: 58, height: 40)
                    Text(item.displayName).font(.system(size: 15)).foregroundStyle(Look.soft).lineLimit(1)
                }
                Text(entry.title).font(.system(size: 22, weight: .bold)).lineLimit(3)
                Text(RecBoard.day(entry.start).capitalized + ", " + entry.timeText + (entry.isNow ? "  ·  läuft" : "")).font(.system(size: 15)).foregroundStyle(Theme.shared.selText)
                if entry.isNow { NowBar(entry: entry) }
                ScrollView { Text(entry.text.isEmpty ? "Keine Beschreibung" : entry.text).font(.system(size: 16)).foregroundStyle(Look.soft).frame(maxWidth: .infinity, alignment: .leading) }
                HStack(spacing: 10) {
                    SymbolKey(symbol: "play.fill", label: "Sender ansehen", on: true, action: play)
                    if rec.canRecord, entry.end > Date() {
                        Menu { RecordMenu(item: item, ids: ids, entry: entry, alts: alts) } label: { SymbolKey.face("record.circle").foregroundStyle(Color(hex: 0xFF5A52)) }.menuStyle(.button).buttonStyle(GlassButton()).accessibilityLabel("Aufnehmen")
                    }
                }
            }.padding(EdgeInsets(top: 26, leading: 20, bottom: 12, trailing: 20))
        }
    }
}

/// Knopf nur mit Symbol (Nutzerwunsch: auf dem iPhone Symbole statt Text)
struct SymbolKey: View {
    let symbol, label: String
    var on = false
    let action: () -> Void
    var body: some View { Button(action: action) { Self.face(symbol) }.buttonStyle(GlassButton(on: on)).accessibilityLabel(label) }
    static func face(_ s: String) -> some View { Image(systemName: s).font(.system(size: 17, weight: .medium)).frame(maxWidth: .infinity, minHeight: 24) }
}
