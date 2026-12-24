import SwiftUI

enum Order: String, CaseIterable {
    case added = "Zuletzt hinzugefügt", year = "Jahr", name = "A–Z", rank = "Platz"
    func label(_ k: Kind) -> String { self == .added && k == .series ? "Neue Folgen zuerst" : rawValue }
}
private let adultFolder = "__adult__"
private let recentID = "__recent__"

struct ItemFilter: Equatable, Sendable {
    var rating = 0, genre: String?, age: String?
    var active: Bool { rating > 0 || genre != nil || age != nil }
    var label: String { active ? "▼ " + [rating > 0 ? "★ ab \(rating)" : nil, genre, age].compactMap { $0 }.joined(separator: " · ") : "▽ Filter" }
    static func genres(_ s: String) -> [String] { s.split(whereSeparator: { ",/|;&".contains($0) }).map { $0.trimmingCharacters(in: .whitespaces) }.filter { $0.count > 1 } }
    func passes(_ i: StreamItem, _ known: [String: MovieInfo]) -> Bool {
        if rating > 0, (Double(i.rating.replacingOccurrences(of: ",", with: ".")) ?? 0) < Double(rating) { return false }
        let k = i.kind == .movie ? known[i.id] : nil
        if let genre, !Self.genres(i.genre.isEmpty ? k?.genre ?? "" : i.genre).contains(where: { $0.caseInsensitiveCompare(genre) == .orderedSame }) { return false }
        if let age, k?.age != age { return false }
        return true
    }
}

@MainActor
final class BrowseModel: ObservableObject {
    let kind: Kind
    @Published private(set) var categories: [Category] = []
    @Published private(set) var adult: [Category] = []
    @Published private(set) var items: [StreamItem] = []
    @Published private(set) var loading = true
    @Published private(set) var error: String?
    @Published private(set) var selected = categoryAll
    @Published var query = ""
    @Published private(set) var order = Order.added
    @Published var filter = ItemFilter()
    @Published var unlocked = false
    @Published private(set) var genres: [(String, Int)] = []
    @Published private(set) var ages: [(String, Int)] = []
    @Published private(set) var detailsDone: Double?
    private(set) var all: [Category] = []
    private var raw: [StreamItem] = []
    private let d = UserDefaults.standard

    init(_ k: Kind) { kind = k; order = saved(categoryAll); if Demo.page == "filmkat" { selected = "2" } }

    /// jede Kategorie merkt sich ihre Sortierung, neue beginnen mit der zuletzt gewählten; Ranglisten immer nach Platz
    private func saved(_ id: String) -> Order {
        if ranked(id) { return .rank }
        let v = d.string(forKey: "sort_\(kind.rawValue)_\(id)") ?? d.string(forKey: "sort_\(kind.rawValue)") ?? ""
        return Order(rawValue: v).flatMap { $0 == .rank ? nil : $0 } ?? .added
    }
    func ranked(_ id: String) -> Bool { kind != .live && (all.first { $0.id == id }?.name.range(of: "\\bTop\\s*\\d+", options: [.regularExpression, .caseInsensitive]) != nil) }
    func setOrder(_ o: Order) {
        order = o
        guard o != .rank else { return }
        d.set(o.rawValue, forKey: "sort_\(kind.rawValue)")
        d.set(o.rawValue, forKey: "sort_\(kind.rawValue)_\(selected)")
    }
    func choose(_ id: String) { query = ""; selected = id; order = saved(id) }

    var visible: [Category] { let h = Store.shared.hidden(kind).ids; return categories.filter { !h.contains($0.id) } }
    var visibleAdult: [Category] { let h = Store.shared.hidden(kind).ids; return adult.filter { !h.contains($0.id) } }

    func entries(_ rec: RecBoard) -> [SideEntry] {
        var dots: [String: RecBoard.Dots] = [:]
        if kind == .live, !rec.any.isEmpty {
            for i in raw where !i.group.isEmpty { let s = rec.state([i.id]); if !s.isEmpty { dots[i.group, default: []].formUnion(s) } }
        }
        var l = [SideEntry(id: categoryAll, title: "Alle")]
        if kind == .movie { l.append(SideEntry(id: recentID, title: "🕒 Zuletzt")) }
        l += visible.map { SideEntry(id: $0.id, title: $0.display(kind), dots: dots[$0.id] ?? []) }
        if !visibleAdult.isEmpty {
            if unlocked { l += visibleAdult.map { SideEntry(id: $0.id, title: $0.display(kind)) } } else { l.append(SideEntry(id: adultFolder, title: "🔒 Erwachsene (18+)")) }
        }
        return l
    }

