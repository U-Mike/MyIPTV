import SwiftUI

struct FavoritesView: View { var body: some View { Screen { FavoritesBody() } } }
private struct FavoritesBody: View {
    @ObservedObject private var store = Store.shared
    @State private var kind = Kind.live.rawValue
    var body: some View {
        let l = store.favorites.filter { $0.kind.rawValue == kind }
        SplitPage(title: "Favoriten", entries: Kind.allCases.map { SideEntry(id: $0.rawValue, title: $0.title) }, selected: kind, choose: { kind = $0 }) { EmptyView() } tools: { EmptyView() } main: {
            if l.isEmpty { EmptyHint(text: "Noch keine Favoriten\nGedrückt halten auf einen Sender, Film oder eine Serie fügt sie hinzu.") }
            else if kind == Kind.live.rawValue { ChannelList(items: l) } else { ItemGrid(items: l).id(kind) }
        }
    }
}

/// Folgen einer Serie: links die Staffeln, rechts die Folgen
struct EpisodesView: View {
    let series: StreamItem
    var body: some View { Screen { EpisodesBody(item: series) } }
}
private struct EpisodesBody: View {
    let item: StreamItem
    @ObservedObject private var store = Store.shared
    @State private var info: SeriesInfo?
    @State private var season = ""
    @State private var error: String?
    @Environment(\.u) private var u
    @Environment(\.wide) private var wide
    var body: some View {
        SplitPage(title: item.displayName, detail: info?.genre ?? "", entries: (info?.seasons ?? []).map { SideEntry(id: String($0.number), title: $0.number == 0 ? "Specials" : "Staffel \($0.number)") },
                  selected: season, choose: { season = $0 }) {
            Button { store.toggleFavorite(item) } label: { Text(store.isFavorite(item) ? (wide ? "★ Favorit" : "★") : wide ? "☆ Favorit" : "☆").sp(wide ? 15 : 18).foregroundStyle(store.isFavorite(item) ? Color(hex: 0xFFD54F) : .white).padding(.horizontal, 10).frame(minHeight: Touch.phone ? 34 : 38) }.accessibilityLabel(store.isFavorite(item) ? "Aus Favoriten entfernen" : "Zu Favoriten hinzufügen")
        } tools: { EmptyView() } main: {
            if let error { EmptyHint(text: error) { Task { await load() } } }
            else if let info {
                if let s = info.seasons.first(where: { String($0.number) == season }) {
                    VStack(alignment: .leading, spacing: 8 * u) {
                        if !info.plot.isEmpty { Text(info.plot).sp(13).foregroundStyle(Look.soft).lineLimit(2) }
                        PosterGrid(count: s.episodes.count, id: { s.episodes[$0].id }) { n in
                            let e = s.episodes[n]
                            NavigationLink(value: Page.detail(e)) { Poster(item: e) }.buttonStyle(PressScale())
                                .contextMenu { FavoriteMenu(item: e) }
                        }.id(season)
                    }
                    .onAppear { DetailQueue.set(s.episodes, title: item.displayName) }
                    .onChange(of: season) { DetailQueue.set(s.episodes, title: item.displayName) }
                } else { EmptyHint(text: "Keine Folgen vorhanden") }
            } else { ProgressView().controlSize(.large) }
        }
        .task { if info == nil { await load() } }
    }
    private func load() async {
        error = nil
        do { let i = try await store.source?.series(item.id); info = i; season = (i?.seasons.first { $0.number > 0 } ?? i?.seasons.first).map { String($0.number) } ?? "" }
        catch { self.error = error.plain }
    }
}

struct DownloadsView: View { var body: some View { Screen { DownloadsBody() } } }
private struct DownloadsBody: View {
    @ObservedObject private var d = Downloads.shared
    @ObservedObject private var rec = RecBoard.shared
    @State private var kind = "tv"
    @State private var picked: DownloadEntry?
    @State private var deleting: DownloadEntry?
    @State private var info: RecShare.Entry?
    @State private var failed: RecShare.Missed?
    @Environment(\.u) private var u
    @Environment(\.wide) private var wide

    /// im Hochformat stehen die TV-Sendungen ganz links (Nutzerwunsch), sonst wie auf dem Fernseher
    private var kinds: [SideEntry] {
        let tv = SideEntry(id: "tv", title: "TV-Sendungen", dots: rec.any), other = [SideEntry(id: "movie", title: "Filme"), SideEntry(id: "series", title: "Serien")]
        return wide ? other + [tv] : [tv] + other
    }

