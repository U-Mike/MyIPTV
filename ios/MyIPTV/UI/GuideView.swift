import SwiftUI

struct GuideView: View {
    @ObservedObject private var store = Store.shared
    @State private var categories: [Category] = []
    @State private var selected = ""
    @State private var channels: [StreamItem] = []
    @State private var epg: [String: [EpgEntry]] = [:]
    @State private var loading = true
    @State private var error: String?
    @State private var shown: Shown?
    @State private var origin = GuideView.startTime()
    @Environment(\.horizontalSizeClass) private var width

    struct Shown: Identifiable { let entry: EpgEntry; let index: Int; var id: String { "\(index)|\(entry.start)" } }
    private let row: CGFloat = 64, perMinute: CGFloat = 4.2, hours = 24
    private var side: CGFloat { width == .regular ? 190 : 104 }

    /// letzte volle halbe Stunde
    private static func startTime() -> Date { Date(timeIntervalSince1970: floor(Date().timeIntervalSince1970 / 1800) * 1800) }

    var body: some View {
        VStack(spacing: 0) {
            ScrollView(.horizontal, showsIndicators: false) {
                LazyHStack(spacing: 8) {
                    ForEach(categories) { c in
                        Button(c.display(.live)) { selected = c.id }.buttonStyle(.bordered).tint(selected == c.id ? Look.accent : .white)
                    }
                }.padding(.horizontal, 14)
            }.frame(height: 52)
            if let error { ContentUnavailableView(error, systemImage: "wifi.exclamationmark") }
            else if loading { ProgressView().controlSize(.large).frame(maxWidth: .infinity, maxHeight: .infinity) }
            else { grid }
        }
        .page().navigationTitle("Programm").navigationBarTitleDisplayMode(.inline)
        .task {
            guard categories.isEmpty, let s = store.source else { return }
            do {
                let h = store.hidden(.live).ids
                categories = try await s.categories(.live).filter { !h.contains($0.id) && !$0.isAdult }
                selected = categories.first?.id ?? ""
                if categories.isEmpty { loading = false }
            } catch { self.error = error.plain }
        }
        .task(id: selected) { await load() }
        .sheet(item: $shown) { s in details(s) }
    }

    private func load() async {
        guard !selected.isEmpty, let s = store.source else { return }
        loading = true; error = nil
        do {
            let l = try await s.items(.live, selected)
            if Task.isCancelled { return }
            channels = Array(l.prefix(300)); origin = Self.startTime(); loading = false
        } catch { if !Task.isCancelled { self.error = error.plain } }
    }

    private var grid: some View {
        ScrollView {
            HStack(alignment: .top, spacing: 0) {
                LazyVStack(spacing: 4) {
                    ForEach(Array(channels.enumerated()), id: \.element.id) { n, c in
                        Button { Launcher.shared.play(channels, n) } label: {
                            HStack(spacing: 8) {
                                if width == .regular { RemoteImage(url: c.icon, size: 160, symbol: "tv").frame(width: 50, height: 38) }
                                Text(c.displayName).font(.footnote.bold()).lineLimit(2).multilineTextAlignment(.leading).minimumScaleFactor(0.85)
                                Spacer(minLength: 0)
                            }
                            .padding(.horizontal, 8).frame(width: side - 6, height: row).background(.white.opacity(0.1), in: .rect(cornerRadius: 8))
                        }
                        .buttonStyle(.plain)
                        .task(id: c.id) {
                            guard epg[c.id] == nil else { return }
                            let e = await EpgLoader.shared.load(c, limit: 40)
                            if !Task.isCancelled { epg[c.id] = e }
                        }
                    }
                }
                .frame(width: side)
                ScrollView(.horizontal) {
                    ZStack(alignment: .topLeading) {
                        VStack(alignment: .leading, spacing: 4) {
                            ForEach(Array(channels.enumerated()), id: \.element.id) { n, c in line(c, n) }
                        }
                        TimelineView(.everyMinute) { t in
                            Rectangle().fill(.red).frame(width: 2).offset(x: x(t.date)).allowsHitTesting(false)
                        }
                    }
                    .frame(width: CGFloat(hours * 60) * perMinute, alignment: .leading)
                }
            }
            .padding(8)
        }
        .id(selected)
    }

    private func x(_ d: Date) -> CGFloat { CGFloat(d.timeIntervalSince(origin) / 60) * perMinute }

    private func line(_ c: StreamItem, _ n: Int) -> some View {
        let end = origin.addingTimeInterval(Double(hours) * 3600)
        return ZStack(alignment: .topLeading) {
            Color.clear
            if let l = epg[c.id] {
                if l.isEmpty { Text("Kein Programm vom Anbieter").font(.footnote).foregroundStyle(.white.opacity(0.4)).padding(.leading, 12).frame(height: row) }
                ForEach(l.filter { $0.end > origin && $0.start < end }) { e in
                    let a = max(0, x(e.start)), w = x(min(e.end, end)) - a
                    Button { shown = Shown(entry: e, index: n) } label: {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(e.title).font(.footnote.bold()).lineLimit(1)
                            Text(e.start.formatted(date: .omitted, time: .shortened)).font(.caption2).monospacedDigit().foregroundStyle(.white.opacity(0.7))
                        }
                        .padding(.horizontal, 8).frame(width: max(4, w - 3), height: row, alignment: .leading).clipped()
                        .background(e.isNow ? Look.accent.opacity(0.4) : .white.opacity(0.09), in: .rect(cornerRadius: 8))
                    }
                    .buttonStyle(.plain).offset(x: a)
                    .accessibilityLabel("\(e.title), \(e.timeText)")
                }
            }
        }
        .frame(height: row)
    }

    private func details(_ s: Shown) -> some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                Text(s.entry.title).font(.title2.bold())
                Text("\(channels[s.index].displayName)  ·  \(s.entry.start.formatted(.dateTime.weekday().day().month())), \(s.entry.timeText)").foregroundStyle(.secondary)
                if !s.entry.text.isEmpty { Text(s.entry.text) }
                Button { let q = channels, n = s.index; shown = nil; Task { try? await Task.sleep(for: .seconds(0.5)); Launcher.shared.play(q, n) } } label: { Label("Sender einschalten", systemImage: "play.fill") }
                    .buttonStyle(.borderedProminent).controlSize(.large)
            }
            .padding(24).frame(maxWidth: .infinity, alignment: .leading)
        }
        .presentationDetents([.medium, .large])
    }
}
