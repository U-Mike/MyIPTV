import SwiftUI

/// Eine Zeile der Programmübersicht: Sender mit allen Fassungen; in den Sport-Reitern mit den Übertragungen eines Tages
struct GuideRow: Identifiable {
    let id: String
    var day = ""
    var variants: [StreamItem] = []
    var hits: [EpgEntry]?
    var ids: [String] { variants.map(\.id) }
}

@MainActor
final class GuideModel: ObservableObject {
    struct Found { let entry: EpgEntry; let variants: [StreamItem] }
    @Published private(set) var categories: [Category] = []
    @Published private(set) var rows: [GuideRow] = []
    @Published private(set) var epg: [String: [EpgEntry]] = [:]
    @Published private(set) var loading = true
    @Published private(set) var error: String?
    @Published private(set) var status = ""
    @Published var tab = Demo.tab

    private var shown: Set<String> = []
    private var every: [String: [StreamItem]]?
    private var mains: [String: [StreamItem]] = [:]
    /// alle Treffer der Sport-Reiter, auch doppelte – für die Ausweichsender
    private var hitsOf: [Int: [Found]] = [:]
    private var found: [Int: [Found]] = [:]
    private var done: Set<Int> = []
    private var scan: Task<Void, Never>?
    private static let deCal: Calendar = { var c = Calendar(identifier: .gregorian); c.timeZone = TimeZone(identifier: "Europe/Berlin")!; return c }()

    func open() async {
        guard categories.isEmpty, let s = Store.shared.source else { return }
        do {
            let h = Store.shared.hidden(.live).ids
            categories = try await s.categories(.live).filter { !h.contains($0.id) && !$0.isAdult }
            shown = Set(categories.map(\.id))
        } catch { self.error = error.plain; loading = false }
    }

    func select() async {
        scan?.cancel()
        error = nil; status = ""
        guard !categories.isEmpty, let s = Store.shared.source else { return }
        loading = true; rows = []
        do {
            if every == nil { try await prepare(s) }
            if Task.isCancelled { return }
            if let n = sport { loading = false; publish(n); let t = Task { await search(n) }; scan = t; await withTaskCancellationHandler { await t.value } onCancel: { t.cancel() }; return }
            let ok = shown, all = every ?? [:]
            var l = try await s.items(.live, tab)
            // „Alle“: nur Sender aus sichtbaren Kategorien
            if tab == categoryAll { l = l.filter { !$0.adult && ok.contains($0.group) } }
            let list = l
            rows = await Task.detached(priority: .userInitiated) {
                var seen: Set<String> = [], order: [String] = [], own: [String: [StreamItem]] = [:]
                for i in list where !Programme.isSeparator(i.name) {
                    let k = Programme.key(i.name), key = k.isEmpty ? i.id : k
                    if seen.insert(key).inserted { order.append(key) }
                    own[key, default: []].append(i)
                }
                return order.map { k in
                    let mine = (own[k] ?? []).sorted { Programme.rank($0.name) < Programme.rank($1.name) }, has = Set(mine.map(\.id))
                    return GuideRow(id: mine[0].id, variants: mine + (all[k] ?? []).filter { !has.contains($0.id) })
                }
            }.value
            loading = false
        } catch { if !Task.isCancelled { self.error = error.plain; loading = false } }
    }
    var sport: Int? { tab.hasPrefix("sport") ? Int(tab.dropFirst(5)) : nil }

    /// alle Sender nach Namen zusammenfassen, dazu Regionalfassungen ihrem Hauptsender zuordnen
    private func prepare(_ s: any Source) async throws {
        let l = try await s.items(.live, categoryAll), ok = shown
        let r = await Task.detached(priority: .userInitiated) { () -> ([String: [StreamItem]], [String: [StreamItem]]) in
            var m: [String: [StreamItem]] = [:]
            for i in l where !i.adult && ok.contains(i.group) && !Programme.isSeparator(i.name) { let k = Programme.key(i.name); if !k.isEmpty { m[k, default: []].append(i) } }
            for k in m.keys { m[k]!.sort { Programme.rank($0.name) < Programme.rank($1.name) } }
            var main: [String: [StreamItem]] = [:]
            for (k, v) in m where Programme.isRegional(v[0].name) { let b = Programme.mainKey(v[0].name); if b != k, let x = m[b] { main[k] = x } }
            return (m, main)
        }.value
        every = r.0; mains = r.1
    }