    func load() async {
        guard let s = Store.shared.source else { return }
        let words = Titles.simple(query).split(separator: " ").map(String.init)
        if !words.isEmpty { try? await Task.sleep(for: .milliseconds(300)); if Task.isCancelled { return } }
        loading = true; error = nil
        defer { if !Task.isCancelled { loading = false } }
        do {
            if all.isEmpty {
                all = try await s.categories(kind)
                categories = all.filter { !$0.isAdult }; adult = all.filter(\.isAdult)
            }
            if Task.isCancelled { return }
            var l: [StreamItem]
            if words.isEmpty, selected == recentID { l = Store.shared.recent.filter { $0.kind == kind } }
            else if words.isEmpty, selected != categoryAll { l = try await s.items(kind, selected) }
            else {
                // „Alle“ und die Suche: ohne ausgeblendete Kategorien und ohne Erwachseneninhalte
                let out = Store.shared.hidden(kind).ids.union(adult.map(\.id)), every = try await s.items(kind, categoryAll)
                l = await Task.detached(priority: .userInitiated) {
                    every.filter { i in
                        guard !i.adult, !out.contains(i.group) else { return false }
                        if words.isEmpty { return true }
                        let n = Titles.simple(i.name)
                        return words.allSatisfy { n.contains($0) }
                    }
                }.value
            }
            if Task.isCancelled { return }
            raw = l
            let o = selected == recentID && words.isEmpty ? Order.added : order, k = kind, f = filter, known = f.genre != nil || f.age != nil ? await s.known() : [:]
            l = await Task.detached(priority: .userInitiated) { [l] in Self.sorted(f.active ? l.filter { f.passes($0, known) } : l, o, k) }.value
            if !Task.isCancelled { items = l }
        } catch { if !Task.isCancelled { self.error = error.plain; items = [] } }
    }

    private nonisolated static func sorted(_ l: [StreamItem], _ o: Order, _ k: Kind) -> [StreamItem] {
        if k == .live { return l }
        switch o {
        case .added: return l
        case .year: return l.map { ($0, $0.releaseYear) }.sorted { $0.1 > $1.1 }.map(\.0)
        case .name: return l.map { ($0, Titles.simple($0.displayName)) }.sorted { $0.1 < $1.1 }.map(\.0)
        case .rank: return l.map { ($0, Int(Titles.stripPrefix($0.name).prefix { $0.isNumber }) ?? 9999) }.sorted { $0.1 < $1.1 }.map(\.0)
        }
    }

    /// Genre und Freigabe stehen bei Filmen nur in den Details – für höchstens 300 angezeigte nachladen
    func loadDetails() async {
        guard let s = Store.shared.source, detailsDone == nil else { return }
        let shown = Array(raw.prefix(300))
        if kind == .movie {
            let have = await s.known(), missing = shown.filter { have[$0.id] == nil }
            if !missing.isEmpty {
                detailsDone = 0
                var n = 0
                await withTaskGroup(of: Void.self) { g in
                    var it = missing.makeIterator()
                    for _ in 0..<6 { if let i = it.next() { g.addTask { _ = try? await s.movie(i) } } }
                    while await g.next() != nil { n += 1; detailsDone = Double(n) / Double(missing.count); if let i = it.next() { g.addTask { _ = try? await s.movie(i) } } }
                }
                detailsDone = nil
            }
        }
        let known = await s.known()
        var g: [String: (String, Int)] = [:], a: [String: Int] = [:]
        for i in raw {
            let k = i.kind == .movie ? known[i.id] : nil
            for x in ItemFilter.genres(i.genre.isEmpty ? k?.genre ?? "" : i.genre) { let c = g[x.lowercased()] ?? (x, 0); g[x.lowercased()] = (c.0, c.1 + 1) }
            if let x = k?.age, !x.isEmpty { a[x, default: 0] += 1 }
        }
        genres = g.values.sorted { $0.1 > $1.1 }
        ages = a.sorted { (Int($0.key.filter(\.isNumber)) ?? 99, $0.key) < (Int($1.key.filter(\.isNumber)) ?? 99, $1.key) }.map { ($0.key, $0.value) }
    }
}

struct BrowseView: View {
    let kind: Kind
    var body: some View { Screen { BrowseBody(kind) } }
}

private struct BrowseBody: View {
    @StateObject private var m: BrowseModel
    @ObservedObject private var store = Store.shared
    @ObservedObject private var rec = RecBoard.shared
    @Environment(\.u) private var u
    @State private var editing = false
    @State private var asking = false
    @State private var filtering = false
    @State private var searching = false
    @Environment(\.wide) private var wide

    init(_ kind: Kind) { _m = StateObject(wrappedValue: BrowseModel(kind)) }
    private var key: String { "\(m.selected)|\(m.query)|\(m.order.rawValue)|\(m.filter)|\(store.hidden(m.kind).t)|\(m.selected == recentID ? store.version : 0)" }

