import SwiftUI

struct DetailView: View {
    let item: StreamItem
    @ObservedObject private var store = Store.shared
    @ObservedObject private var downloads = Downloads.shared
    @State private var movie = MovieInfo()
    @State private var series = SeriesInfo()
    @State private var season = 0
    @State private var loading = true
    @State private var error: String?
    @Environment(\.horizontalSizeClass) private var width

    private var plot: String { item.folder ? series.plot : movie.plot }
    private var backdrop: String { item.folder ? series.backdrop : movie.backdrop }
    private var poster: String { item.icon.isEmpty ? (item.folder ? series.cover : movie.poster) : item.icon }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 22) {
                HStack(alignment: .top, spacing: 20) {
                    Color.white.opacity(0.07).aspectRatio(2 / 3, contentMode: .fit).overlay { RemoteImage(url: poster, size: 900, fill: true, symbol: item.kind.symbol) }
                        .clipShape(.rect(cornerRadius: 14)).frame(width: width == .regular ? 230 : 120)
                    VStack(alignment: .leading, spacing: 10) {
                        Text(item.displayName).font(width == .regular ? .largeTitle.bold() : .title2.bold())
                        Text(facts).foregroundStyle(.white.opacity(0.8))
                        if !movie.tech.isEmpty { Text(movie.tech).font(.footnote).foregroundStyle(.white.opacity(0.6)) }
                        if width == .regular { actions; description }
                    }
                }
                if width != .regular { actions; description }
                if item.folder { episodes }
            }
            .padding(width == .regular ? 32 : 18).frame(maxWidth: 1100, alignment: .leading).frame(maxWidth: .infinity)
        }
        .foregroundStyle(.white)
        .background {
            ZStack {
                Look.page
                if !backdrop.isEmpty {
                    GeometryReader { g in RemoteImage(url: backdrop, size: 1600, fill: true, symbol: "").frame(width: g.size.width, height: g.size.height).clipped() }
                    Color(red: 0.05, green: 0.08, blue: 0.14).opacity(0.78)
                }
            }.ignoresSafeArea()
        }
        .navigationBarTitleDisplayMode(.inline)
        .toolbar { Button { store.toggleFavorite(item) } label: { Image(systemName: store.isFavorite(item) ? "star.fill" : "star") }.accessibilityLabel("Favorit") }
        .task { await load() }
    }

    private var facts: String {
        let y = movie.year.isEmpty ? (item.releaseYear > 0 ? String(item.releaseYear) : "") : movie.year
        let r = movie.rating.isEmpty ? item.ratingText ?? "" : movie.rating
        let t = movie.seconds > 0 ? "\(movie.seconds / 3600) Std. \(movie.seconds / 60 % 60) Min." : ""
        let g = item.folder ? series.genre : movie.genre
        return [r.isEmpty ? "" : "★ \(r)", y, t, movie.age, movie.country, g.isEmpty ? item.genre : g].filter { !$0.isEmpty }.joined(separator: "  ·  ")
    }

    @ViewBuilder private var actions: some View {
        if !item.folder {
            let p = store.progress(item)
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 12) { buttons(p) }
                VStack(alignment: .leading, spacing: 12) { buttons(p) }
            }
        }
    }
    @ViewBuilder private func buttons(_ p: LogEntry?) -> some View {
        Button { play([local(item)], 0) } label: { Label(p.map { "Weiter ab \(clock(Double($0.pos) / 1000))" } ?? "Abspielen", systemImage: "play.fill") }
            .buttonStyle(.borderedProminent).controlSize(.large)
        if p != nil { Button("Von vorn", systemImage: "arrow.counterclockwise") { play([local(item)], 0, true) }.buttonStyle(.bordered).controlSize(.large) }
        DownloadButton(item: item, title: item.displayName)
    }

    @ViewBuilder private var description: some View {
        if loading { ProgressView() }
        if let error { Text(error).foregroundStyle(.orange) }
        if !plot.isEmpty { Text(plot).lineSpacing(3) }
        let cast = item.folder ? series.cast : movie.cast
        if !movie.director.isEmpty { Text("**Regie:** \(movie.director)").font(.footnote) }
        if !cast.isEmpty { Text("**Mit:** \(cast)").font(.footnote) }
    }

    @ViewBuilder private var episodes: some View {
        if series.seasons.count > 1 {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack {
                    ForEach(series.seasons) { s in
                        Button("Staffel \(s.number)") { season = s.number }.buttonStyle(.bordered).tint(season == s.number ? Look.accent : .white)
                    }
                }
            }
        }
        if let s = series.seasons.first(where: { $0.number == season }) {
            LazyVStack(spacing: 8) {
                ForEach(Array(s.episodes.enumerated()), id: \.element.id) { n, e in
                    HStack(spacing: 6) {
                        Button { play(s.episodes.map(local), n) } label: {
                            HStack(spacing: 14) {
                                Color.white.opacity(0.07).frame(width: 112, height: 63).overlay { RemoteImage(url: e.icon, size: 340, fill: true, symbol: "play.rectangle") }.clipShape(.rect(cornerRadius: 8))
                                VStack(alignment: .leading, spacing: 6) {
                                    Text(e.name).lineLimit(2).multilineTextAlignment(.leading)
                                    if let p = store.progress(e), p.dur > 0 { ProgressView(value: min(1, Double(p.pos) / Double(p.dur))).tint(Look.accent) }
                                }
                                Spacer(minLength: 0)
                                if store.isWatched(e) { Image(systemName: "checkmark.circle.fill").foregroundStyle(.green).accessibilityLabel("Gesehen") }
                            }.contentShape(.rect)
                        }.buttonStyle(.plain)
                        DownloadButton(item: e, title: "\(item.displayName) \(e.name)", small: true)
                    }
                    .padding(8).glass(12)
                    .contextMenu { Button(store.isWatched(e) ? "Als ungesehen markieren" : "Als gesehen markieren", systemImage: "checkmark.circle") { store.setWatched(e, !store.isWatched(e)) } }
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
    private func play(_ q: [StreamItem], _ n: Int, _ start: Bool = false) { Launcher.shared.play(q, n, fromStart: start) }

    private func load() async {
        guard loading, let s = store.source else { return }
        do {
            if item.folder { series = try await s.series(item.id); season = series.seasons.first?.number ?? 0 }
            else { movie = try await s.movie(item) }
        } catch { if !(error is CancellationError) { self.error = error.plain } }
        loading = false
    }
}

struct DownloadButton: View {
    let item: StreamItem
    let title: String
    var small = false
    @ObservedObject private var d = Downloads.shared
    var body: some View {
        let e = d.entry(item)
        Button { if e == nil { d.add(item, title: title) } } label: {
            if small { Image(systemName: symbol(e)).frame(width: 44, height: 44) }
            else { Label(text(e), systemImage: symbol(e)) }
        }
        .buttonStyle(.bordered).controlSize(small ? .regular : .large).disabled(e != nil).accessibilityLabel(text(e))
    }
    private func symbol(_ e: DownloadEntry?) -> String { e == nil ? "arrow.down.circle" : e!.state == .done ? "checkmark.circle" : e!.state == .failed ? "exclamationmark.circle" : "clock.arrow.circlepath" }
    private func text(_ e: DownloadEntry?) -> String {
        switch e?.state {
        case nil: "Herunterladen"
        case .done: "Auf dem Gerät"
        case .running: "\(Int((e?.progress ?? 0) * 100)) %"
        case .waiting: "Wartet"
        case .paused: "Angehalten"
        case .failed: "Fehlgeschlagen"
        }
    }
}