    private var free: String {
        (try? Downloads.folder.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]))?.volumeAvailableCapacityForImportantUsage.map { "Gerät: " + $0.formatted(.byteCount(style: .file)) + " frei" } ?? ""
    }
    var body: some View {
        let l = Array(d.shown.filter { $0.kind == (kind == "movie" ? .movie : .series) }.reversed())
        SplitPage(title: "Downloads", entries: kinds, selected: kind, choose: { kind = $0 }) {
            Text(free).sp(13).foregroundStyle(Look.dim).lineLimit(1)
        } tools: { EmptyView() } main: {
            if kind == "tv" {
                if rec.shown.isEmpty, rec.shownMissed.isEmpty { EmptyHint(text: Store.shared.shareToken.isEmpty ? "Aufnahmen teilen ist noch nicht eingerichtet.\nDer Schlüssel kommt beim Abgleich im Heimnetz von den anderen Geräten." : "Zurzeit ist nichts geplant und es läuft keine Aufnahme.") }
                else {
                    let l = rec.shown, x = rec.shownMissed
                    PosterGrid(count: l.count + x.count, id: { $0 < l.count ? l[$0].key : x[$0 - l.count].id }) { n in
                        if n < l.count { Button { info = l[n] } label: { recording(l[n]) }.buttonStyle(PressScale()) }
                        else if n - l.count < x.count { let f = x[n - l.count]; Button { failed = f } label: { lost(f) }.buttonStyle(PressScale()) }
                    }
                }
            } else if l.isEmpty { EmptyHint(text: "Keine Downloads\nFilme und Folgen lassen sich auf ihrer Infoseite herunterladen.") }
            else { PosterGrid(count: l.count, id: { l[$0].id }) { n in Button { picked = l[n] } label: { tile(l[n]) }.buttonStyle(PressScale()) }.id(kind) }
        }
        .onAppear { if rec.shown.isEmpty, rec.shownMissed.isEmpty, let f = d.shown.last { kind = f.kind == .movie ? "movie" : "series" } }
        .task { await rec.refresh() }
        .confirmationDialog(picked?.title ?? "", isPresented: Binding(get: { picked != nil }, set: { if !$0 { picked = nil } }), titleVisibility: .visible, presenting: picked) { e in
            if e.state == .done { Button("Abspielen") { Launcher.shared.play([d.item(e)], 0) } }
            if e.state == .running || e.state == .waiting { Button("Pausieren") { d.pause(e) } }
            if e.state == .paused || e.state == .failed { Button("Fortsetzen") { d.resume(e) } }
            Button(e.state == .done ? "Löschen" : "Abbrechen und löschen", role: .destructive) { deleting = e }
        } message: { Text(status($0)) }
        .alert("„\(deleting?.title ?? "")“ löschen?", isPresented: Binding(get: { deleting != nil }, set: { if !$0 { deleting = nil } }), presenting: deleting) { e in
            Button("Löschen", role: .destructive) { d.remove(e) }
            Button("Behalten", role: .cancel) {}
        }
        .alert(info?.title ?? "", isPresented: Binding(get: { info != nil }, set: { if !$0 { info = nil } }), presenting: info) { e in
            if e.running { Button("Aufnahme beenden", role: .destructive) { rec.stop(e) } }
            else { Button(e.pending ? "Auftrag zurückziehen" : "Geplante Aufnahme löschen", role: .destructive) { rec.cancel(e) } }
            Button("Zurück", role: .cancel) {}
        } message: { e in
            Text("\(e.channel)\n\(day(e.show)), \(e.show.clock) – \(e.showEnd.clock)\n\(e.pending ? "Auftrag noch nicht angenommen von" : e.running || e.start <= Date() ? "wird gerade aufgenommen auf" : "geplant auf") „\(e.device)“")
        }
        .alert(failed?.headline ?? "", isPresented: Binding(get: { failed != nil }, set: { if !$0 { failed = nil } }), presenting: failed) { f in
            Button("Eintrag entfernen", role: .destructive) { rec.dismiss(f) }
            Button("Zurück", role: .cancel) {}
        } message: { f in Text("\(f.title)\n\(day(f.start)), \(f.start.clock) – \(f.end.clock)\n\n\(f.why)") }
    }
    private func day(_ d: Date) -> String { d.formatted(Date.FormatStyle(locale: Locale(identifier: "de_DE")).weekday(.abbreviated).day(.twoDigits).month(.twoDigits)) }

    private func recording(_ e: RecShare.Entry) -> some View {
        let on = !e.pending && e.start <= Date()
        return VStack(alignment: .leading, spacing: 4 * u) {
            GeometryReader { g in
                ZStack(alignment: .bottom) {
                    RoundedRectangle(cornerRadius: 4 * u).fill(LinearGradient(colors: [Color(hex: 0x2A3A66), Color(hex: 0x141C36)], startPoint: .top, endPoint: .bottom))
                    RemoteImage(url: e.icon, size: 300, symbol: "tv").padding(10 * u).frame(maxHeight: .infinity)
                    if on { ZStack(alignment: .leading) { Color.black.opacity(0.5); Color(hex: 0xFF3B30).frame(width: min(g.size.width, g.size.height / 1.5) * min(1, max(0, Date().timeIntervalSince(e.start) / max(1, e.end.timeIntervalSince(e.start))))) }.frame(height: 4 * u) }
                }
                .overlay(alignment: .topLeading) { Text(on ? "● \(e.show.clock)" : e.pending ? "⏳ \(day(e.show)) \(e.show.clock)" : "🕒 \(day(e.show)) \(e.show.clock)").sp(11, .bold).padding(.horizontal, 5 * u).padding(.vertical, 2 * u).background(on ? Color(hex: 0xD32F2F) : .black.opacity(0.7)).padding(4 * u) }
                .clipShape(.rect(cornerRadius: 4 * u)).frame(width: min(g.size.width, g.size.height / 1.5)).frame(maxWidth: .infinity)
            }
            VStack(alignment: .leading, spacing: 0) { Text(e.title).sp(13); Text(e.device).sp(12).foregroundStyle(Look.dim) }.lineLimit(1).frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private func lost(_ f: RecShare.Missed) -> some View {
        VStack(alignment: .leading, spacing: 4 * u) {
            GeometryReader { g in
                RoundedRectangle(cornerRadius: 4 * u).fill(Color(hex: 0x3A2430)).overlay { RemoteImage(url: f.icon, size: 300, symbol: "tv").padding(10 * u).opacity(0.5) }
                    .overlay(alignment: .topLeading) { Text("⚠ \(f.label)").sp(11, .bold).padding(.horizontal, 5 * u).padding(.vertical, 2 * u).background(Color(hex: 0xB26A00)).padding(4 * u) }
                    .frame(width: min(g.size.width, g.size.height / 1.5)).frame(maxWidth: .infinity)
            }
            VStack(alignment: .leading, spacing: 0) { Text(f.title).sp(13); Text(f.device).sp(12).foregroundStyle(Look.dim) }.lineLimit(1).frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private func tile(_ e: DownloadEntry) -> some View {
        VStack(alignment: .leading, spacing: 4 * u) {
            RemoteImage(url: e.icon, symbol: e.kind.symbol) { _ in
                ZStack(alignment: .bottom) {
                    if e.state != .done {
                        Text(e.state == .running ? "⬇ \(Int(e.progress * 100)) %" : e.state == .paused ? "⏸ \(Int(e.progress * 100)) %" : e.state == .failed ? "⚠ Fehler" : "Wartet").sp(12, .bold)
                            .padding(.horizontal, 7 * u).padding(.vertical, 3 * u).background(.black.opacity(0.75)).frame(maxHeight: .infinity, alignment: .center)
                        Bar(value: e.progress)
                    } else {
                        let i = d.item(e)
                        if Store.shared.isWatched(i) { Text("✓ Gesehen").sp(11, .bold).padding(.horizontal, 6 * u).background(Color(hex: 0x12A594, 0.8)).frame(maxWidth: .infinity, alignment: .leading).padding(4 * u) }
                        else if let p = Store.shared.progress(i), p.dur > 0 { Bar(value: Double(p.pos) / Double(p.dur)) }
                    }
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            Text(e.title).sp(13).lineLimit(2, reservesSpace: true).multilineTextAlignment(.leading).frame(maxWidth: .infinity, alignment: .leading)
        }
    }
    private func status(_ e: DownloadEntry) -> String {
        func b(_ n: Int64) -> String { n.formatted(.byteCount(style: .file)) }
        switch e.state {
        case .waiting: return "Wartet"
        case .running: return e.total > 0 ? "\(b(e.received)) von \(b(e.total))" : "Wird geladen … \(b(e.received))"
        case .paused: return "Angehalten"
        case .failed: return e.error ?? "Fehlgeschlagen"
        case .done: return b(e.total)
        }
    }
}
