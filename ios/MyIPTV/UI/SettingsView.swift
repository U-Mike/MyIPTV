import SwiftUI

struct SettingsView: View {
    @ObservedObject private var store = Store.shared
    @ObservedObject private var sync = Sync.shared
    @AppStorage("season") private var season = "auto"
    @AppStorage("audio_lang") private var language = "de,deu,ger"
    @State private var expiry: String = "…"
    @State private var reloading = false
    @State private var deleting: Profile?

    var body: some View {
        List {
            Section("Playlisten") {
                ForEach(store.profiles) { p in
                    HStack {
                        Button { store.activate(p) } label: {
                            HStack {
                                Image(systemName: p.hash == store.activeHash ? "checkmark.circle.fill" : "circle").foregroundStyle(p.hash == store.activeHash ? .green : .secondary)
                                VStack(alignment: .leading) { Text(p.name); Text(p.type == .xtream ? "Xtream · \(URL(string: p.url)?.host ?? "")" : "M3U-Playlist").font(.caption).foregroundStyle(.secondary) }
                                Spacer()
                            }.contentShape(.rect)
                        }.buttonStyle(.plain)
                        NavigationLink { LoginView(edit: p, first: false) } label: { EmptyView() }.frame(width: 24).accessibilityLabel("Bearbeiten")
                    }
                    .swipeActions { Button("Löschen", role: .destructive) { deleting = p } }
                }
                NavigationLink { LoginView(edit: nil, first: false) } label: { Label("Playlist hinzufügen", systemImage: "plus") }
                if store.active?.type == .xtream { LabeledContent("Zugang gültig bis", value: expiry) }
                Button { Task { reloading = true; await store.source?.reload(); _ = try? await store.source?.items(.live, categoryAll); reloading = false } } label: {
                    HStack { Label("Playlist neu laden", systemImage: "arrow.clockwise"); Spacer(); if reloading { ProgressView() } }
                }.disabled(reloading)
            }
            Section {
                LabeledContent("Gefundene Geräte", value: "\(sync.devices)")
                LabeledContent("Letzter Abgleich", value: sync.lastSync?.formatted(date: .omitted, time: .shortened) ?? "–")
                Button("Jetzt abgleichen", systemImage: "arrow.triangle.2.circlepath") { sync.syncNow() }.disabled(sync.devices == 0)
            } header: { Text("Abgleich im Heimnetz") } footer: {
                Text("Playlisten samt Zugangsdaten, Favoriten, Weiterschauen und ausgeblendete Kategorien werden mit den anderen MyIPTV-Geräten im selben WLAN abgeglichen. Eine hier gelöschte Playlist verschwindet auch dort.")
            }
            Section("Wiedergabe") {
                Picker("Bevorzugte Tonspur", selection: $language) {
                    Text("Deutsch").tag("de,deu,ger"); Text("Englisch").tag("en,eng"); Text("Vorgabe des Senders").tag("any")
                }
                LabeledContent("Aufnahmen anderer Geräte", value: store.shareToken.isEmpty ? "nicht eingerichtet" : "werden beachtet")
            }
            Section("Darstellung") {
                Picker("Jahreszeit im Startbild", selection: $season) { ForEach(["auto", "spring", "summer", "autumn", "winter"], id: \.self) { Text(SkyView.seasons[$0]!).tag($0) } }
            }
            Section { LabeledContent("Version", value: Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "") } footer: {
                Text("Wiedergabe mit VLCKit von VideoLAN (LGPL 2.1).")
            }
        }
        .scrollContentBackground(.hidden).page()
        .navigationTitle("Einstellungen").navigationBarTitleDisplayMode(.inline)
        .task(id: store.activeHash) { expiry = await store.source?.expiry()?.formatted(date: .long, time: .omitted) ?? "unbekannt oder unbegrenzt" }
        .confirmationDialog("Playlist „\(deleting?.name ?? "")“ löschen?", isPresented: Binding(get: { deleting != nil }, set: { if !$0 { deleting = nil } }), titleVisibility: .visible, presenting: deleting) { p in
            Button("Auf allen Geräten löschen", role: .destructive) { store.delete(p) }
        } message: { _ in Text("Sie wird beim nächsten Abgleich auch auf den anderen MyIPTV-Geräten gelöscht.") }
    }
}

