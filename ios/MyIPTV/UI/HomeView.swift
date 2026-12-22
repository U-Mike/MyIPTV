import SwiftUI

enum Page: Hashable { case browse(Kind), favorites, guide, downloads, settings, detail(StreamItem) }

struct HomeView: View {
    @ObservedObject private var store = Store.shared
    @ObservedObject private var downloads = Downloads.shared
    @State private var path: [Page] = HomeView.demoPath
    @Environment(\.horizontalSizeClass) private var width

    /// Probelauf im Simulator: gleich eine bestimmte Seite öffnen
    private static var demoPath: [Page] {
        #if DEBUG
        switch ProcessInfo.processInfo.environment["MYIPTV_PAGE"] {
        case "live": return [.browse(.live)]
        case "movies": return [.browse(.movie)]
        case "series": return [.browse(.series)]
        case "guide": return [.guide]
        case "downloads": return [.downloads]
        case "settings": return [.settings]
        case "detail": return [.detail(StreamItem(kind: .movie, id: "1", name: "Testfilm 1 - 2024", ext: "mp4", rating: "7.3"))]
        case "show": return [.detail(StreamItem(kind: .series, id: "1", name: "Testserie 1", folder: true))]
        default: break
        }
        #endif
        return []
    }

    var body: some View {
        NavigationStack(path: $path) {
            ScrollView {
                VStack(spacing: 22) {
                    header
                    Spacer(minLength: width == .regular ? 150 : 40)
                    if !store.continueList.isEmpty { strip }
                    tiles
                    footer
                }
                .padding(.horizontal, width == .regular ? 36 : 18).padding(.vertical, 12)
                .frame(maxWidth: 1200)
                .containerRelativeFrame(.vertical, alignment: .bottom) { h, _ in h }
                .frame(maxWidth: .infinity)
            }
            .scrollBounceBehavior(.basedOnSize)
            .background { SkyView() }
            .toolbar(.hidden, for: .navigationBar)
            .navigationDestination(for: Page.self) { p in
                switch p {
                case .browse(let k): BrowseView(kind: k)
                case .favorites: FavoritesView()
                case .guide: GuideView()
                case .downloads: DownloadsView()
                case .settings: SettingsView()
                case .detail(let i): DetailView(item: i)
                }
            }
        }
        .modifier(PlayerHost())
        #if DEBUG
        .task {
            let page = ProcessInfo.processInfo.environment["MYIPTV_PAGE"]
            if page == "play", let l = try? await store.source?.items(.live, categoryAll) { Launcher.shared.play(l, 0) }
            let film = StreamItem(kind: .movie, id: "1", name: "(DE) Testfilm 1 - 2024", ext: "mp4")
            if page == "film" { Launcher.shared.play([film], 0) }
            if page == "downloads" { Downloads.shared.start(); try? await Task.sleep(for: .seconds(1)); Downloads.shared.add(film, title: "Testfilm 1") }
        }
        #endif
    }

    private var header: some View {
        TimelineView(.everyMinute) { t in
            HStack(alignment: .top) {
                VStack(alignment: .leading, spacing: 0) {
                    Text(t.date.clock).font(.system(size: 52, weight: .medium)).monospacedDigit()
                    Text(t.date.formatted(.dateTime.weekday(.wide).day().month(.wide))).font(.title3)
                }
                .shadow(color: .black.opacity(0.5), radius: 4)
                Spacer()
                NavigationLink(value: Page.settings) { Image(systemName: "gearshape.fill").font(.title2).frame(width: 48, height: 48).background(.black.opacity(0.35), in: .circle) }
                    .accessibilityLabel("Einstellungen")
            }
            .foregroundStyle(.white)
        }
    }

    private var tiles: some View {
        LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 14), count: width == .regular ? 6 : 3), spacing: 12) {
            tile("Live-TV", "tv", .browse(.live))
            tile("Filme", "film", .browse(.movie))
            tile("Serien", "rectangle.stack.badge.play", .browse(.series))
            tile("Programm", "calendar", .guide)
            tile("Favoriten", "star.fill", .favorites)
            tile("Downloads", "arrow.down.circle", .downloads)
        }
    }

    private func tile(_ t: String, _ s: String, _ p: Page) -> some View {
        NavigationLink(value: p) {
            VStack(spacing: width == .regular ? 10 : 4) {
                Image(systemName: s).font(.system(size: width == .regular ? 30 : 24)).frame(height: width == .regular ? 36 : 30)
                Text(t).font(width == .regular ? .headline : .subheadline.weight(.semibold)).lineLimit(1).minimumScaleFactor(0.8)
            }
            .foregroundStyle(.white)
            .frame(maxWidth: .infinity).frame(height: width == .regular ? 130 : 84)
            .background(.ultraThinMaterial, in: .rect(cornerRadius: 18))
            .overlay(RoundedRectangle(cornerRadius: 18).strokeBorder(.white.opacity(0.22)))
        }
    }

    private var strip: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("Weiterschauen").font(.headline).shadow(radius: 4)
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 12) {
                    ForEach(store.continueList, id: \.item.favKey) { e in
                        Button { Launcher.shared.play([e.item], 0) } label: { Poster(item: e.item).frame(width: 96) }
                            .contextMenu {
                                if e.item.kind == .movie { Button("Infos", systemImage: "info.circle") { path.append(.detail(e.item)) } }
                                Button("Aus Weiterschauen entfernen", systemImage: "trash", role: .destructive) { store.setProgress(e.item, pos: 0, dur: 0, soon: true) }
                            }
                    }
                }
                .padding(12)
            }
            .background(.black.opacity(0.35), in: .rect(cornerRadius: 16))
        }
        .foregroundStyle(.white)
    }

    private var footer: some View {
        Text(store.active?.name ?? "").font(.footnote).foregroundStyle(.white.opacity(0.85)).shadow(radius: 3).frame(maxWidth: .infinity, alignment: .leading)
    }
}
