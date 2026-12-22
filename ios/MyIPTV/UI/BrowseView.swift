import SwiftUI

enum Order: String, CaseIterable { case added = "Zuletzt hinzugefügt", year = "Jahr", name = "A–Z" }
private let adultFolder = "__adult__"
private let recentID = "__recent__"

@MainActor
final class BrowseModel: ObservableObject {
    let kind: Kind
    @Published private(set) var categories: [Category] = []
    @Published private(set) var adult: [Category] = []
    @Published private(set) var items: [StreamItem] = []
    @Published private(set) var loading = false
    @Published private(set) var error: String?
    @Published var selected = categoryAll
    @Published var query = ""
    @Published var order: Order { didSet { UserDefaults.standard.set(order.rawValue, forKey: "sort_\(kind.rawValue)") } }
    @Published var unlocked = false
    private var allCategories: [Category] = []

    init(_ k: Kind) {
        kind = k
        order = Order(rawValue: UserDefaults.standard.string(forKey: "sort_\(k.rawValue)") ?? "") ?? (k == .live ? .added : .added)
    }

    var visible: [Category] { let h = Store.shared.hidden(kind).ids; return categories.filter { !h.contains($0.id) } }
    var visibleAdult: [Category] { let h = Store.shared.hidden(kind).ids; return adult.filter { !h.contains($0.id) } }
    func title(_ id: String) -> String {
        if id == categoryAll { return "Alle" }
        if id == recentID { return "Zuletzt gesehen" }
        return allCategories.first { $0.id == id }?.display(kind) ?? ""
    }

    func loadCategories() async {
        guard let s = Store.shared.source else { return }
        do {
            allCategories = try await s.categories(kind)
            categories = allCategories.filter { !$0.isAdult }
            adult = allCategories.filter(\.isAdult)
        } catch { self.error = error.plain }
    }

    func load() async {
        guard let s = Store.shared.source else { return }
        let words = Titles.simple(query).split(separator: " ").map(String.init)
        if !words.isEmpty { try? await Task.sleep(for: .milliseconds(300)); if Task.isCancelled { return } }
        loading = true; error = nil
        defer { if !Task.isCancelled { loading = false } }
        do {
            if allCategories.isEmpty { await loadCategories() }
            if Task.isCancelled { return }
            var l: [StreamItem]
            if words.isEmpty, selected == recentID {
                l = Store.shared.recent.filter { $0.kind == kind }
            } else if words.isEmpty, selected != categoryAll {
                l = try await s.items(kind, selected)
            } else {
                // „Alle“ und die Suche: ohne ausgeblendete Kategorien und ohne Erwachseneninhalte
                let out = Store.shared.hidden(kind).ids.union(adult.map(\.id))
                let all = try await s.items(kind, categoryAll)
                l = await Task.detached(priority: .userInitiated) {
                    all.filter { i in
                        guard !i.adult, !out.contains(i.group) else { return false }
                        if words.isEmpty { return true }
                        let n = Titles.simple(i.name)
                        return words.allSatisfy { n.contains($0) }
                    }
                }.value
            }
            if selected != recentID || !words.isEmpty {
                let o = order, k = kind
                l = await Task.detached(priority: .userInitiated) { [l] in Self.sorted(l, o, k) }.value
            }
            if !Task.isCancelled { items = l }
        } catch { if !Task.isCancelled { self.error = error.plain; items = [] } }
    }

    private nonisolated static func sorted(_ l: [StreamItem], _ o: Order, _ k: Kind) -> [StreamItem] {
        if k == .live { return o == .name ? l.sorted { $0.displayName.localizedStandardCompare($1.displayName) == .orderedAscending } : l }
        switch o {
        case .added: return l
        case .year: return l.map { ($0, $0.releaseYear) }.sorted { $0.1 > $1.1 }.map(\.0)
        case .name: return l.map { ($0, Titles.simple($0.displayName)) }.sorted { $0.1 < $1.1 }.map(\.0)
        }
    }
    var allForEditing: [Category] { allCategories }
}