struct LoginView: View {
    let edit: Profile?
    let first: Bool
    @Environment(\.dismiss) private var dismiss
    @State private var type = ProfileType.xtream
    @State private var name = ""
    @State private var server = LoginView.servers[0]
    @State private var url = ""
    @State private var user = ""
    @State private var pass = ""
    @State private var busy = false
    @State private var error: String?
    /// Dieselbe Auswahl wie in der Android-App
    static let servers = ["http://hd-max.org:8080", "http://mxhd.asia:8080", "http://germantv.live:8080"]

    var body: some View {
        Form {
            if first {
                Section {
                    Label("Ist ein anderes MyIPTV-Gerät im selben WLAN eingeschaltet, kommen Playliste und Favoriten automatisch. Dafür den Zugriff auf das lokale Netzwerk erlauben.", systemImage: "wifi").font(.callout)
                }
            }
            Section {
                Picker("Art", selection: $type) { Text("Xtream Codes").tag(ProfileType.xtream); Text("M3U-Playlist").tag(ProfileType.m3u) }.pickerStyle(.segmented)
                TextField("Name (frei wählbar)", text: $name)
                if type == .xtream {
                    Picker("Server", selection: $server) { ForEach(Self.servers, id: \.self) { Text(URL(string: $0)?.host ?? $0).tag($0) }; Text("Anderer Server").tag("") }
                    if server.isEmpty { address("http://server:port") }
                    TextField("Benutzername", text: $user).textContentType(.username).textInputAutocapitalization(.never).autocorrectionDisabled()
                    SecureField("Passwort", text: $pass).textContentType(.password)
                } else { address("Adresse der Playlist") }
            }
            if let error { Section { Text(error).foregroundStyle(.orange) } }
            Section {
                Button { Task { await save() } } label: { HStack { Spacer(); if busy { ProgressView() } else { Text(edit == nil ? "Anmelden" : "Speichern").bold() }; Spacer() } }
                    .disabled(busy || (type == .xtream ? user.isEmpty || pass.isEmpty || (server.isEmpty && url.isEmpty) : url.isEmpty))
            }
        }
        .scrollContentBackground(.hidden).page()
        .navigationTitle(first ? "MyIPTV" : edit == nil ? "Neue Playlist" : "Playlist bearbeiten")
        .onAppear {
            guard let e = edit, name.isEmpty else { return }
            type = e.type; name = e.name; user = e.user; pass = e.pass; url = e.url
            server = Self.servers.contains(e.url) ? e.url : ""
        }
    }
    private func address(_ t: String) -> some View { TextField(t, text: $url).keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled() }

    private func save() async {
        busy = true; error = nil
        defer { busy = false }
        var u = (type == .xtream && !server.isEmpty ? server : url).trimmingCharacters(in: .whitespacesAndNewlines)
        if !u.lowercased().hasPrefix("http") { u = "http://" + u }
        if type == .xtream {
            for end in ["/player_api.php", "/get.php", "/xmltv.php"] { if let r = u.range(of: end) { u = String(u[..<r.lowerBound]) } }
            while u.hasSuffix("/") { u.removeLast() }
        }
        let n = name.trimmingCharacters(in: .whitespaces)
        let p = Profile(name: n.isEmpty ? "Meine Playlist" : n, type: type, url: u, user: type == .xtream ? user.trimmingCharacters(in: .whitespaces) : "", pass: type == .xtream ? pass : "")
        if let e = edit, e.key == p.key, e.pass == p.pass {
            if e != p { Store.shared.save(p, replacing: e) }
            dismiss(); return
        }
        do {
            try await makeSource(p).check()
            Store.shared.save(p, replacing: edit)
            if !first { dismiss() }
        } catch { self.error = error.plain }
    }
}
