import SwiftUI

/// Staffel, aus der eine Folge geöffnet wurde – der Player spielt danach die nächste
@MainActor
enum DetailQueue {
    private static var list: [StreamItem] = []
    private static var title = ""
    static func set(_ l: [StreamItem], title t: String) { list = l; title = t }
    static func get(_ i: StreamItem) -> (list: [StreamItem], index: Int, title: String)? { list.firstIndex { $0.id == i.id }.map { (list, $0, title) } }
}

/// Infoseite nach `activity_movie_info.xml`
struct DetailView: View {
    let item: StreamItem
    @State private var backdrop = ""
    var body: some View {
        Screen { DetailBody(item: item, backdrop: $backdrop) }
    }
}

private struct DetailBody: View {
    let item: StreamItem
    @Binding var backdrop: String
    @ObservedObject private var store = Store.shared
    @ObservedObject private var downloads = Downloads.shared
    @State private var movie = MovieInfo()
    @State private var similar: [StreamItem] = []
    @State private var loading = true
    @State private var full = false
    @State private var error: String?
    @Environment(\.u) private var u
    @Environment(\.wide) private var wide
    @Environment(\.dismiss) private var dismiss

    private var poster: String { item.icon.isEmpty ? movie.poster : item.icon }
    private var show: String { item.kind == .series ? DetailQueue.get(item)?.title ?? "" : "" }

    var body: some View {
        ZStack(alignment: .topLeading) {
            if !backdrop.isEmpty {
                GeometryReader { g in
                    RemoteImage(url: backdrop, size: 1600, fill: true, symbol: "").frame(width: g.size.width, height: g.size.height).clipped()
                    LinearGradient(stops: [.init(color: Color(hex: 0x101418, 0.96), location: 0), .init(color: Color(hex: 0x101418, wide ? 0.78 : 0.88), location: 0.5), .init(color: Color(hex: 0x101418, wide ? 0.31 : 0.88), location: 1)], startPoint: .leading, endPoint: .trailing)
                    LinearGradient(stops: [.init(color: Color(hex: 0x101418, 0.63), location: 0), .init(color: .clear, location: 0.35), .init(color: Color(hex: 0x101418, 0.94), location: 1)], startPoint: .top, endPoint: .bottom)
                }
                .ignoresSafeArea().allowsHitTesting(false)
            }
            ScrollView {
                VStack(alignment: .leading, spacing: 16 * u) {
                    if wide {
                        HStack(alignment: .top, spacing: 28 * u) {
                            RemoteImage(url: poster, size: 900, symbol: item.kind.symbol).frame(width: 200 * u, height: 300 * u, alignment: .top)
                            VStack(alignment: .leading, spacing: 7 * u) { facts; description; actions }.frame(maxWidth: 700 * u, alignment: .leading)
                        }
                    } else {
                        HStack(alignment: .top, spacing: 16) {
                            RemoteImage(url: poster, size: 900, symbol: item.kind.symbol).frame(width: 120, height: 180, alignment: .top)
                            VStack(alignment: .leading, spacing: 7) { facts }
                        }
                        actions
                        description
                    }
                    if !similar.isEmpty { row.transition(.opacity) }
                }
                .padding(.horizontal, wide ? 48 * u : 16).padding(.top, wide ? 28 * u : 52).padding(.bottom, 16 * u).frame(maxWidth: .infinity, alignment: .leading)
            }
            .scrollIndicators(.hidden)
            Button { dismiss() } label: { Icon("ic_m_more", 26).rotationEffect(.degrees(180)).frame(width: 44, height: 44).contentShape(.rect) }.accessibilityLabel("Zurück").padding(4)
        }
        .task { await load() }
    }