struct BrowseView: View {
    @StateObject private var m: BrowseModel
    @ObservedObject private var store = Store.shared
    @Environment(\.horizontalSizeClass) private var width
    @State private var editing = false
    @State private var asking = false

    init(kind: Kind) { _m = StateObject(wrappedValue: BrowseModel(kind)) }

    private var key: String { "\(m.selected)|\(m.query)|\(m.order.rawValue)|\(store.hidden(m.kind).t)" }

    var body: some View {
        HStack(spacing: 0) {
            if width == .regular {
                categoryList.frame(width: 270).background(.black.opacity(0.18))
                Divider().overlay(.white.opacity(0.1))
            }
            content.frame(maxWidth: .infinity, maxHeight: .infinity)
        }
        .page()
        .navigationTitle(width == .regular ? m.kind.title : m.title(m.selected).isEmpty ? m.kind.title : "\(m.kind.title) · \(m.title(m.selected))")
        .navigationBarTitleDisplayMode(.inline)
        .searchable(text: $m.query, placement: .navigationBarDrawer(displayMode: .always), prompt: "\(m.kind.title) durchsuchen")
        .autocorrectionDisabled()
        .toolbar {
            if width != .regular {
                ToolbarItem(placement: .topBarTrailing) {
                    Menu { categoryMenu } label: { Image(systemName: "list.bullet") }.accessibilityLabel("Kategorien")
                }
            }
            ToolbarItem(placement: .topBarTrailing) {
                Menu {
                    Picker("Sortieren", selection: $m.order) {
                        ForEach(m.kind == .live ? [Order.added, .name] : Order.allCases, id: \.self) { Text(m.kind == .live && $0 == .added ? "Reihenfolge des Anbieters" : $0.rawValue) }
                    }
                    Button("Sichtbare Kategorien …", systemImage: "eye") { editing = true }
                } label: { Image(systemName: "line.3.horizontal.decrease.circle") }.accessibilityLabel("Sortieren und Kategorien")
            }
        }
        .task(id: key) { await m.load() }
        .sheet(isPresented: $editing) { CategoryEditor(kind: m.kind, all: m.allForEditing) }
        .sheet(isPresented: $asking) { PinView { m.unlocked = true } }
    }

    private func choose(_ id: String) { m.query = ""; m.selected = id }

    @ViewBuilder private var categoryMenu: some View {
        Picker("Kategorie", selection: Binding(get: { m.selected }, set: { choose($0) })) {
            Text("Alle").tag(categoryAll)
            Text("Zuletzt gesehen").tag(recentID)
            ForEach(m.visible) { Text($0.display(m.kind)).tag($0.id) }
            if m.unlocked { ForEach(m.visibleAdult) { Text($0.display(m.kind)).tag($0.id) } }
        }
        if !m.unlocked, !m.visibleAdult.isEmpty { Button("Erwachsene", systemImage: "lock") { asking = true } }
    }

    private var categoryList: some View {
        ScrollView {
            LazyVStack(spacing: 2) {
                row(categoryAll, "Alle", "square.grid.2x2")
                row(recentID, "Zuletzt gesehen", "clock")
                ForEach(m.visible) { c in
                    row(c.id, c.display(m.kind), nil)
                        .contextMenu { Button("Kategorie ausblenden", systemImage: "eye.slash") { store.setHidden(m.kind, store.hidden(m.kind).ids.union([c.id])); if m.selected == c.id { choose(categoryAll) } } }
                }
                if !m.visibleAdult.isEmpty {
                    if m.unlocked { ForEach(m.visibleAdult) { row($0.id, $0.display(m.kind), nil) } }
                    else { Button { asking = true } label: { label("Erwachsene", "lock", false) } }
                }
            }
            .padding(10)
        }
    }
    private func row(_ id: String, _ t: String, _ s: String?) -> some View {
        Button { choose(id) } label: { label(t, s, m.selected == id && m.query.isEmpty) }
            .accessibilityAddTraits(m.selected == id ? .isSelected : [])
    }
    private func label(_ t: String, _ s: String?, _ on: Bool) -> some View {
        HStack(spacing: 10) {
            if let s { Image(systemName: s).frame(width: 22) }
            Text(t).lineLimit(2).multilineTextAlignment(.leading)
            Spacer(minLength: 0)
        }
        .foregroundStyle(.white).padding(.horizontal, 12).frame(minHeight: 44)
        .background(on ? AnyShapeStyle(Look.accent.opacity(0.75)) : AnyShapeStyle(.clear), in: .rect(cornerRadius: 10))
        .contentShape(.rect)
    }

