import SwiftUI

@main
struct MyIPTVApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var delegate
    @Environment(\.scenePhase) private var phase
    var body: some Scene {
        WindowGroup {
            RootView().overlay { NoteBar() }.preferredColorScheme(.dark).tint(Look.accent).environment(\.locale, Locale(identifier: "de_DE"))
        }
        .onChange(of: phase) {
            if phase == .active { Sync.shared.start(); Downloads.shared.start() }
            if phase == .background { Sync.shared.stop() }
        }
    }
}

/// Das iPhone bleibt im Hochformat, nur die Wiedergabe läuft im Querformat (Nutzerwunsch). Das iPad dreht frei.
@MainActor
enum Turn {
    static var playing = false { didSet { if playing != oldValue { apply() } } }
    static var allowed: UIInterfaceOrientationMask {
        if UIDevice.current.userInterfaceIdiom != .phone { return .all }
        #if DEBUG
        let e = ProcessInfo.processInfo.environment
        if e["MYIPTV_LAND"] != nil { return .landscape }
        if e["MYIPTV_UPRIGHT"] != nil { return .portrait }
        #endif
        return playing ? .landscape : .portrait
    }
    private static func apply() {
        guard UIDevice.current.userInterfaceIdiom == .phone else { return }
        Task {
            // während der Einblendung verwirft iOS die Drehung – deshalb danach; es gilt immer der letzte Stand
            try? await Task.sleep(for: .seconds(playing ? 0.6 : 0.02))
            #if DEBUG
            if Demo.old { turn(); return }
            #endif
            if playing { Still.shared.hold() }
            turn()
            if !playing { try? await Task.sleep(for: .seconds(0.38)); if !playing { Still.shared.size = nil } }
        }
    }
    private static func turn() {
        guard let s = UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene }).first else { return }
        var c = s.keyWindow?.rootViewController
        while let v = c { v.setNeedsUpdateOfSupportedInterfaceOrientations(); c = v.presentedViewController }
        s.requestGeometryUpdate(.iOS(interfaceOrientations: allowed)) { NSLog("MyIPTV Drehung: %@", $0.localizedDescription) }
    }
}

/// Solange ein Film quer läuft, behalten die Seiten dahinter ihre Größe aus dem Hochformat – sonst baut iOS lange Listen zweimal neu auf.
@MainActor
final class Still: ObservableObject {
    static let shared = Still()
    @Published var size: CGSize?
    func hold() {
        guard size == nil, let w = UIApplication.shared.connectedScenes.compactMap({ ($0 as? UIWindowScene)?.keyWindow }).first, w.bounds.height > w.bounds.width else { return }
        let i = w.safeAreaInsets
        size = CGSize(width: w.bounds.width - i.left - i.right, height: w.bounds.height - i.top - i.bottom)
    }
}

final class AppDelegate: NSObject, UIApplicationDelegate {
    func application(_ a: UIApplication, supportedInterfaceOrientationsFor w: UIWindow?) -> UIInterfaceOrientationMask { Turn.allowed }
    func application(_ a: UIApplication, handleEventsForBackgroundURLSession id: String, completionHandler: @escaping () -> Void) {
        Downloads.shared.backgroundDone = completionHandler
        Downloads.shared.start()
    }
}

struct RootView: View {
    @ObservedObject private var store = Store.shared
    @ObservedObject private var still = Still.shared
    var body: some View {
        landscape.frame(width: still.size?.width, height: still.size?.height).task {
            #if DEBUG
            // Probelauf: Querformat ohne Drehen des Geräts
            let e = ProcessInfo.processInfo.environment
            guard e["MYIPTV_LAND"] != nil || e["MYIPTV_TURN"] != nil, let s = UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene }).first else { return }
            s.requestGeometryUpdate(.iOS(interfaceOrientations: .landscapeRight)) { NSLog("MyIPTV Drehung: %@", $0.localizedDescription) }
            #endif
        }
    }
    @ViewBuilder private var landscape: some View {
        #if DEBUG
        // das iPad lässt sich per Programm nicht drehen: Querformat verkleinert zeigen
        if ProcessInfo.processInfo.environment["MYIPTV_LAND"] != nil, UIDevice.current.userInterfaceIdiom == .pad {
            GeometryReader { g in content.frame(width: 1194, height: 810).clipped().scaleEffect(g.size.width / 1194).frame(width: g.size.width, height: g.size.height) }
        } else { content }
        #else
        content
        #endif
    }
    @ViewBuilder private var content: some View {
        if store.active == nil { Screen { LoginView(edit: nil, first: true) } } else { HomeView().id(store.activeHash) }
    }
}