    /// Programm für eine Zeile: Fassungen der Reihe nach, dann das öffentliche
    func ensure(_ r: GuideRow) async {
        guard let f = r.variants.first, epg[f.id] == nil else { return }
        for v in r.variants.prefix(4) {
            let l = await EpgLoader.shared.load(v, limit: 40, fallback: false)
            if Task.isCancelled { return }
            if l.contains(where: { $0.end > Date() }) { epg[f.id] = l; return }
        }
        let l = await PublicEpg.shared.epg(f.name)
        if !Task.isCancelled { epg[f.id] = l }
    }

    // MARK: Sport-Reiter

    private func search(_ n: Int) async {
        guard !done.contains(n), let all = every else { return }
        let s = Programme.sports[n], names = Dictionary(categories.map { ($0.id, $0.name) }) { a, _ in a }
        let list = await Task.detached(priority: .userInitiated) { () -> [[StreamItem]] in
            var out: [(Int, [StreamItem])] = []
            for v in all.values where !v.contains(where: { Programme.has(Programme.gamePass, $0.name) }) {
                let named = v.contains { s.named($0.name) }
                guard named || v.contains(where: { Programme.has(s.broadcaster, $0.name) || Programme.has(s.category, names[$0.group] ?? "") }) else { continue }
                out.append((named ? 0 : v.contains { Programme.has(s.main, $0.name) } ? 1 : 2, v))
            }
            return out.sorted { ($0.0, $0.1[0].name) < ($1.0, $1.1[0].name) }.prefix(400).map(\.1)
        }.value
        found[n] = []; hitsOf[n] = []
        var checked = 0
        await withTaskGroup(of: ([StreamItem], [EpgEntry], [EpgEntry]).self) { g in
            var it = list.makeIterator()
            func more() { if !Task.isCancelled, let v = it.next() { g.addTask { let r = await Self.check(s, v); return (v, r.hits, r.all) } } }
            for _ in 0..<10 { more() }
            while let (v, hits, all) = await g.next() {
                checked += 1
                if Task.isCancelled { break }
                if !hits.isEmpty { add(n, s, hits, all, v) } else if epg[v[0].id] == nil, !all.isEmpty { epg[v[0].id] = all }
                if checked % 10 == 0 || !hits.isEmpty { publish(n); status = "\(count(n))  ·  Suche läuft … (\(checked) von \(list.count))" }
                more()
            }
        }
        if Task.isCancelled { return }
        done.insert(n); publish(n)
        status = found[n]!.isEmpty ? "Keine \(s.noun)-Live-Übertragungen im Programm gefunden" : count(n)
    }
    private func count(_ n: Int) -> String {
        let l = found[n] ?? [], days = Set(l.map { Self.deCal.startOfDay(for: $0.entry.start) }).count
        return (l.count == 1 ? "1 Live-Übertragung" : "\(l.count) Live-Übertragungen") + (days > 1 ? " an \(days) Tagen" : "")
    }

    /// Live-Übertragungen auf einem Sender – laufende und kommende, an allen Tagen mit Programm
    private nonisolated static func check(_ s: Programme.Sport, _ v: [StreamItem]) async -> (hits: [EpgEntry], all: [EpgEntry]) {
        let named = v.contains { s.named($0.name) }
        // Event-Sender: Spiel und Anstoß stehen im Namen
        if named, let t = Programme.eventStart(v[0].name) {
            guard t.addingTimeInterval(s.length) > Date() else { return ([], []) }
            let e = EpgEntry(title: Programme.eventTitle(v[0].name), text: "Live-Übertragung (Zeit laut Sendername)", start: t, end: t.addingTimeInterval(s.length))
            return ([e], [e])
        }
        func hits(_ l: [EpgEntry]) -> [EpgEntry] { l.filter { $0.end > Date() && (named || s.content($0)) && s.live($0) && !Programme.has(Programme.gamePass, $0.title) } }
        let deep = named || v.contains { Programme.has(s.main, $0.name) }
        for i in v.prefix(3) {
            var l = await EpgLoader.shared.load(i, limit: deep ? 400 : 40, fallback: false)
            if Task.isCancelled { return ([], []) }
            guard l.contains(where: { $0.end > Date() }) else { continue }
            if !deep, l.contains(where: s.content) { let more = await EpgLoader.shared.load(i, limit: 400, fallback: false); if more.count > l.count { l = more } }
            return (hits(l), l)
        }
        let l = await PublicEpg.shared.epg(v[0].name, days: named ? 14 : 2)
        return (hits(l), l)
    }

