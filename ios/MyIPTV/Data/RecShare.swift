import Foundation

/// Liest die geteilte Aufnahmeliste (privates Repo MyIPTV-Daten): Der Zugang erlaubt nur eine Verbindung, Schauen auf dem
/// iPhone würde also eine laufende Aufnahme auf dem Fire TV Stick abbrechen. Hier wird nur gelesen, nie geschrieben.
actor RecShare {
    static let shared = RecShare()

    struct Entry: Sendable {
        let device: String, title: String, channel: String, acct: String, sid: String, icon: String
        /// Sendezeit ohne Vor- und Nachlauf
        let show: Date, showEnd: Date
        let start: Date, end: Date
        let running: Bool
        /// letzte Meldung des Geräts
        let seen: Date
        var key: String { "\(device)|\(acct)|\(start.timeIntervalSince1970)" }
    }

    private var etag = ""
    private var files: [String: (sha: String, list: [Entry])] = [:]
    private var fetched = Date.distantPast
    private let base = "https://api.github.com/repos/U-Mike/MyIPTV-Daten/contents/geraete"

    /// Prüfsumme des Zugangs wie `RecShare.keyOf` in Android: Server, Port und Benutzer – ohne Passwort
    static func account(_ p: Profile) -> String? {
        guard p.type == .xtream, let u = URLComponents(string: p.url), let h = u.host?.lowercased() else { return nil }
        let port = u.port ?? (u.scheme?.lowercased() == "https" ? 443 : 80)
        return String(sha256("\(h):\(port)|\(p.user)").prefix(12))
    }

    private func get(_ url: String, _ token: String, raw: Bool) async -> (code: Int, data: Data, etag: String) {
        guard let u = URL(string: url) else { return (-1, Data(), "") }
        var r = URLRequest(url: u, timeoutInterval: 6)
        r.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        r.setValue(raw ? "application/vnd.github.raw+json" : "application/vnd.github+json", forHTTPHeaderField: "Accept")
        if !raw, !etag.isEmpty { r.setValue(etag, forHTTPHeaderField: "If-None-Match") }
        guard let (d, resp) = try? await Http.session.data(for: r), let h = resp as? HTTPURLResponse else { return (-1, Data(), "") }
        return (h.statusCode, d, h.value(forHTTPHeaderField: "ETag") ?? "")
    }

    /// false = Stand unbekannt (kein Schlüssel oder GitHub nicht erreichbar)
    func refresh(maxAge: TimeInterval = 0) async -> Bool {
        let token = await Store.shared.shareToken
        guard !token.isEmpty else { return false }
        if Date().timeIntervalSince(fetched) < maxAge { return true }
        let r = await get(base, token, raw: false)
        if r.code == 304 { fetched = Date(); return true }
        guard r.code == 200, let arr = try? JSONSerialization.jsonObject(with: r.data) as? [[String: Any]] else { return false }
        var seen = Set<String>()
        for f in arr {
            let name = f.str("name"), sha = f.str("sha")
            guard name.hasSuffix(".json") else { continue }
            seen.insert(name)
            if files[name]?.sha == sha { continue }
            let d = await get("\(base)/\(name)", token, raw: true)
            guard d.code == 200, let o = try? JSONSerialization.jsonObject(with: d.data) as? [String: Any] else { return false }
            let at = Date(timeIntervalSince1970: Double(o.int("t")) / 1000)
            func ms(_ e: [String: Any], _ k: String, _ or: String) -> Date { Date(timeIntervalSince1970: Double(e.int(k) > 0 ? e.int(k) : e.int(or)) / 1000) }
            func entry(_ e: [String: Any], _ run: Bool) -> Entry {
                Entry(device: o.str("name").isEmpty ? "Anderes Gerät" : o.str("name"), title: Titles.clean(e.str("title")), channel: e.str("ch"),
                      acct: e.str("acct"), sid: e.str("sid"), icon: e.str("icon"), show: ms(e, "show", "start"), showEnd: ms(e, "showEnd", "end"),
                      start: Date(timeIntervalSince1970: Double(e.int("start")) / 1000),
                      end: Date(timeIntervalSince1970: Double(e.int("end")) / 1000), running: run, seen: at)
            }
            files[name] = (sha, o.list("plans").map { entry($0, false) } + (o.dict("rec").map { [entry($0, true)] } ?? []))
        }
        files = files.filter { seen.contains($0.key) }
        etag = r.etag
        fetched = Date()
        return true
    }

    /// alle laufenden und kommenden Aufnahmen, frühere zuerst
    func all() -> [Entry] { files.values.flatMap(\.list).filter { $0.end > Date() }.sorted { $0.start < $1.start } }

    /// Aufnahme eines anderen Geräts, die gerade über diesen Zugang läuft
    func running(_ acct: String) -> Entry? {
        let now = Date()
        return files.values.flatMap(\.list).first { e in
            guard e.acct == acct, now < e.end else { return false }
            if e.running { return true }
            // geplant und begonnen; meldet sich das Gerät drei Minuten nach Beginn nicht, ist es wohl aus
            return now >= e.start && !(now.timeIntervalSince(e.start) > 180 && e.seen < e.start)
        }
    }

    /// nächste geplante Aufnahme innerhalb von `seconds`
    func upcoming(_ acct: String, within seconds: TimeInterval) -> Entry? {
        let now = Date()
        return files.values.flatMap(\.list).filter { !$0.running && $0.acct == acct && $0.start > now && $0.start < now + seconds }
            .min { $0.start < $1.start }
    }
}

/// Aufnahmen der anderen Geräte für die Anzeige: rot = läuft, gelb = geplant (wie `RecDots` in Android)
@MainActor
final class RecBoard: ObservableObject {
    static let shared = RecBoard()
    struct Dots: OptionSet { let rawValue: Int; static let running = Dots(rawValue: 1), planned = Dots(rawValue: 2) }
    @Published private(set) var list: [RecShare.Entry] = []

    func refresh() async {
        guard await RecShare.shared.refresh(maxAge: 110) else { return }
        list = await RecShare.shared.all()
    }
    private var mine: [RecShare.Entry] {
        guard let p = Store.shared.active, let a = RecShare.account(p) else { return [] }
        return list.filter { $0.acct == a }
    }
    private func dots(_ l: [RecShare.Entry]) -> Dots {
        l.reduce(into: Dots()) { $0.insert($1.running || $1.start <= Date() ? .running : .planned) }
    }
    var any: Dots { dots(mine) }
    func state(_ ids: [String]) -> Dots { list.isEmpty ? [] : dots(mine.filter { ids.contains($0.sid) }) }
    /// nur die Sendung selbst, nicht die danach
    func state(_ ids: [String], _ e: EpgEntry) -> Dots { list.isEmpty ? [] : dots(mine.filter { ids.contains($0.sid) && $0.show < e.end && $0.showEnd > e.start }) }
}