    @ViewBuilder private var content: some View {
        if m.items.isEmpty {
            if m.loading { ProgressView("Wird geladen …").controlSize(.large) }
            else if let e = m.error {
                ContentUnavailableView { Label(e, systemImage: "wifi.exclamationmark") } actions: { Button("Erneut versuchen") { Task { await m.load() } }.buttonStyle(.borderedProminent) }
            } else { ContentUnavailableView(m.query.isEmpty ? "Keine Einträge" : "Nichts gefunden", systemImage: "magnifyingglass") }
        } else if m.kind == .live {
            ScrollView {
                LazyVStack(spacing: 8) {
                    ForEach(Array(m.items.enumerated()), id: \.element.favKey) { n, i in ChannelRow(item: i) { Launcher.shared.play(m.items, n) } }
                }
                .padding(14)
            }
            .id(m.selected)
        } else {
            ScrollView { ItemGrid(items: m.items).padding(16) }.id(m.selected)
        }
    }
}

struct ItemGrid: View {
    let items: [StreamItem]
    @ObservedObject private var store = Store.shared
    var body: some View {
        LazyVGrid(columns: posterGrid, spacing: 16) {
            ForEach(items, id: \.favKey) { i in
                Group {
                    // M3U-Folgen haben keine Infoseite
                    if i.kind == .series, !i.folder { Button { Launcher.shared.play([i], 0) } label: { Poster(item: i) } }
                    else { NavigationLink(value: Page.detail(i)) { Poster(item: i) } }
                }
                .contextMenu {
                    Button(store.isFavorite(i) ? "Aus Favoriten entfernen" : "Zu Favoriten", systemImage: store.isFavorite(i) ? "star.slash" : "star") { store.toggleFavorite(i) }
                    if !i.folder { Button(store.isWatched(i) ? "Als ungesehen markieren" : "Als gesehen markieren", systemImage: "checkmark.circle") { store.setWatched(i, !store.isWatched(i)) } }
                }
            }
        }
    }
}

struct ChannelRow: View {
    let item: StreamItem
    let play: () -> Void
    @ObservedObject private var store = Store.shared
    @State private var epg: [EpgEntry] = []

    var body: some View {
        HStack(spacing: 0) {
            Button(action: play) {
                HStack(spacing: 14) {
                    RemoteImage(url: item.icon, size: 200, symbol: "tv").padding(6).frame(width: 66, height: 50).background(.white.opacity(0.08), in: .rect(cornerRadius: 8))
                    VStack(alignment: .leading, spacing: 3) {
                        Text(item.displayName).font(.headline).lineLimit(1)
                        if let n = epg.first(where: \.isNow) {
                            Text(n.title).font(.subheadline).foregroundStyle(.white.opacity(0.75)).lineLimit(1)
                            ProgressView(value: n.progress).tint(Look.accent)
                        }
                    }
                    Spacer(minLength: 0)
                }
                .contentShape(.rect)
            }
            .buttonStyle(.plain)
            Button { store.toggleFavorite(item) } label: { Image(systemName: store.isFavorite(item) ? "star.fill" : "star").foregroundStyle(store.isFavorite(item) ? .yellow : .white.opacity(0.45)).frame(width: 44, height: 44) }
                .accessibilityLabel(store.isFavorite(item) ? "Aus Favoriten entfernen" : "Zu Favoriten")
        }
        .foregroundStyle(.white).padding(10).glass(14)
        .task(id: item.id) {
            // beim schnellen Blättern nicht für jeden Sender anfragen
            try? await Task.sleep(for: .milliseconds(350))
            if !Task.isCancelled { epg = await EpgLoader.shared.load(item, limit: 4) }
        }
    }
}