    @ViewBuilder private var facts: some View {
        if !show.isEmpty { Text(show).sp(16).foregroundStyle(Look.soft) }
        Text(item.displayName).sp(wide ? 30 : 23, .bold).lineLimit(3).minimumScaleFactor(0.7)
        let y = movie.year.isEmpty ? (item.releaseYear > 0 ? String(item.releaseYear) : "") : String(movie.year.prefix(4))
        let r = movie.rating.isEmpty ? item.ratingText ?? "" : movie.rating
        let t = movie.seconds > 0 ? "\(movie.seconds / 3600) Std. \(movie.seconds / 60 % 60) Min." : ""
        Text([r.isEmpty ? "" : "★ \(r)", y, t, movie.age, movie.genre.isEmpty ? item.genre : movie.genre, movie.country].filter { !$0.isEmpty }.joined(separator: "  ·  ")).sp(16)
        if !movie.tech.isEmpty { Text(movie.tech).sp(14).foregroundStyle(Look.dim) }
    }
    @ViewBuilder private var description: some View {
        if loading { ProgressView() }
        if let error { Text(error).sp(15).foregroundStyle(.orange) }
        if !movie.plot.isEmpty {
            Text(movie.plot).sp(16).lineSpacing(2).lineLimit(full ? nil : 5)
            if movie.plot.count > 320 { Button(full ? "weniger" : "… mehr") { withAnimation { full.toggle() } }.sp(14).foregroundStyle(Theme.shared.selText).frame(minHeight: 32) }
        }
        if !movie.director.isEmpty { Text("Regie: \(movie.director)").sp(14).foregroundStyle(Look.dim) }
        if !movie.cast.isEmpty { Text("Mit: \(movie.cast)").sp(14).foregroundStyle(Look.dim).lineLimit(2) }
    }

    @ViewBuilder private var actions: some View {
        let p = store.progress(item), name = show.isEmpty ? item.displayName : "\(show) \(item.displayName)"
        if wide {
            Flow(spacing: 8 * u) {
                Button(p.map { "▶ Fortsetzen bei \(clock(Double($0.pos) / 1000))" } ?? "▶ Abspielen") { play() }.buttonStyle(GlassButton(on: true))
                if p != nil { Button("⏮ Von vorn abspielen") { play(true) }.buttonStyle(GlassButton()) }
                Button(store.isFavorite(item) ? "★ Favorit" : "☆ Favorit") { store.toggleFavorite(item) }.buttonStyle(GlassButton())
                DownloadButton(item: item, title: name)
                Button(store.isWatched(item) ? "✓ Gesehen" : "Als gesehen markieren") { store.setWatched(item, !store.isWatched(item)) }.buttonStyle(GlassButton())
            }
        } else {
            VStack(alignment: .leading, spacing: 6) {
                HStack(spacing: 8) {
                    SymbolKey(symbol: "play.fill", label: p == nil ? "Abspielen" : "Fortsetzen", on: true) { play() }
                    if p != nil { SymbolKey(symbol: "backward.end.fill", label: "Von vorn abspielen") { play(true) } }
                    SymbolKey(symbol: store.isFavorite(item) ? "star.fill" : "star", label: store.isFavorite(item) ? "Aus Favoriten entfernen" : "Zu Favoriten hinzufügen") { store.toggleFavorite(item) }
                    DownloadButton(item: item, title: name, symbol: true)
                    SymbolKey(symbol: store.isWatched(item) ? "eye.fill" : "eye", label: store.isWatched(item) ? "Gesehen" : "Als gesehen markieren") { store.setWatched(item, !store.isWatched(item)) }
                }
                if let p { Text("Weiter bei \(clock(Double(p.pos) / 1000))").font(.system(size: 13)).foregroundStyle(Look.soft) }
            }
        }
    }