    var body: some View {
        SplitPage(title: m.kind.title, detail: m.items.isEmpty ? "" : "\(m.items.count.formatted(.number.locale(Locale(identifier: "de_DE")))) \(m.kind == .live ? "Sender" : "Titel")", entries: m.entries(rec), selected: m.query.isEmpty ? m.selected : "",
                  choose: { $0 == adultFolder ? (asking = true) : m.choose($0) },
                  hide: { e in store.setHidden(m.kind, store.hidden(m.kind).ids.union([e.id])); if m.selected == e.id { m.choose(categoryAll) } },
                  manage: { editing = true }) {
            if !wide {
                HStack(spacing: 0) {
                    Button { searching.toggle(); if !searching { m.query = "" } } label: { HeadIcon(symbol: "magnifyingglass", label: "Suchen", on: searching) }
                    if m.kind == .live { NavigationLink(value: Page.guide) { HeadIcon(symbol: "calendar", label: "Programmübersicht") } }
                    else {
                        Menu { orders } label: { HeadIcon(symbol: "arrow.up.arrow.down", label: "Sortieren: " + m.order.label(m.kind)) }
                        Button { filtering = true; Task { await m.loadDetails() } } label: { HeadIcon(symbol: m.filter.active ? "line.3.horizontal.decrease.circle.fill" : "line.3.horizontal.decrease.circle", label: "Filter", on: m.filter.active) }
                    }
                }
            } else if m.kind != .live {
                Menu { orders } label: { chip("⇅ " + m.order.label(m.kind)) }
                Button { filtering = true; Task { await m.loadDetails() } } label: { chip(m.filter.label) }
            }
        } tools: {
            if !wide {
                if searching { SearchField(text: $m.query, prompt: m.kind == .live ? "Sender suchen …" : "Titel suchen …", focus: true) }
            } else { HStack(spacing: 6 * u) {
                SearchField(text: $m.query)
                if m.kind == .live { NavigationLink(value: Page.guide) { Icon("ic_calendar", Touch.phone ? 17 : 20).frame(width: Touch.side(u), height: Touch.side(u)) }.buttonStyle(ItemStyle(soft: true)).accessibilityLabel("Programmübersicht") }
                IconButton(icon: "ic_m_settings", label: "Sichtbare Kategorien") { editing = true }
            } }
        } main: { content }
            .task(id: key) { await m.load() }
            .task { await rec.refresh() }
            .sheet(isPresented: $editing) { CategoryEditor(kind: m.kind, all: m.all) }
            .sheet(isPresented: $asking) { PinView { m.unlocked = true } }
            .sheet(isPresented: $filtering) { FilterView(m: m) }
    }
    private var orders: some View {
        Picker("Sortieren", selection: Binding(get: { m.order }, set: { m.setOrder($0) })) {
            ForEach(Order.allCases.filter { $0 != .rank || m.ranked(m.selected) }, id: \.self) { Text($0.label(m.kind)).tag($0) }
        }
    }
    private func chip(_ t: String) -> some View { Text(t).sp(Touch.phone ? 14 : 15).lineLimit(1).foregroundStyle(.white).padding(.horizontal, 10 * u).frame(minHeight: Touch.phone ? 34 : 38).contentShape(.rect) }

    @ViewBuilder private var content: some View {
        if m.items.isEmpty {
            if m.loading { ProgressView().controlSize(.large) }
            else if let e = m.error { EmptyHint(text: e) { Task { await m.load() } } }
            else { EmptyHint(text: m.filter.active ? "Kein Eintrag passt zum Filter" : m.query.isEmpty ? "Keine Einträge" : "Nichts gefunden") }
        } else if m.kind == .live { ChannelList(items: m.items).id(m.selected + m.query) }
        else { ItemGrid(items: m.items, recent: m.selected == recentID).id(m.selected + m.order.rawValue + m.query) }
    }
}

private struct FilterView: View {
    @ObservedObject var m: BrowseModel
    var body: some View {
        SheetPage(title: "Filter") {
            List {
                Picker("Bewertung", selection: $m.filter.rating) { ForEach([0, 5, 6, 7, 8, 9], id: \.self) { Text($0 == 0 ? "Alle" : "★ ab \($0)").tag($0) } }.pickerStyle(.menu)
                if let p = m.detailsDone { ProgressView("Lade Genres und Freigaben …", value: p) } else {
                    Picker("Genre", selection: $m.filter.genre) { Text("Alle").tag(String?.none); ForEach(m.genres, id: \.0) { Text("\($0.0)  (\($0.1))").tag(String?.some($0.0)) } }.pickerStyle(.menu)
                    if m.kind == .movie { Picker("Altersfreigabe", selection: $m.filter.age) { Text("Alle").tag(String?.none); ForEach(m.ages, id: \.0) { Text("\($0.0)  (\($0.1))").tag(String?.some($0.0)) } }.pickerStyle(.menu) }
                }
                if m.filter.active { Button("Filter zurücksetzen") { m.filter = ItemFilter() } }
            }
        }
        .presentationDetents([.medium, .large])
    }
}