/// höchstens sechs Programmabfragen gleichzeitig
actor EpgLoader {
    static let shared = EpgLoader()
    private var free = 6
    private var waiting: [CheckedContinuation<Void, Never>] = []
    func load(_ i: StreamItem, limit: Int) async -> [EpgEntry] {
        if free > 0 { free -= 1 } else { await withCheckedContinuation { waiting.append($0) } }
        defer { if waiting.isEmpty { free += 1 } else { waiting.removeFirst().resume() } }
        if Task.isCancelled { return [] }
        return await Store.shared.source?.epg(i, limit: limit) ?? []
    }
}

struct CategoryEditor: View {
    let kind: Kind
    let all: [Category]
    @Environment(\.dismiss) private var dismiss
    @State private var hidden: Set<String> = []
    @State private var query = ""
    private var shown: [Category] { query.isEmpty ? all : all.filter { Titles.simple($0.name).contains(Titles.simple(query)) } }

    var body: some View {
        NavigationStack {
            List {
                Section {
                    Button("\(query.isEmpty ? "Alle" : "Gefundene") einblenden") { hidden.subtract(shown.map(\.id)) }
                    Button("\(query.isEmpty ? "Alle" : "Gefundene") ausblenden") { hidden.formUnion(shown.map(\.id)) }
                } footer: { Text("Tipp: Mit der Suche lassen sich zusammengehörige Kategorien auf einmal aus- oder einblenden.") }
                Section("\(all.count - hidden.intersection(all.map(\.id)).count) von \(all.count) sichtbar") {
                    ForEach(shown) { c in
                        Toggle(c.name, isOn: Binding(get: { !hidden.contains(c.id) }, set: { if $0 { hidden.remove(c.id) } else { hidden.insert(c.id) } }))
                    }
                }
            }
            .searchable(text: $query, placement: .navigationBarDrawer(displayMode: .always), prompt: "Kategorie suchen")
            .navigationTitle("Sichtbare Kategorien").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Abbrechen") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) { Button("Sichern") { if hidden != Store.shared.hidden(kind).ids { Store.shared.setHidden(kind, hidden) }; dismiss() } }
            }
            .onAppear { hidden = Store.shared.hidden(kind).ids }
        }
    }
}

struct PinView: View {
    let done: () -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var code = ""
    @State private var first = ""
    @State private var hint = ""
    @FocusState private var focus: Bool
    private var new: Bool { Store.shared.pinHash.isEmpty }
    var body: some View {
        VStack(spacing: 18) {
            Image(systemName: "lock.fill").font(.largeTitle)
            Text(new ? (first.isEmpty ? "Neuen vierstelligen Code festlegen" : "Code wiederholen") : "Code eingeben").font(.headline)
            SecureField("Code", text: $code).keyboardType(.numberPad).multilineTextAlignment(.center).font(.title).focused($focus).frame(width: 140).textFieldStyle(.roundedBorder)
            Text(hint).foregroundStyle(.orange).font(.footnote)
        }
        .padding(30).presentationDetents([.height(300)])
        .onAppear { focus = true }
        .onChange(of: code) {
            guard code.count >= 4 else { return }
            let c = String(code.prefix(4)); code = ""; hint = ""
            if !new { if Store.shared.pinMatches(c) { done(); dismiss() } else { hint = "Falscher Code" } }
            else if first.isEmpty { first = c }
            else if first == c { Store.shared.setPin(c); done(); dismiss() }
            else { first = ""; hint = "Die beiden Eingaben stimmen nicht überein" }
        }
    }
}