    private var row: some View {
        VStack(alignment: .leading, spacing: 6 * u) {
            Text("Ähnliche Filme").sp(16, .bold)
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 14 * u) {
                    ForEach(similar, id: \.id) { i in
                        NavigationLink(value: Page.detail(i)) { Poster(item: i, lines: 1).frame(width: (wide ? 91 : 100) * u, height: (wide ? 160 : 176) * u) }.buttonStyle(PressScale())
                    }
                }
            }
        }
    }

    /// Schon heruntergeladen? Dann die Datei nehmen – das braucht keine Verbindung.
    private func local(_ i: StreamItem) -> StreamItem {
        guard let d = downloads.entry(i), d.state == .done else { return i }
        var c = i; c.url = downloads.file(d).absoluteString
        return c
    }
    private func play(_ start: Bool = false) {
        if let q = DetailQueue.get(item) { Launcher.shared.play(q.list.map(local), q.index, fromStart: start) } else { Launcher.shared.play([local(item)], 0, fromStart: start) }
    }

    private func load() async {
        guard loading, let s = store.source else { return }
        if item.kind == .movie {
            do { movie = try await s.movie(item) } catch { if error is CancellationError { return }; self.error = error.plain }
            backdrop = movie.backdrop
        } else { movie.plot = "" }
        loading = false
        if item.kind == .movie {
            let l = await Similar.find(item, movie, s, Store.shared.hidden(.movie).ids)
            if !Task.isCancelled { withAnimation(.easeOut(duration: 0.5)) { similar = l } }
        }
    }
}

/// Zeilenumbruch für Knöpfe
struct Flow: Layout {
    var spacing: CGFloat = 8
    func sizeThatFits(proposal p: ProposedViewSize, subviews s: Subviews, cache: inout ()) -> CGSize { place(p.width ?? .infinity, s).size }
    func placeSubviews(in b: CGRect, proposal p: ProposedViewSize, subviews s: Subviews, cache: inout ()) {
        for (i, q) in place(b.width, s).points.enumerated() { s[i].place(at: CGPoint(x: b.minX + q.x, y: b.minY + q.y), proposal: .unspecified) }
    }
    private func place(_ w: CGFloat, _ s: Subviews) -> (size: CGSize, points: [CGPoint]) {
        var x: CGFloat = 0, y: CGFloat = 0, h: CGFloat = 0, m: CGFloat = 0, out: [CGPoint] = []
        for v in s {
            let z = v.sizeThatFits(.unspecified)
            if x > 0, x + z.width > w { x = 0; y += h + spacing; h = 0 }
            out.append(CGPoint(x: x, y: y)); x += z.width + spacing; h = max(h, z.height); m = max(m, x - spacing)
        }
        return (CGSize(width: m, height: y + h), out)
    }
}

/// Die besten acht ähnlichen Filme – Bewertung wie in `MovieInfoActivity.similar`
enum Similar {
    private static let german = ["adventure": "abenteuer", "comedy": "komödie", "crime": "krimi", "history": "historie", "romance": "liebesfilm", "family": "familie", "documentary": "dokumentarfilm", "war": "kriegsfilm",
                                 "music": "musik", "tv movie": "tv-film", "sci-fi": "science fiction", "scifi": "science fiction", "action & adventure": "abenteuer"]
    private static let stop: Set<String> = ["teil", "part", "chapter", "kapitel", "movie", "filme", "films", "collection", "extended", "edition", "director", "directors", "remastered", "special", "return", "returns", "rueckkehr", "rückkehr",
                                            "night", "nacht", "world", "welt", "little", "great", "house", "haus", "black", "white", "story", "geschichte", "christmas", "weihnachten", "letzte", "letzten", "last", "first", "ersten", "zwei"]
    private static func genres(_ s: String) -> Set<String> { Set(ItemFilter.genres(s).map { let l = $0.lowercased(); return german[l] ?? l }) }
    private static func norm(_ s: String) -> String {
        var t = Titles.clean(s).lowercased()
        if let r = t.range(of: "^\\d{1,3}\\s*[-.]\\s+", options: .regularExpression) { t.removeSubrange(r) }
        for (a, b) in [("ä", "ae"), ("ö", "oe"), ("ü", "ue"), ("ß", "ss"), ("4k", ""), ("uhd", ""), ("hdr", "")] { t = t.replacingOccurrences(of: a, with: b) }
        return t.filter { $0.isLetter || $0.isNumber }
    }