    private func add(_ n: Int, _ s: Programme.Sport, _ hits: [EpgEntry], _ all: [EpgEntry], _ v: [StreamItem]) {
        hitsOf[n, default: []] += hits.map { Found(entry: $0, variants: v) }
        // Regionalfassung (RTL Bayern) steht unter dem Hauptsender (RTL)
        let to = mains[Programme.key(v[0].name)] ?? v, id = to[0].id, name = v[0].name, event = Programme.eventStart(name) != nil
        if epg[id] == nil { epg[id] = to[0].id == v[0].id ? all : hits }
        func key(_ f: Found) -> String {
            let x = f.variants[0].name
            return Programme.eventStart(x) != nil ? Programme.gameKey(x, s) + "|\(Self.deCal.startOfDay(for: f.entry.start))" : f.entry.title.lowercased().filter { $0.isLetter || $0.isNumber } + "|\(f.entry.start)"
        }
        var l = found[n] ?? []
        for h in hits {
            let f = Found(entry: h, variants: to), k = event ? Programme.gameKey(name, s) + "|\(Self.deCal.startOfDay(for: h.start))" : key(f)
            let old = l.firstIndex { key($0) == k }
            if l.indices.contains(where: { $0 != old && l[$0].variants[0].id == id && l[$0].entry.start < h.end && h.start < l[$0].entry.end }) { continue }
            if let old { if Programme.showRank(to[0].name) >= Programme.showRank(l[old].variants[0].name) { continue }; l.remove(at: old) }
            l.append(f)
        }
        found[n] = l.sorted { $0.entry.start < $1.entry.start }
    }

    /// Ausweichsender: andere Fassungen, dann andere Sender mit demselben Spiel, dann Regionalfassung bzw. Hauptsender
    func alternatives(_ r: GuideRow, _ e: EpgEntry) -> [RecShare.Alt] {
        guard let chosen = r.variants.first else { return [] }
        var out: [RecShare.Alt] = []
        func add(_ v: [StreamItem], _ max: Int) {
            var n = 0
            for i in v where n < max && out.count < 6 {
                if i.id == chosen.id || out.contains(where: { $0.sid == i.id }) || Programme.has(Programme.gamePass, i.name) { continue }
                out.append(RecShare.Alt(sid: i.id, name: i.displayName)); n += 1
            }
        }
        func show(_ f: Found) -> SameGame.Show { SameGame.Show(channel: f.variants[0].name, title: f.entry.title, text: f.entry.text, start: f.entry.start) }
        add(r.variants, 2)
        let own = Set(r.ids), me = show(Found(entry: e, variants: r.variants))
        var games: [Found] = []
        for (n, l) in hitsOf {
            let s = Programme.sports[n]
            guard s.content(e) || r.variants.contains(where: { s.named($0.name) }) else { continue }
            let shows = l.map(show)
            for (i, f) in l.enumerated() where !f.variants.contains(where: { own.contains($0.id) }) && SameGame.same(me, shows[i], s.teams, shows) { games.append(f) }
        }
        for f in games.sorted(by: { Programme.showRank($0.variants[0].name) < Programme.showRank($1.variants[0].name) }) { add(f.variants, 2) }
        let key = Programme.key(chosen.name)
        if let main = mains[key] { add(main, 2) }
        for (k, v) in mains.sorted(by: { $0.key < $1.key }) where v.first.map({ Programme.key($0.name) }) == key { if let l = every?[k] { add(l, 1) } }
        add(r.variants, 6)
        return out
    }

