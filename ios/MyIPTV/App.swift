import SwiftUI

@main
struct MyIPTVApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var delegate
    @Environment(\.scenePhase) private var phase
    var body: some Scene {
        WindowGroup {
            RootView().preferredColorScheme(.dark).tint(Look.accent).environment(\.locale, Locale(identifier: "de_DE"))
        }
        .onChange(of: phase) {
            if phase == .active { Sync.shared.start(); Downloads.shared.start() }
            if phase == .background { Sync.shared.stop() }
        }
    }
}

final class AppDelegate: NSObject, UIApplicationDelegate {
    func application(_ a: UIApplication, handleEventsForBackgroundURLSession id: String, completionHandler: @escaping () -> Void) {
        Downloads.shared.backgroundDone = completionHandler
        Downloads.shared.start()
    }
}

struct RootView: View {
    @ObservedObject private var store = Store.shared
    var body: some View {
        if store.active == nil { NavigationStack { LoginView(edit: nil, first: true) } } else { HomeView().id(store.activeHash) }
    }
}