    static func find(_ item: StreamItem, _ info: MovieInfo, _ s: any Source, _ hidden: Set<String>) async -> [StreamItem] {
        guard let all = try? await s.items(.movie, categoryAll) else { return [] }
        let mine = genres(info.genre.isEmpty ? item.genre : info.genre)
        var known = await s.known()
        // kennt die Liste keine Genres, einige Filme derselben Kategorie nachladen
        if !mine.isEmpty, known.count < 120, all.prefix(200).allSatisfy({ $0.genre.isEmpty }) {
            let near = all.filter { $0.group == item.group && known[$0.id] == nil }.prefix(40)
            await withTaskGroup(of: Void.self) { g in
                var it = near.makeIterator()
                for _ in 0..<6 { if let i = it.next() { g.addTask { _ = try? await s.movie(i) } } }
                while await g.next() != nil { if !Task.isCancelled, let i = it.next() { g.addTask { _ = try? await s.movie(i) } } }
            }
            known = await s.known()
        }
        return await Task.detached(priority: .utility) { [known] in
            let me = norm(item.name), year = item.releaseYear
            let words = Titles.clean(item.name).lowercased().split { !$0.isLetter && !$0.isNumber }.map(String.init).filter { $0.count >= 5 && !stop.contains($0) }
            if mine.isEmpty, item.group.isEmpty { return [] }
            var out: [(StreamItem, Double)] = []
            for o in all where !o.adult && o.id != item.id && !hidden.contains(o.group) {
                let theirs = genres(o.genre.isEmpty ? known[o.id]?.genre ?? "" : o.genre), shared = theirs.intersection(mine).count, group = o.group == item.group
                let word = !words.isEmpty && { let n = o.name.lowercased(); return words.contains { n.contains($0) } }()
                if mine.isEmpty ? !group : shared == 0 && !word { continue }
                var p = 4 * Double(shared) / Double(max(1, theirs.union(mine).count)) + 0.4 * Double(shared) + (word ? 1.5 : 0) + (group ? 0.5 : 0)
                if year > 0, case let y = o.releaseYear, y > 0 { p += 0.3 * max(0, 1 - Double(abs(year - y)) / 15) }
                if let r = Double(o.rating.replacingOccurrences(of: ",", with: ".")), (0...10).contains(r) { p += r / 10 * 0.4 }
                if p >= (mine.isEmpty ? 0.8 : 2.4) { out.append((o, p)) }
            }
            var seen: Set<String> = [me], per: [String: Int] = [:], best: [StreamItem] = []
            for (o, _) in out.sorted(by: { $0.1 > $1.1 }) {
                let t = norm(o.name), k = String(t.prefix(12))
                if seen.contains(t) || per[k, default: 0] >= 3 { continue }
                seen.insert(t); per[k, default: 0] += 1; best.append(o)
                if best.count == 8 { break }
            }
            return best
        }.value
    }
}

struct DownloadButton: View {
    let item: StreamItem
    let title: String
    var symbol = false
    @ObservedObject private var d = Downloads.shared
    var body: some View {
        let e = d.entry(item)
        Button { if e == nil { d.add(item, title: title) } } label: {
            if !symbol { Text(text(e)) }
            else if let e, e.state == .running { Text("\(Int(e.progress * 100)) %").font(.system(size: 13)).monospacedDigit().frame(maxWidth: .infinity, minHeight: 24) }
            else { SymbolKey.face(image(e)) }
        }.buttonStyle(GlassButton()).disabled(e != nil).accessibilityLabel(text(e))
    }
    private func image(_ e: DownloadEntry?) -> String {
        switch e?.state {
        case nil, .running: "arrow.down.to.line"
        case .done: "checkmark"
        case .waiting: "clock"
        case .paused: "pause"
        case .failed: "exclamationmark.triangle"
        }
    }
    private func text(_ e: DownloadEntry?) -> String {
        switch e?.state {
        case nil: "↓ Herunterladen"
        case .done: "✓ Auf dem Gerät"
        case .running: "↓ \(Int((e?.progress ?? 0) * 100)) %"
        case .waiting: "↓ Wartet"
        case .paused: "⏸ Angehalten"
        case .failed: "⚠ Fehlgeschlagen"
        }
    }
}