/// Fenster im Menü-Look, nach unten wischen schließt
struct SheetPage<C: View>: View {
    let title: String
    @ViewBuilder let content: () -> C
    @ObservedObject private var theme = Theme.shared
    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            Text(title).font(.system(size: 21, weight: .medium)).padding(EdgeInsets(top: 22, leading: 24, bottom: 6, trailing: 24))
            content().scrollContentBackground(.hidden).environment(\.defaultMinListRowHeight, 46)
        }
        .foregroundStyle(.white).tint(theme.selText)
        .presentationDragIndicator(.visible)
        .presentationBackground { LinearGradient(colors: theme.menu, startPoint: .topLeading, endPoint: .bottomTrailing).background(.black) }
    }
}

struct CategoryEditor: View {
    let kind: Kind
    let all: [Category]
    @State private var hidden: Set<String> = []
    @State private var query = ""
    private var shown: [Category] { query.isEmpty ? all : all.filter { Titles.simple($0.name).contains(Titles.simple(query)) } }

    var body: some View {
        SheetPage(title: "Sichtbare Kategorien") {
            VStack(spacing: 8) {
                HStack {
                    SearchField(text: $query, prompt: "Kategorie suchen …")
                    Button("Alle an") { hidden.subtract(shown.map(\.id)) }.buttonStyle(GlassButton())
                    Button("Alle aus") { hidden.formUnion(shown.map(\.id)) }.buttonStyle(GlassButton())
                }.padding(.horizontal, 20)
                List {
                    Section("\(all.count - hidden.intersection(all.map(\.id)).count) von \(all.count) sichtbar") {
                        ForEach(shown) { c in
                            Toggle(c.name, isOn: Binding(get: { !hidden.contains(c.id) }, set: { if $0 { hidden.remove(c.id) } else { hidden.insert(c.id) } })).tint(Look.accent)
                        }
                    }.listRowBackground(Color.white.opacity(0.07))
                }
            }
        }
        .onAppear { hidden = Store.shared.hidden(kind).ids }
        .onDisappear { if hidden != Store.shared.hidden(kind).ids { Store.shared.setHidden(kind, hidden) } }
    }
}

/// Zahlenfeld für den Code
struct PinView: View {
    var change = false
    let done: () -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var code = ""
    @State private var first = ""
    @State private var hint = ""
    @State private var checked = false
    private var new: Bool { Store.shared.pinHash.isEmpty || (change && checked) }
    init(change: Bool = false, done: @escaping () -> Void) { self.change = change; self.done = done }
    var body: some View {
        VStack(spacing: 10) {
            Text(new ? (first.isEmpty ? "Neuen Code festlegen" : "Code wiederholen") : change ? "Bisherigen Code eingeben" : "Code eingeben").font(.system(size: 19, weight: .medium))
            Text(String(repeating: "●", count: code.count) + String(repeating: "○", count: 4 - code.count)).font(.system(size: 24)).tracking(8).accessibilityLabel("\(code.count) von 4 Ziffern")
            Text(hint.isEmpty ? " " : hint).font(.footnote).foregroundStyle(.orange)
            Grid(horizontalSpacing: 8, verticalSpacing: 8) {
                ForEach([["1", "2", "3"], ["4", "5", "6"], ["7", "8", "9"], ["", "0", "⌫"]], id: \.self) { r in
                    GridRow { ForEach(r, id: \.self) { k in
                        if k.isEmpty { Color.clear.frame(width: 64, height: 44) }
                        else { Button { press(k) } label: { Text(k).font(.system(size: 20)).frame(width: 64, height: 44) }.buttonStyle(ItemStyle(soft: true)).accessibilityLabel(k == "⌫" ? "Löschen" : k) }
                    } }
                }
            }
        }
        .foregroundStyle(.white).padding(20).presentationDetents([.height(360)]).presentationDragIndicator(.visible)
        .presentationBackground { LinearGradient(colors: Theme.shared.menu, startPoint: .topLeading, endPoint: .bottomTrailing).background(.black) }
    }
    private func press(_ k: String) {
        if k == "⌫" { code = String(code.dropLast()); return }
        hint = ""; code += k
        guard code.count == 4 else { return }
        let c = code
        code = ""
        if !new {
            if !Store.shared.pinMatches(c) { hint = "Falscher Code" } else if change { checked = true } else { done(); dismiss() }
        } else if first.isEmpty { first = c }
        else if first == c { Store.shared.setPin(c); done(); dismiss() }
        else { first = ""; hint = "Die beiden Eingaben stimmen nicht überein" }
    }
}