    /// je Tag eine Überschrift, darunter je Sender eine Zeile mit seinen Übertragungen
    private func publish(_ n: Int) {
        guard sport == n else { return }
        let f = DateFormatter(); f.locale = Locale(identifier: "de_DE"); f.timeZone = Self.deCal.timeZone
        var out: [GuideRow] = []
        let days = Dictionary(grouping: found[n] ?? []) { Self.deCal.startOfDay(for: $0.entry.start) }
        for day in days.keys.sorted() {
            let l = days[day]!, off = Self.deCal.dateComponents([.day], from: Self.deCal.startOfDay(for: Date()), to: day).day ?? 0
            f.dateFormat = "EEEE, dd.MM."
            let word = [-1: "Gestern · ", 0: "Heute · ", 1: "Morgen · "][off] ?? ""
            out.append(GuideRow(id: "tag\(day)", day: word + f.string(from: day) + "   " + (l.count == 1 ? "1 Live-Übertragung" : "\(l.count) Live-Übertragungen")))
            var order: [String] = []
            for x in l where !order.contains(x.variants[0].id) { order.append(x.variants[0].id) }
            for id in order { let same = l.filter { $0.variants[0].id == id }; out.append(GuideRow(id: "\(id)|\(day)", variants: same[0].variants, hits: same.map(\.entry))) }
        }
        rows = out
        if done.contains(n) { status = out.isEmpty ? "Keine \(Programme.sports[n].noun)-Live-Übertragungen im Programm gefunden" : count(n) }
    }
}

struct GuideView: View { var body: some View { Screen { GuideBody() } } }

/// Programmübersicht nach `activity_guide.xml`: Infofeld, Reiter, Zeitleiste, Raster über drei Stunden
private struct GuideBody: View {
    @StateObject private var m = GuideModel()
    @ObservedObject private var rec = RecBoard.shared
    @ObservedObject private var theme = Theme.shared
    @State private var start = GuideBody.half()
    @State private var base: Date?
    @State private var picked: (row: GuideRow, entry: EpgEntry?)?
    @State private var tick = Date()
    @State private var next: GuideRow?
    @State private var at: Date?
    @Environment(\.u) private var u
    @Environment(\.wide) private var wide
    @Environment(\.dismiss) private var dismiss

    private static func half() -> Date { Date(timeIntervalSince1970: floor(Date().timeIntervalSince1970 / 1800) * 1800) }
    private var window: Double { (wide ? 180 : 90) * 60 }
    private var side: CGFloat { (wide ? 165 : 104) * u }
    private var high: CGFloat { wide ? 62 * u : 60 }

    var body: some View {
        VStack(alignment: .leading, spacing: 6 * u) {
            if wide { info; tabs; if m.sport == nil { times } } else { phoneHead }
            if let e = m.error { EmptyHint(text: e) }
            else if m.loading { ProgressView().controlSize(.large).frame(maxWidth: .infinity, maxHeight: .infinity) }
            else if wide { table } else { phoneList }
        }
        .sheet(isPresented: Binding(get: { !wide && picked?.entry != nil }, set: { if !$0, !wide { picked = nil } }), onDismiss: { if let r = next { next = nil; play(r) } }) {
            if let p = picked, let e = p.entry, let i = p.row.variants.first {
                ShowSheet(item: i, ids: p.row.ids, entry: e, alts: { m.alternatives(p.row, e) }) { next = p.row; picked = nil }
            }
        }
        .padding(.horizontal, wide ? 16 * u : 10).padding(.top, wide ? 10 * u : 4)
        .task { await m.open(); await rec.refresh() }
        .task(id: "\(m.tab)|\(m.categories.count)") { start = Self.half(); at = nil; picked = nil; await m.select() }
        .task {
            guard Demo.page == "sendung" else { return }
            try? await Task.sleep(for: .seconds(4))
            if let r = m.rows.first, let e = m.epg[r.variants.first?.id ?? ""]?.first(where: \.isNow) { picked = (r, e) }
        }
        .task { while !Task.isCancelled { try? await Task.sleep(for: .seconds(30)); tick = Date() } }
    }

    // MARK: iPhone im Hochformat – Liste „läuft / danach“ statt Raster

