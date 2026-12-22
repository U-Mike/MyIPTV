import SwiftUI

struct FavoritesView: View {
    @ObservedObject private var store = Store.shared
    var body: some View {
        let l = store.favorites
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                let live = l.filter { $0.kind == .live }
                if !live.isEmpty {
                    Text("Sender").font(.title2.bold())
                    LazyVGrid(columns: [GridItem(.adaptive(minimum: 320), spacing: 10)], spacing: 10) {
                        ForEach(Array(live.enumerated()), id: \.element.favKey) { n, i in ChannelRow(item: i) { Launcher.shared.play(live, n) } }
                    }
                }
                ForEach([Kind.movie, .series], id: \.self) { k in
                    let m = l.filter { $0.kind == k }
                    if !m.isEmpty { Text(k.title).font(.title2.bold()); ItemGrid(items: m) }
                }
            }
            .padding(18)
        }
        .overlay { if l.isEmpty { ContentUnavailableView("Noch keine Favoriten", systemImage: "star", description: Text("Mit dem Stern bei Sendern, Filmen und Serien kommen sie hierher.")) } }
        .page().navigationTitle("Favoriten").navigationBarTitleDisplayMode(.inline)
    }
}

struct DownloadsView: View {
    @ObservedObject private var d = Downloads.shared
    @State private var deleting: DownloadEntry?
    var body: some View {
        ScrollView {
            LazyVStack(spacing: 10) {
                ForEach(d.list.reversed()) { e in
                    HStack(spacing: 14) {
                        Button { if e.state == .done { Launcher.shared.play([d.item(e)], 0) } } label: {
                            HStack(spacing: 14) {
                                Color.white.opacity(0.07).frame(width: 54, height: 81).overlay { RemoteImage(url: e.icon, size: 250, fill: true, symbol: "film") }.clipShape(.rect(cornerRadius: 8))
                                VStack(alignment: .leading, spacing: 5) {
                                    Text(e.title).font(.headline).lineLimit(2).multilineTextAlignment(.leading)
                                    Text(status(e)).font(.footnote).foregroundStyle(e.state == .failed ? .orange : .white.opacity(0.7))
                                    if e.state != .done, e.total > 0 { ProgressView(value: min(1, e.progress)) }
                                }
                                Spacer(minLength: 0)
                            }.contentShape(.rect)
                        }.buttonStyle(.plain)
                        if e.state == .running || e.state == .waiting { icon("pause.circle", "Anhalten") { d.pause(e) } }
                        if e.state == .paused || e.state == .failed { icon("arrow.clockwise.circle", "Fortsetzen") { d.resume(e) } }
                        icon("trash", "Löschen") { deleting = e }
                    }
                    .foregroundStyle(.white).padding(10).glass(14)
                }
            }
            .padding(16).frame(maxWidth: 900).frame(maxWidth: .infinity)
        }
        .overlay { if d.list.isEmpty { ContentUnavailableView("Keine Downloads", systemImage: "arrow.down.circle", description: Text("Filme und Folgen lassen sich auf ihrer Infoseite herunterladen.")) } }
        .page().navigationTitle("Downloads").navigationBarTitleDisplayMode(.inline)
        .confirmationDialog("„\(deleting?.title ?? "")“ löschen?", isPresented: Binding(get: { deleting != nil }, set: { if !$0 { deleting = nil } }), titleVisibility: .visible, presenting: deleting) { e in
            Button("Löschen", role: .destructive) { d.remove(e) }
        }
    }
    private func icon(_ s: String, _ t: String, _ f: @escaping () -> Void) -> some View {
        Button(action: f) { Image(systemName: s).font(.title3).frame(width: 44, height: 44) }.accessibilityLabel(t)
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
