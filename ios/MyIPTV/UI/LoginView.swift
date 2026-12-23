import SwiftUI

/// Playliste anlegen oder bearbeiten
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
        VStack(spacing: 0) {
            if first { Text("MyIPTV").sp(26, .bold).padding(.top, 18) } else { PageHead(title: edit == nil ? "Profil hinzufügen" : "Profil bearbeiten").padding(.horizontal, 12).padding(.top, 8) }
            form.frame(maxWidth: 640)
        }
        .frame(maxWidth: .infinity)
    }
    private var form: some View {
        Form {
            Group {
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
            }.listRowBackground(Color.white.opacity(0.1))
        }
        .scrollContentBackground(.hidden).tint(Theme.shared.selText)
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