    private var phoneHead: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 2) {
                BackButton()
                ForEach(Programme.sportsOn, id: \.self) { n in tab("sport\(n)", Programme.sports[n].label) }
                // bei NFL und CL steht hier „Alle“, in der Liste ist dann nichts angehakt (Nutzerwunsch)
                CategoryBar(entries: [SideEntry(id: categoryAll, title: "Alle")] + m.categories.map { SideEntry(id: $0.id, title: $0.display(.live)) },
                            selected: m.sport == nil ? m.tab : "", choose: { m.tab = $0 }, always: true, none: "Alle", title: "Sender", bare: m.sport != nil).padding(.leading, 4)
            }
            if m.sport == nil {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 6) {
                        chip("Jetzt", nil)
                        ForEach(moments, id: \.1) { chip($0.0, $0.1) }
                    }
                }
            } else if !m.status.isEmpty { Text(m.status).font(.system(size: 13)).foregroundStyle(Look.soft) }
        }
    }
    private func chip(_ t: String, _ d: Date?) -> some View {
        Button { at = d } label: { Text(t).font(.system(size: 13, weight: at == d ? .semibold : .regular)).foregroundStyle(.white).padding(.horizontal, 10).frame(height: 32) }
            .buttonStyle(ItemStyle(soft: at == d)).accessibilityAddTraits(at == d ? .isSelected : [])
    }
    /// 20:15 und 22:00 Uhr heute, danach 20:15 Uhr der nächsten Tage
    private var moments: [(String, Date)] {
        let c = Calendar.current, f = DateFormatter(); f.locale = Locale(identifier: "de_DE"); f.dateFormat = "EE"
        var out: [(String, Date)] = []
        for (h, n) in [(20, 15), (22, 0)] { if let d = c.date(bySettingHour: h, minute: n, second: 0, of: tick), d > tick { out.append((d.clock, d)) } }
        for i in 1...6 { if let t = c.date(byAdding: .day, value: i, to: tick), let d = c.date(bySettingHour: 20, minute: 15, second: 0, of: t) { out.append(((i == 1 ? "Morgen" : f.string(from: d)) + " 20:15", d)) } }
        return out
    }

    private var phoneList: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 8) {
                ForEach(m.rows) { r in
                    if !r.day.isEmpty { Text(r.day).font(.system(size: 15, weight: .bold)).foregroundStyle(theme.selText).lineLimit(1).minimumScaleFactor(0.8).padding(.top, 8) }
                    else {
                        VStack(alignment: .leading, spacing: 0) {
                            Button { play(r) } label: {
                                HStack(spacing: 10) {
                                    RemoteImage(url: r.variants.first?.icon ?? "", size: 160, symbol: "tv").frame(width: 42, height: 30)
                                    Text(r.variants.first?.displayName ?? "").font(.system(size: 15, weight: .semibold)).lineLimit(1)
                                    Spacer(minLength: 0)
                                    RecDots(state: dots(r), size: 7)
                                    Image(systemName: "play.fill").font(.system(size: 12)).foregroundStyle(Look.soft)
                                }.foregroundStyle(.white).padding(.horizontal, 10).frame(height: 42).contentShape(.rect)
                            }.buttonStyle(ItemStyle()).accessibilityHint("Sender ansehen")
                            if let h = r.hits { ForEach(h) { phoneShow(r, $0, main: true) } }
                            else if let l = m.epg[r.variants.first?.id ?? ""] {
                                let s = Array(l.filter { $0.end > (at ?? tick) }.prefix(3))
                                if s.isEmpty { Text("Kein Programm für diese Zeit").font(.system(size: 14)).foregroundStyle(Look.dim).padding(EdgeInsets(top: 2, leading: 10, bottom: 12, trailing: 10)) }
                                ForEach(s) { e in phoneShow(r, e, main: e.start == s[0].start) }
                            } else { Text("…").foregroundStyle(Look.dim).padding(EdgeInsets(top: 2, leading: 10, bottom: 12, trailing: 10)) }
                        }
                        .padding(.bottom, 4).background(.white.opacity(0.07), in: .rect(cornerRadius: 12))
                        .task(id: r.id) { if r.hits == nil { await m.ensure(r) } }
                    }
                }
            }.padding(.bottom, 20)
        }.scrollIndicators(.hidden)
    }
    private func phoneShow(_ r: GuideRow, _ e: EpgEntry, main: Bool) -> some View {
        Button { picked = (r, e) } label: {
            VStack(alignment: .leading, spacing: 4) {
                HStack(alignment: .firstTextBaseline, spacing: 10) {
                    Text(e.start.clock).font(.system(size: 14)).monospacedDigit().foregroundStyle(main ? theme.selText : Look.dim).frame(width: 42, alignment: .leading)
                    Text(e.title).font(.system(size: main ? 16 : 14, weight: main ? .medium : .regular)).foregroundStyle(main ? .white : Look.soft).lineLimit(r.hits == nil ? 1 : 2).multilineTextAlignment(.leading)
                    Spacer(minLength: 0)
                    RecDots(state: rec.state(r.ids, e), size: 7)
                }
                if e.isNow { NowBar(entry: e).padding(.leading, 52) }
            }.padding(.horizontal, 10).padding(.vertical, main ? 8 : 6).contentShape(.rect)
        }
        .buttonStyle(ItemStyle()).contextMenu { menu(r, e) }.accessibilityLabel("\(e.title), \(e.timeText)")
    }

    private var info: some View {
        HStack(alignment: .top, spacing: 6 * u) {
            Button { dismiss() } label: { Icon("ic_m_more", 26).rotationEffect(.degrees(180)).frame(width: 40, height: 40).contentShape(.rect) }.accessibilityLabel("Zurück")
            VStack(alignment: .leading, spacing: 2 * u) {
                Text(picked?.entry?.title ?? picked?.row.variants.first?.displayName ?? "Programmübersicht").sp(wide ? 23 : 19, .bold).lineLimit(1)
                Text(line).sp(wide ? 16 : 13.5).foregroundStyle(Color(hex: 0x8FB8FF)).lineLimit(1)
                Text(picked?.entry?.text ?? "").sp(wide ? 15 : 13).foregroundStyle(Look.dim).lineLimit(2)
            }
            Spacer(minLength: 0)
            if let p = picked, let e = p.entry, rec.canRecord, e.end > Date() {
                Menu { menu(p.row, e) } label: { HStack { Icon("ic_m_record", 18).foregroundStyle(Color(hex: 0xFF5A52)); if wide { Text("Aufnehmen") } } }.menuStyle(.button).buttonStyle(GlassButton()).accessibilityLabel("Aufnehmen")
            }
            if let p = picked { Button { play(p.row) } label: { HStack { Icon("ic_m_play", 18); if wide { Text("Ansehen") } } }.buttonStyle(GlassButton(on: true)).accessibilityLabel("Sender ansehen") }
        }
        .padding(8 * u).frame(height: (wide ? 104 : 100) * u, alignment: .top).frame(maxWidth: .infinity).glass()
    }
    @ViewBuilder private func menu(_ r: GuideRow, _ e: EpgEntry) -> some View { if let i = r.variants.first { RecordMenu(item: i, ids: r.ids, entry: e, alts: { m.alternatives(r, e) }) } }
    private var line: String {
        guard let p = picked else { return m.status }
        guard let e = p.entry else { return "Kein Programm verfügbar" }
        let f = DateFormatter(); f.locale = Locale(identifier: "de_DE"); f.dateFormat = "EE dd.MM."
        return [p.row.variants.first?.displayName ?? "", (Calendar.current.isDateInToday(e.start) ? "" : f.string(from: e.start) + " ") + e.timeText, e.isNow ? "läuft" : ""].filter { !$0.isEmpty }.joined(separator: "  ·  ")
    }

    private var tabs: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            LazyHStack(spacing: 6 * u) {
                ForEach(Programme.sportsOn, id: \.self) { tab("sport\($0)", Programme.sports[$0].label) }
                // hochkant gewählt, dann gedreht
                if m.tab == categoryAll || Programme.sportsOn.isEmpty { tab(categoryAll, "Alle") }
                ForEach(m.categories) { tab($0.id, $0.display(.live)) }
            }
        }.frame(height: max(38, 38 * u))
    }
    private func tab(_ id: String, _ t: String) -> some View {
        Button { m.tab = id } label: { Text(t).sp(wide ? 17 : 13.5, id == m.tab ? .bold : .regular).lineLimit(1).fixedSize().padding(.horizontal, (wide ? 12 : 7) * u).frame(height: wide ? max(38, 36 * u) : 36) }.buttonStyle(ItemStyle(soft: id == m.tab)).accessibilityAddTraits(id == m.tab ? .isSelected : [])
    }

    private func x(_ d: Date, _ w: CGFloat) -> CGFloat { CGFloat(d.timeIntervalSince(start) / window) * w }

    private var times: some View {
        GeometryReader { g in
            let w = g.size.width - side - 3 * u, first = ceil(start.timeIntervalSince1970 / 1800) * 1800
            ZStack(alignment: .topLeading) {
                Text(day(start)).sp(13).foregroundStyle(Look.dim).frame(width: side, height: 26 * u, alignment: .leading)
                ForEach(0..<Int(window / 1800) + 1, id: \.self) { n in
                    let t = Date(timeIntervalSince1970: first + Double(n) * 1800), p = x(t, w)
                    if p > -1, p < w - 20 { Text(t.clock).sp(wide ? 15 : 12.5).monospacedDigit().foregroundStyle(Look.soft).offset(x: side + 3 * u + p) }
                }
            }
        }.frame(height: 24 * u).clipped()
    }
    private func day(_ d: Date) -> String {
        if Calendar.current.isDateInToday(d) { return "Heute" }
        let f = DateFormatter(); f.locale = Locale(identifier: "de_DE"); f.dateFormat = "EE dd.MM."; return f.string(from: d)
    }

    private var table: some View {
        GeometryReader { g in
            let w = g.size.width - side - 3 * u
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 3 * u) {
                    ForEach(m.rows) { r in
                        if !r.day.isEmpty { Text(r.day).sp(16, .bold).foregroundStyle(theme.selText).padding(.top, 8 * u).frame(height: 34 * u) }
                        else {
                            HStack(spacing: 3 * u) {
                                name(r)
                                if let h = r.hits { sport(r, h, w) } else { programme(r, w) }
                            }
                            .frame(height: high)
                            .task(id: r.id) { if r.hits == nil { await m.ensure(r) } }
                        }
                    }
                }
            }
            .scrollIndicators(.hidden)
            .overlay(alignment: .topLeading) {
                let p = x(tick, w)
                if m.sport == nil, p > 0, p < w { Rectangle().fill(Color(hex: 0xFF6B6B, 0.6)).frame(width: 2 * u).offset(x: side + 3 * u + p).allowsHitTesting(false) }
            }
            .simultaneousGesture(DragGesture(minimumDistance: 14).onChanged { v in
                guard m.sport == nil, v.startLocation.x > 24, base != nil || abs(v.translation.width) > abs(v.translation.height) * 1.5 else { return }
                if base == nil { base = start }
                start = limit(base!.addingTimeInterval(-Double(v.translation.width / w) * window))
            }.onEnded { v in
                guard let b = base else { return }
                base = nil
                let t = b.addingTimeInterval(-Double(v.predictedEndTranslation.width / w) * window).timeIntervalSince1970
                withAnimation(.easeOut(duration: 0.35)) { start = limit(Date(timeIntervalSince1970: (t / 1800).rounded() * 1800)) }
            })
        }
    }
    private func limit(_ d: Date) -> Date { min(max(d, Self.half()), Self.half().addingTimeInterval(7 * 86400)) }

    private func name(_ r: GuideRow) -> some View {
        Button { play(r) } label: {
            HStack(spacing: 6 * u) {
                if wide { RemoteImage(url: r.variants.first?.icon ?? "", size: 160, symbol: "tv").frame(width: 44 * u, height: 34 * u) }
                Text(r.variants.first?.displayName ?? "").sp(wide ? 15 : 12.5, .medium).lineLimit(2).multilineTextAlignment(.leading).minimumScaleFactor(0.85)
                Spacer(minLength: 0)
                RecDots(state: dots(r), size: 7)
            }
            .padding(.horizontal, 8 * u).frame(width: side, height: high)
        }
        .buttonStyle(Cell(fill: .white.opacity(0.2), on: false)).contextMenu { if let i = r.variants.first { FavoriteMenu(item: i) } }
    }
    private func dots(_ r: GuideRow) -> RecBoard.Dots {
        if let h = r.hits { return h.reduce(into: RecBoard.Dots()) { $0.formUnion(rec.state(r.ids, $1)) } }
        return rec.state(r.variants.filter { $0.group == m.tab }.map(\.id))
    }

    private func isOn(_ r: GuideRow, _ e: EpgEntry) -> Bool { picked?.row.id == r.id && picked?.entry?.start == e.start }
    /// erst wählen (oben steht die Beschreibung), noch einmal tippen sieht den Sender an
    private func tap(_ r: GuideRow, _ e: EpgEntry) { if isOn(r, e) { play(r) } else { picked = (r, e) } }
    private func play(_ r: GuideRow) {
        var q: [StreamItem] = [], seen: Set<String> = []
        for x in m.rows { if let i = x.variants.first, seen.insert(i.id).inserted { q.append(i) } }
        if let n = q.firstIndex(where: { $0.id == r.variants.first?.id }) { Launcher.shared.play(q, n) }
    }

    @ViewBuilder private func programme(_ r: GuideRow, _ w: CGFloat) -> some View {
        let l = m.epg[r.variants.first?.id ?? ""], end = start.addingTimeInterval(window)
        ZStack(alignment: .topLeading) {
            Color.white.opacity(0.03)
            if let l {
                let s = l.filter { $0.end > start && $0.start < end }
                if s.isEmpty { Text("Kein Programm verfügbar").sp(14).foregroundStyle(Look.dim).padding(.leading, 10 * u).frame(height: high) }
                ForEach(s) { e in
                    let a = max(0, x(e.start, w)), b = min(w, x(e.end, w)), on = isOn(r, e)
                    Button { tap(r, e) } label: { cell(e, (b - a) > 46 * u, rec.state(r.ids, e)).frame(width: max(2, b - a - 3 * u), height: high, alignment: .leading).clipped() }
                        .buttonStyle(Cell(fill: e.isNow ? theme.sel.opacity(0.4) : .white.opacity(0.12), on: on)).contextMenu { menu(r, e) }.offset(x: a)
                        .accessibilityLabel("\(e.title), \(e.timeText)")
                }
            }
        }
        .frame(width: max(0, w), height: high).clipped()
    }
    private func cell(_ e: EpgEntry, _ text: Bool, _ d: RecBoard.Dots, full: Bool = false) -> some View {
        HStack(spacing: 4 * u) {
            if text {
                VStack(alignment: .leading, spacing: 0) {
                    Text(e.title).sp(wide ? 17 : 14, .medium).lineLimit(full ? 2 : 1).multilineTextAlignment(.leading).minimumScaleFactor(full ? 0.85 : 1)
                    Text(full ? e.timeText + (e.isNow ? "  ·  läuft" : "") + (e.text.isEmpty ? "" : "  ·  " + e.text.replacingOccurrences(of: "\n", with: " ")) : e.start.clock).sp(wide ? 14 : 12).monospacedDigit().foregroundStyle(Look.soft).lineLimit(1)
                }
                Spacer(minLength: 0)
            }
            RecDots(state: d, size: 7)
        }.padding(.horizontal, 8 * u)
    }
    /// Die Übertragungen teilen sich die ganze Breite; reicht sie nicht, lässt sich die Zeile schieben
    private func sport(_ r: GuideRow, _ h: [EpgEntry], _ w: CGFloat) -> some View {
        let n = CGFloat(max(1, h.count)), each = max((wide ? 290 : 220) * u, (w - 3 * u * (n - 1)) / n)
        return ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 3 * u) {
                ForEach(h) { e in
                    Button { tap(r, e) } label: { cell(e, true, rec.state(r.ids, e), full: true).frame(width: each, height: high) }
                        .buttonStyle(Cell(fill: e.isNow ? theme.sel.opacity(0.4) : .white.opacity(0.12), on: isOn(r, e))).contextMenu { menu(r, e) }
                }
            }
        }
    }
}

private struct Cell: ButtonStyle {
    let fill: Color
    let on: Bool
    @Environment(\.u) private var u
    @ObservedObject private var theme = Theme.shared
    func makeBody(configuration c: Configuration) -> some View {
        let f = on || c.isPressed
        c.label.foregroundStyle(.white).contentShape(.rect).background(f ? theme.sel : fill, in: .rect(cornerRadius: 6 * u))
            .overlay(RoundedRectangle(cornerRadius: 6 * u).strokeBorder(f ? theme.edgeFocus : .clear, lineWidth: 2 * u))
    }
}
