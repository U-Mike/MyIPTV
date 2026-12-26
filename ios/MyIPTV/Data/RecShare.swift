import Foundation
import UIKit

/// Geteilte Aufnahmeliste (privates Repo MyIPTV-Daten), gleiches Format wie `ui/RecShare.kt`: Jedes Gerät schreibt nur seine
/// eigene Datei. iPhone und iPad nehmen nie selbst auf (Rolle „none“), sie schicken Aufträge an das Aufnahmegerät und
/// Antworten an laufende bzw. geplante Aufnahmen. In der Datei stehen keine Zugangsdaten.
actor RecShare {
    static let shared = RecShare()

    struct Entry: Sendable {
        var dev = ""
        let device: String, title: String, channel: String, acct: String, sid: String, icon: String
        /// Sendezeit ohne Vor- und Nachlauf
        let show: Date, showEnd: Date
        let start: Date, end: Date
        let running: Bool
        /// letzte Meldung des Geräts
        let seen: Date
        var pid: Int64 = 0, rk = ""
        /// eigener Auftrag, noch nicht angenommen
        var oid = ""
        /// Profil, zu dem die Aufnahme gehört; ältere Versionen schreiben nur den Zugang
        var own = ""
        var owner: String { own.isEmpty ? acct : own }
        var pending: Bool { !oid.isEmpty }
        var key: String { dev + "|" + (!rk.isEmpty ? "r:" + rk : pending ? "o:" + oid : "p:\(pid)|\(ms(start))") }
    }
    struct Target: Sendable, Hashable { let id: String, name: String }
    struct Alt: Sendable, Hashable { let sid: String, name: String }
    /// Aufnahme, aus der nichts wurde, mit Grund
    struct Missed: Sendable, Identifiable {
        let id: String, kind: String, title: String, icon: String, start: Date, end: Date, why: String, device: String
        /// Profil; leer = unbekannt
        var owner = ""
        var label: String { kind == "missed" ? "Verpasst" : kind == "skipped" ? "Ausgelassen" : kind == "rejected" ? "Abgelehnt" : "Fehler" }
        var headline: String { "Aufnahme " + (kind == "failed" ? "fehlgeschlagen" : label.lowercased()) }
    }
    struct Order: Codable, Sendable {
        var oid: String, dev: String, name: String, action: String, t: Int64, acct: String, sid: String, ch: String, title: String, icon: String
        var show: Int64, showEnd: Int64, st = "", desc = "", pid: Int64 = 0, ref = "", alts: [[String]] = []
        var json: [String: Any] {
            ["oid": oid, "dev": dev, "name": name, "do": action, "t": t, "acct": acct, "sid": sid, "ch": ch, "title": title, "icon": icon, "show": show, "showEnd": showEnd,
             "st": st, "desc": desc, "pid": pid, "ref": ref, "alts": alts.map { ["sid": $0[0], "ch": $0[1]] }]
        }
    }
    private struct Answer: Codable {
        var dev: String, pid: Int64, rk: String, action: String, t: Int64
        var json: [String: Any] { ["dev": dev, "pid": pid, "rk": rk, "do": action, "t": t] }
    }
    private struct Rejected: Codable { var id, kind, title, icon: String; var start, end: Int64; var why, device: String; var owner: String? }
    private struct Device {
        let id: String, name: String, t: Int64, list: [Entry], accepts: Bool, role: String, accts: Set<String>
        let results: [(oid: String, ok: Bool, why: String, t: Int64)]
        let missed: [Missed], dismissed: Set<String>
    }
    /// alles für die Anzeige auf einmal
    struct State: Sendable { var list: [Entry] = [], missed: [Missed] = [], targets: [String: [Target]] = [:], problem: String? }

    static let before: TimeInterval = 60, after: TimeInterval = 300
    private static let keep: Int64 = 7 * 86_400_000, day: Int64 = 86_400_000

    private var etag = ""
    private var files: [String: (sha: String, dev: Device)] = [:]
    private var lan: [String: Device] = [:]
    private var others: [String: Device] = [:]
    private var fetched = Date.distantPast
    private var ownSha: String?
    private var problem: String?
    private var sending: Task<Bool, Never>?

    // Eigenes, übersteht Neustarts
    private var orders: [Order] = RecShare.load("orders") { didSet { Self.save("orders", orders) } }
    private var answers: [Answer] = RecShare.load("answers") { didSet { Self.save("answers", answers) } }
    private var rejected: [Rejected] = RecShare.load("rejected") { didSet { Self.save("rejected", rejected) } }
    private var gone: [String: Int64] = UserDefaults.standard.dictionary(forKey: "rec_gone") as? [String: Int64] ?? [:] { didSet { UserDefaults.standard.set(gone, forKey: "rec_gone") } }
    private static func load<T: Decodable>(_ k: String) -> [T] { UserDefaults.standard.data(forKey: "rec_" + k).flatMap { try? JSONDecoder().decode([T].self, from: $0) } ?? [] }
    private static func save<T: Encodable>(_ k: String, _ v: [T]) { UserDefaults.standard.set(try? JSONEncoder().encode(v), forKey: "rec_" + k) }

    static let me: String = {
        let d = UserDefaults.standard
        if let i = d.string(forKey: "sync_id") { return i }
        let i = String(UUID().uuidString.lowercased().prefix(8)); d.set(i, forKey: "sync_id"); return i
    }()

    private let base: String = {
        #if DEBUG
        if let t = ProcessInfo.processInfo.environment["MYIPTV_SHARE"] { return t }
        #endif
        return "https://api.github.com/repos/U-Mike/MyIPTV-Daten/contents/geraete"
    }()

    /// Prüfsumme des Zugangs wie `RecShare.keyOf` in Android: Server, Port und Benutzer – ohne Passwort
    static func account(_ p: Profile) -> String? {
        guard p.type == .xtream, let u = URLComponents(string: p.url), let h = u.host?.lowercased() else { return nil }
        let port = u.port ?? (u.scheme?.lowercased() == "https" ? 443 : 80)
        return String(sha256("\(h):\(port)|\(p.user)").prefix(12))
    }

    /// Kennung des Profils, zu dem Aufnahmen gehören – wie `ui/Owners.kt` in Android
    static func owner(_ p: Profile) -> String { account(p) ?? "m" + String(sha256(p.key).prefix(12)) }

    // MARK: Lesen

    private func request(_ method: String, _ url: String, _ token: String, raw: Bool = false, tag: String = "", body: Data? = nil) async -> (code: Int, data: Data, etag: String) {
        guard let u = URL(string: url) else { return (-1, Data(), "") }
        var r = URLRequest(url: u, timeoutInterval: body == nil ? 6 : 12)
        r.httpMethod = method; r.httpBody = body
        r.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        r.setValue(raw ? "application/vnd.github.raw+json" : "application/vnd.github+json", forHTTPHeaderField: "Accept")
        if body != nil { r.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type") }
        if !tag.isEmpty { r.setValue(tag, forHTTPHeaderField: "If-None-Match") }
        guard let (d, resp) = try? await Http.session.data(for: r), let h = resp as? HTTPURLResponse else { return (-1, Data(), "") }
        return (h.statusCode, d, h.value(forHTTPHeaderField: "ETag") ?? "")
    }

    /// false = Stand unbekannt (kein Schlüssel oder GitHub nicht erreichbar)
    func refresh(maxAge: TimeInterval = 0) async -> Bool {
        let token = await Store.shared.shareToken
        guard !token.isEmpty else { return false }
        if Date().timeIntervalSince(fetched) < maxAge { return true }
        let r = await request("GET", base, token, tag: etag)
        if r.code == 401 || r.code == 403 { problem = "Schlüssel ungültig oder abgelaufen"; await RecBoard.shared.show(state(), []) }
        if r.code != 304 {
            guard r.code == 200, let arr = try? JSONSerialization.jsonObject(with: r.data) as? [[String: Any]] else { return false }
            var seen = Set<String>()
            for f in arr {
                let name = f.str("name"), sha = f.str("sha")
                guard name.hasSuffix(".json") else { continue }
                let id = String(name.dropLast(5))
                if id == Self.me { ownSha = sha; continue }
                seen.insert(id)
                if files[id]?.sha == sha { continue }
                let d = await request("GET", "\(base)/\(name)", token, raw: true)
                guard d.code == 200, let o = try? JSONSerialization.jsonObject(with: d.data) as? [String: Any] else { return false }
                files[id] = (sha, Self.parse(id, o))
            }
            files = files.filter { seen.contains($0.key) }
            etag = r.etag
        }
        fetched = Date(); problem = nil
        await evaluate()
        // letzter Versuch gescheitert oder die App war zu schnell weg: nachholen
        Task { _ = await self.publish() }
        return true
    }

    /// Datei eines anderen Geräts aus dem Heimnetz-Abgleich
    func mergeLan(_ d: Data) async {
        guard let o = try? JSONSerialization.jsonObject(with: d) as? [String: Any], case let id = o.str("id"), !id.isEmpty, id != Self.me else { return }
        let n = Self.parse(id, o)
        if let c = others[id], c.t >= n.t { return }
        lan[id] = n
        await evaluate()
    }

    private static func parse(_ id: String, _ o: [String: Any]) -> Device {
        let name = o.str("name").isEmpty ? "Anderes Gerät" : o.str("name"), at = date(o.int("t"))
        func entry(_ e: [String: Any], _ run: Bool) -> Entry {
            Entry(dev: id, device: name, title: Titles.clean(e.str("title")), channel: e.str("ch"), acct: e.str("acct"), sid: e.str("sid"), icon: e.str("icon"),
                  show: date(e.int("show") > 0 ? e.int("show") : e.int("start")), showEnd: date(e.int("showEnd") > 0 ? e.int("showEnd") : e.int("end")),
                  start: date(e.int("start")), end: date(e.int("end")), running: run, seen: at, pid: e.int("pid"), rk: run ? e.str("rk") : "", own: e.str("own"))
        }
        return Device(id: id, name: name, t: o.int("t"), list: o.list("plans").map { entry($0, false) } + (o.dict("rec").map { [entry($0, true)] } ?? []),
                      accepts: o.bool("accepts"), role: o.str("role"), accts: Set((o["accts"] as? [String]) ?? []),
                      results: o.list("results").map { ($0.str("oid"), $0.bool("ok"), $0.str("why"), $0.int("t")) },
                      missed: o.list("missed").map { Missed(id: $0.str("id"), kind: $0.str("kind"), title: Titles.clean($0.str("title")), icon: $0.str("icon"), start: date($0.int("start")), end: date($0.int("end")), why: $0.str("why"), device: name, owner: $0.str("own")) },
                      dismissed: Set((o["dismissed"] as? [String]) ?? []))
    }

    /// Ergebnisse der eigenen Aufträge auswerten (wie `processIncoming`)
    private func evaluate() async {
        others = files.mapValues { $0.dev }.merging(lan) { $0.t >= $1.t ? $0 : $1 }
        let now = nowMs()
        var done = Set<String>(), notes: [String] = []
        for o in orders {
            let target = others[o.dev], name = target?.name ?? o.name, r = target?.results.first { $0.oid == o.oid }
            let planned = o.action == "add" && target?.list.contains { $0.acct == o.acct && $0.sid == o.sid && ms($0.show) == o.show } == true
            let end = o.showEnd + 300_000, title = Titles.clean(o.title)
            if let r, !r.ok {
                let why = r.why.hasSuffix(".") ? String(r.why.dropLast()) : r.why
                if o.action == "add" {
                    rejected.append(Rejected(id: "o:" + o.oid, kind: r.t >= end ? "missed" : "rejected", title: o.title, icon: o.icon, start: o.show, end: o.showEnd, why: "„\(name)“: \(why).", device: name, owner: o.acct))
                    notes.append("„\(name)“ hat die Aufnahme „\(title)“ nicht angenommen: \(why)")
                } else { notes.append("„\(name)“ hat „\(title)“ nicht gelöscht: \(why)") }
            } else if r != nil || planned {
                if o.action == "add", end > now { notes.append("„\(name)“ hat die Aufnahme „\(title)“ übernommen") }
            } else if o.action == "add" ? now - end <= Self.keep : now - o.t <= Self.day { continue }
            done.insert(o.oid)
        }
        if !done.isEmpty { orders.removeAll { done.contains($0.oid) }; changed() }
        let dead = others.values.reduce(into: Set(gone.keys)) { $0.formUnion($1.dismissed) }
        if rejected.contains(where: { dead.contains($0.id) || now - $0.end > Self.keep }) { rejected.removeAll { dead.contains($0.id) || now - $0.end > Self.keep } }
        await RecBoard.shared.show(state(), notes)
    }

    // MARK: Favoriten und Kategorien (wie `ui/ListShare.kt` in Android)

    private var lists: [String: (etag: String, sha: String?, body: Data)] = [:]
    private var listsAt: [String: Date] = [:]
    private var dirty = Set<String>()
    private var listing: Task<Void, Never>?

    /// Favoriten und ausgeblendete Kategorien über GitHub abgleichen – auch unterwegs. Je Profil eine gemeinsame Datei,
    /// je Eintrag gilt die jüngere Änderung. `changed`: Profil, an dem hier gerade etwas geändert wurde.
    func syncLists(changed: String? = nil) async {
        if let changed { dirty.insert(changed) }
        // nacheinander, sonst überholen sich zwei Abgleiche
        let before = listing
        let t = Task { await before?.value; await self.runLists() }
        listing = t
        await t.value
    }

    private func runLists() async {
        let (token, all, active) = await MainActor.run { (Store.shared.shareToken, Store.shared.profiles, Store.shared.activeHash) }
        guard !token.isEmpty else { return }
        for p in all where p.type == .xtream {
            let due = p.hash == active && Date().timeIntervalSince(listsAt[p.hash] ?? .distantPast) > 60
            if dirty.contains(p.hash) || due { await syncList(p, token) }
        }
    }

    private func syncList(_ p: Profile, _ token: String) async {
        let id = Self.owner(p), url = base.replacingOccurrences(of: "/geraete", with: "/listen") + "/\(id).json"
        for _ in 0..<4 {
            let r = await request("GET", url, token, tag: lists[id]?.etag ?? "")
            switch r.code {
            case 304: break
            case 200:
                guard let o = try? JSONSerialization.jsonObject(with: r.data) as? [String: Any] else { return }
                let text = o.str("content")
                // über 1 MB liefert GitHub hier keinen Inhalt – dann nichts überschreiben
                if text.isEmpty, o.int("size") > 0 { return }
                lists[id] = (r.etag, o.str("sha"), Data(base64Encoded: text, options: .ignoreUnknownCharacters) ?? Data())
            case 404: lists[id] = ("", nil, Data())
            default: return
            }
            guard let now = lists[id] else { return }
            // erst abhaken, dann den eigenen Stand lesen: eine Änderung währenddessen kommt beim nächsten Mal mit
            dirty.remove(p.hash)
            guard let body = await Self.mergeList(p.hash, now.body) else { listsAt[p.hash] = Date(); return }
            let name = await UIDevice.current.name
            var b: [String: Any] = ["message": "\(name): Favoriten und Kategorien", "content": body.base64EncodedString()]
            if let sha = now.sha { b["sha"] = sha }
            guard let json = try? JSONSerialization.data(withJSONObject: b) else { return }
            let w = await request("PUT", url, token, body: json)
            switch w.code {
            case 200, 201:
                lists[id] = ("", (try? JSONSerialization.jsonObject(with: w.data) as? [String: Any])?.dict("content")?.str("sha"), body)
                listsAt[p.hash] = Date()
                return
            case 409, 422:
                // gleichzeitig hat ein anderes Gerät geschrieben: dessen Stand holen und noch einmal
                dirty.insert(p.hash); lists[id] = nil
                try? await Task.sleep(for: .seconds(Double.random(in: 0.5...2)))
            default: dirty.insert(p.hash); return
            }
        }
    }

    /// fremden Stand übernehmen; liefert den eigenen, wenn darin etwas Jüngeres steht (dann hochladen), sonst nil
    @MainActor private static func mergeList(_ hash: String, _ remote: Data) -> Data? {
        let s = Store.shared, o = (try? JSONSerialization.jsonObject(with: remote) as? [String: Any]) ?? [:]
        let fav = o.dict("fav") ?? [:], hidden = o.dict("hidden") ?? [:]
        s.apply(hash, .fav, fav)
        for k in Kind.allCases {
            if let h = hidden.dict(k.rawValue), let ids = h["ids"] as? [Any] { s.applyHidden(k, Set(ids.map { "\($0)" }), h.int("t"), hash) }
        }
        let mine = s.logJSON(hash, .fav)
        var h: [String: Any] = [:], newer = mine.contains { ($0.value as? [String: Any])?.int("t") ?? 0 > fav.dict($0.key)?.int("t") ?? 0 }
        for k in Kind.allCases {
            let v = s.hidden(k, hash)
            h[k.rawValue] = ["t": v.t, "ids": v.ids.sorted()] as [String: Any]
            if v.t > hidden.dict(k.rawValue)?.int("t") ?? 0 { newer = true }
        }
        guard newer else { return nil }
        // Einträge, die diese Version nicht lesen kann, stehen lassen
        return try? JSONSerialization.data(withJSONObject: ["app": "MyIPTV", "v": 1, "fav": fav.merging(mine) { $1 }, "hidden": h] as [String: Any], options: .sortedKeys)
    }

    // MARK: Abfragen

    private func state() -> State {
        var t: [String: [Target]] = [:]
        let ok = others.values.filter(\.accepts), all = ok.contains { $0.role == "all" } ? ok.filter { $0.role == "all" } : ok
        for d in all.sorted(by: { $0.name.lowercased() < $1.name.lowercased() }) { for a in d.accts { t[a, default: []].append(Target(id: d.id, name: d.name)) } }
        return State(list: current().sorted { $0.start < $1.start }, missed: missed(), targets: t, problem: problem)
    }

    private func deleting(_ e: Entry) -> Bool {
        !e.running && orders.contains { $0.action == "del" && $0.dev == e.dev && (($0.pid != 0 && $0.pid == e.pid) || ($0.acct == e.acct && $0.sid == e.sid && $0.show == ms(e.show))) }
    }
    private func answered(_ e: Entry) -> Bool { answers.contains { $0.dev == e.dev && (($0.pid != 0 && $0.pid == e.pid) || (!$0.rk.isEmpty && $0.rk == e.rk)) } }

    /// laufende und kommende Aufnahmen aller Geräte, dazu eigene offene Aufträge
    private func current() -> [Entry] {
        let now = Date()
        var out: [Entry] = []
        for d in others.values { out += d.list.filter { $0.end > now && !deleting($0) } }
        for o in orders where o.action == "add" && date(o.showEnd + 300_000) > now {
            out.append(            Entry(dev: o.dev, device: others[o.dev]?.name ?? o.name, title: Titles.clean(o.title), channel: o.ch, acct: o.acct, sid: o.sid, icon: o.icon, show: date(o.show), showEnd: date(o.showEnd),
                  start: date(o.show - 60_000), end: date(o.showEnd + 300_000), running: false, seen: date(o.t), oid: o.oid))
        }
        return out
    }

    /// Aufnahme eines anderen Geräts, die gerade über diesen Zugang läuft
    func running(_ acct: String) -> Entry? {
        let now = Date()
        return current().first { e in
            guard e.acct == acct, !answered(e) else { return false }
            if e.running { return true }
            // geplant und begonnen; meldet sich das Gerät drei Minuten nach Beginn nicht, ist es wohl aus
            return now >= e.start && (e.pending || !(now.timeIntervalSince(e.start) > 180 && e.seen < e.start))
        }
    }

    /// nächste geplante Aufnahme innerhalb von `seconds`
    func upcoming(_ acct: String, within seconds: TimeInterval) -> Entry? {
        let now = Date()
        return current().filter { !$0.running && $0.acct == acct && $0.start > now && $0.start < now + seconds && !answered($0) }.min { $0.start < $1.start }
    }

    /// nimmt das Gerät noch auf bzw. hat es das noch vor?
    private func busy(_ f: Entry) -> Bool {
        others[f.dev]?.list.contains { $0.end > Date() && ((!f.rk.isEmpty && $0.rk == f.rk) || (f.pid != 0 && $0.pid == f.pid)) } ?? false
    }

    private func missed() -> [Missed] {
        let now = Date(), old = now.addingTimeInterval(-Double(Self.keep) / 1000)
        var l = rejected.map { Missed(id: $0.id, kind: $0.kind, title: Titles.clean($0.title), icon: $0.icon, start: date($0.start), end: date($0.end), why: $0.why, device: $0.device, owner: $0.owner ?? "") }
        l += others.values.flatMap(\.missed).filter { $0.end > old }
        for o in orders where o.action == "add" {
            let end = date(o.showEnd + 300_000), t = others[o.dev]
            guard end <= now, end > old, fetched >= end || (t.map { date($0.t) >= end } ?? false) else { continue }
            let n = t?.name ?? o.name
            l.append(Missed(id: "o:" + o.oid, kind: "missed", title: Titles.clean(o.title), icon: o.icon, start: date(o.show), end: date(o.showEnd), why: "„\(n)“ hat den Auftrag nicht bestätigt. Vermutlich war das Gerät aus, ohne Internet oder ist im Standby nicht aufgewacht.", device: n, owner: o.acct))
        }
        for d in others.values { for e in d.list {
            guard e.end > old, fetched >= e.end.addingTimeInterval(1200), date(d.t) < (e.running ? e.end : e.start) else { continue }
            l.append(Missed(id: e.pid != 0 ? "p:\(d.id)-\(e.pid)" : "r:\(d.id)-\(ms(e.show))", kind: e.running ? "failed" : "missed", title: e.title, icon: e.icon, start: e.show, end: e.showEnd,
                            why: e.running ? "„\(d.name)“ hat die Aufnahme begonnen, ihr Ende aber nicht gemeldet. Vielleicht ist das Gerät zwischendurch ausgegangen oder war ohne Internet."
                                : "„\(d.name)“ hatte die Aufnahme geplant, sich seitdem aber nicht gemeldet. Vermutlich war das Gerät aus, ohne Internet oder ist im Standby nicht aufgewacht.", device: d.name, owner: e.owner))
        } }
        let dead = others.values.reduce(into: Set(gone.keys)) { $0.formUnion($1.dismissed) }
        var seen = Set<String>()
        return l.filter { !dead.contains($0.id) && seen.insert($0.id).inserted }.sorted { $0.start > $1.start }
    }

    // MARK: Aufträge und Antworten

    /// Auftrag, eine Sendung aufzunehmen. nil = unterwegs, sonst der Grund, warum nicht
    func order(_ t: Target, _ acct: String, _ i: StreamItem, _ e: EpgEntry, _ alts: [Alt]) async -> String? {
        let start = e.start.addingTimeInterval(-Self.before), end = e.end.addingTimeInterval(Self.after)
        guard end > Date() else { return "Die Sendung ist schon vorbei." }
        if let f = current().first(where: { $0.acct == acct && $0.start < end && $0.end > start }) {
            if f.sid == i.id, f.show == e.start { return "„\(f.title)“ wird schon auf „\(f.device)“ aufgenommen." }
            return "Überschneidet sich mit der Aufnahme „\(f.title)“ auf „\(f.device)“ (\(f.start.clock)–\(f.end.clock) mit Vor- und Nachlauf). Der Zugang erlaubt nur einen Sender gleichzeitig."
        }
        let now = nowMs(), title = RecTitle.make(i.displayName, e.title, e.start)
        orders.append(Order(oid: "\(Self.me)-\(now)", dev: t.id, name: t.name, action: "add", t: now, acct: acct, sid: i.id, ch: i.displayName, title: title, icon: i.icon,
                            show: ms(e.start), showEnd: ms(e.end), st: e.title, desc: e.text, alts: alts.map { [$0.sid, $0.name] }))
        rejected.removeAll { $0.kind == "rejected" && $0.title == title }
        await sendOrders()
        return nil
    }

    /// geplante Aufnahme löschen lassen bzw. eigenen, noch nicht angenommenen Auftrag zurückziehen
    func cancel(_ e: Entry) async {
        let now = nowMs()
        if e.pending {
            guard let o = orders.first(where: { $0.oid == e.oid }) else { return }
            orders.removeAll { $0.oid == o.oid }
            var d = o; d.oid = "\(Self.me)-\(now)"; d.action = "del"; d.t = now; d.st = ""; d.desc = ""; d.pid = 0; d.ref = o.oid; d.alts = []
            orders.append(d)
        } else {
            guard !e.running, e.pid != 0 else { return }
            orders.append(Order(oid: "\(Self.me)-\(now)", dev: e.dev, name: e.device, action: "del", t: now, acct: e.acct, sid: e.sid, ch: e.channel, title: e.title, icon: e.icon, show: ms(e.show), showEnd: ms(e.showEnd), pid: e.pid))
        }
        await sendOrders()
    }
    private func sendOrders() async { changed(); await RecBoard.shared.show(state(), []) }

    /// laufende Aufnahme beenden („stop“) bzw. geplante auslassen („skip“). true = angekommen
    func answer(_ e: Entry, _ what: String) async -> Bool {
        let now = nowMs()
        answers = answers.filter { now - $0.t < Self.day } + [Answer(dev: e.dev, pid: e.pid, rk: e.rk, action: what, t: now)]
        await Store.shared.changedShare()
        for n in 0..<3 { if n > 0 { try? await Task.sleep(for: .seconds(2)) }; if await publish() { return true } }
        return false
    }

    /// Aufnahme beenden und warten, bis der Zugang frei ist (höchstens 90 s). nil = frei, sonst der Grund
    func release(_ e: Entry) async -> String? {
        if e.pending { await cancel(e); return nil }
        let sent = await answer(e, "stop")
        for _ in 0..<18 {
            try? await Task.sleep(for: .seconds(5))
            _ = await refresh()
            if !busy(e) { return nil }
        }
        return sent ? "„\(e.device)“ hat die Aufnahme noch nicht beendet." : "GitHub ist nicht erreichbar. „\(e.device)“ erfährt es nur über das Heimnetz."
    }

    func dismiss(_ id: String) async {
        let now = nowMs()
        gone = gone.filter { now - $0.value < 9 * Self.day }.merging([id: now]) { $1 }
        rejected.removeAll { $0.id == id }
        if id.hasPrefix("o:") { orders.removeAll { "o:" + $0.oid == id } }
        await sendOrders()
    }

    // MARK: eigene Datei

    private func changed() {
        Task {
            await Store.shared.changedShare()
            let id = await UIApplication.shared.beginBackgroundTask(withName: "Auftrag")
            for wait in [0.0, 5, 15] { if wait > 0 { try? await Task.sleep(for: .seconds(wait)) }; if await publish() { break } }
            await UIApplication.shared.endBackgroundTask(id)
        }
    }

    /// Inhalt ohne Zeitstempel; nil = es gibt nichts zu melden und gab es nie
    private func body() async -> [String: Any]? {
        let now = nowMs(), open = answers.filter { now - $0.t < Self.day }, d = UserDefaults.standard
        if orders.isEmpty, open.isEmpty, gone.isEmpty, d.string(forKey: "rec_text") == nil { return nil }
        let (name, accts) = await MainActor.run { (UIDevice.current.name, Store.shared.profiles.compactMap { RecShare.account($0) }) }
        return ["app": "MyIPTV", "v": 2, "id": Self.me, "name": name, "accepts": false, "role": "none", "accts": Array(Set(accts)).sorted(), "plans": [Any](),
                "answers": open.map(\.json), "orders": orders.map(\.json), "results": [Any](), "missed": [Any](), "dismissed": gone.filter { now - $0.value < 9 * Self.day }.keys.sorted()]
    }

    /// eigene Datei mit dem Zeitpunkt der letzten Änderung – gleich auf GitHub und im Heimnetz
    private func own() async -> (hash: String, data: Data)? {
        guard var b = await body(), let raw = try? JSONSerialization.data(withJSONObject: b, options: .sortedKeys) else { return nil }
        let d = UserDefaults.standard, h = sha256(String(decoding: raw, as: UTF8.self))
        if d.string(forKey: "rec_text") != h { d.set(h, forKey: "rec_text"); d.set(Int(nowMs()), forKey: "rec_t") }
        b["t"] = d.integer(forKey: "rec_t")
        return (try? JSONSerialization.data(withJSONObject: b, options: [.sortedKeys, .prettyPrinted])).map { (h, $0) }
    }
    func lanFile() async -> Data? {
        guard await !Store.shared.shareToken.isEmpty else { return nil }
        return await own()?.data
    }

    /// nacheinander schreiben – sonst überholt ein älterer Stand den neueren
    private func publish() async -> Bool {
        let before = sending
        let t = Task { _ = await before?.value; return await self.put() }
        sending = t
        return await t.value
    }
    private func put() async -> Bool {
        let token = await Store.shared.shareToken
        guard !token.isEmpty else { return false }
        guard let o = await own() else { return true }
        let d = UserDefaults.standard, url = "\(base)/\(Self.me).json"
        if d.string(forKey: "rec_sent") == o.hash { return true }
        let name = await UIDevice.current.name
        for _ in 0..<2 {
            var b: [String: Any] = ["message": "\(name): Aufträge", "content": o.data.base64EncodedString()]
            if let ownSha { b["sha"] = ownSha }
            guard let json = try? JSONSerialization.data(withJSONObject: b) else { return false }
            let r = await request("PUT", url, token, body: json)
            switch r.code {
            case 200, 201:
                ownSha = (try? JSONSerialization.jsonObject(with: r.data) as? [String: Any])?.dict("content")?.str("sha")
                d.set(o.hash, forKey: "rec_sent"); problem = nil
                return true
            case 409, 422:
                let g = await request("GET", url, token)
                ownSha = (try? JSONSerialization.jsonObject(with: g.data) as? [String: Any])?.str("sha")
            case 401: problem = "Schlüssel ungültig oder abgelaufen"; return false
            case 403, 404: problem = "Der Schlüssel darf nicht schreiben"; return false
            default: return false
            }
        }
        return false
    }
}

private func date(_ t: Int64) -> Date { Date(timeIntervalSince1970: Double(t) / 1000) }
private func ms(_ d: Date) -> Int64 { Int64((d.timeIntervalSince1970 * 1000).rounded()) }

/// Titel wie `ui/RecTitles.kt` – am Datum am Ende erkennt jedes Gerät eine Aufnahme
enum RecTitle {
    static func make(_ channel: String, _ show: String, _ start: Date) -> String {
        func key(_ s: String) -> String { s.lowercased().filter { $0.isLetter || $0.isNumber } }
        let s = show.trimmingCharacters(in: .whitespaces), f = DateFormatter()
        f.locale = Locale(identifier: "de_DE"); f.dateFormat = "dd.MM.yyyy, HH.mm"
        let name = s.isEmpty ? channel : key(Programme.eventTitle(channel)) == key(s) ? s : "\(channel) – \(s)"
        return "\(name) (\(f.string(from: start)))"
    }
}

/// Aufnahmen der anderen Geräte für die Anzeige: rot = läuft, gelb = geplant (wie `RecDots` in Android)
@MainActor
final class RecBoard: ObservableObject {
    static let shared = RecBoard()
    struct Dots: OptionSet { let rawValue: Int; static let running = Dots(rawValue: 1), planned = Dots(rawValue: 2) }
    @Published private(set) var list: [RecShare.Entry] = []
    @Published private(set) var missed: [RecShare.Missed] = []
    @Published private(set) var targets: [String: [RecShare.Target]] = [:]
    @Published private(set) var problem: String?
    /// Meldung am unteren Bildrand
    @Published private(set) var note: String?
    private var queue: [String] = []
    private var follow: Task<Void, Never>?

    func show(_ s: RecShare.State, _ notes: [String]) { list = s.list; missed = s.missed; targets = s.targets; problem = s.problem; notes.forEach(say) }
    func say(_ t: String) {
        queue.append(t)
        guard queue.count == 1 else { return }
        Task { while let t = queue.first { note = t; try? await Task.sleep(for: .seconds(min(9, 3 + Double(t.count) / 25))); note = nil; queue.removeFirst(); try? await Task.sleep(for: .seconds(0.3)) } }
    }
    /// solange ein Auftrag offen ist, öfter nachsehen
    func refresh() async {
        if await RecShare.shared.refresh(maxAge: list.contains(where: \.pending) ? 25 : 110) || !canRecord { return }
        // gleich nach dem Start ist das Netz manchmal noch nicht da
        try? await Task.sleep(for: .seconds(4))
        _ = await RecShare.shared.refresh(maxAge: 25)
    }
    /// noch kein Aufnahmegerät bekannt: erst nachsehen, dann beauftragen bzw. erklären
    func findRecorder() async -> RecShare.Target? {
        say("Suche das Aufnahmegerät …")
        _ = await RecShare.shared.refresh()
        if let t = recorders.first { return t }
        say(problem ?? "Kein Aufnahmegerät gefunden. Auf dem Fire TV Stick 4K einmal MyIPTV öffnen, mit derselben Playliste und mit „Aufnahmen teilen“.")
        return nil
    }

    private var acct: String? { Store.shared.active.flatMap(RecShare.account) }
    private var mine: [RecShare.Entry] { guard let a = acct else { return [] }; return list.filter { $0.acct == a } }
    /// In „Downloads“ steht nur, was zum gewählten Profil gehört (Nutzerwunsch 26.12.2026); Unbekanntes steht überall
    private func visible(_ owner: String) -> Bool { owner.isEmpty || Store.shared.active.map { RecShare.owner($0) == owner } ?? true }
    var shown: [RecShare.Entry] { list.filter { visible($0.owner) } }
    var shownMissed: [RecShare.Missed] { missed.filter { visible($0.owner) } }
    /// Aufnahmegeräte für die aktive Playliste
    var recorders: [RecShare.Target] { acct.flatMap { targets[$0] } ?? [] }
    var canRecord: Bool { acct != nil && !Store.shared.shareToken.isEmpty }

    private func dots(_ l: [RecShare.Entry]) -> Dots { l.reduce(into: Dots()) { $0.insert($1.running || (!$1.pending && $1.start <= Date()) ? .running : .planned) } }
    var any: Dots { dots(mine) }
    func state(_ ids: [String]) -> Dots { list.isEmpty ? [] : dots(mine.filter { ids.contains($0.sid) }) }
    /// nur die Sendung selbst, nicht die danach
    func state(_ ids: [String], _ e: EpgEntry) -> Dots { list.isEmpty ? [] : dots(entries(ids, e)) }
    func entries(_ ids: [String], _ e: EpgEntry) -> [RecShare.Entry] { mine.filter { ids.contains($0.sid) && $0.show < e.end && $0.showEnd > e.start } }

    func order(_ t: RecShare.Target, _ i: StreamItem, _ e: EpgEntry, alts: [RecShare.Alt] = []) async -> Bool {
        guard let acct else { return false }
        if let why = await RecShare.shared.order(t, acct, i, e, alts) { say("Aufnahme nicht möglich: \(why)"); return false }
        let what = e.title.isEmpty ? i.displayName : e.title
        say("Auftrag an „\(t.name)“: „\(what)“\(e.isNow ? "" : ", " + Self.day(e.start) + " " + e.start.clock). Zu Hause gleich, sonst innerhalb von 15 Minuten.")
        watch()
        return true
    }
    func cancel(_ e: RecShare.Entry) {
        Task { await RecShare.shared.cancel(e); say(e.pending ? "Auftrag an „\(e.device)“ zurückgezogen" : "Geplante Aufnahme auf „\(e.device)“ gelöscht"); watch() }
    }
    func stop(_ e: RecShare.Entry) {
        say("„\(e.device)“ wird gebeten, die Aufnahme zu beenden …")
        Task {
            let ok = await RecShare.shared.answer(e, "stop")
            say(ok ? "„\(e.device)“ beendet die Aufnahme in der nächsten halben Minute" : "GitHub ist nicht erreichbar – „\(e.device)“ erfährt es nur über das Heimnetz")
            watch()
        }
    }
    func dismiss(_ m: RecShare.Missed) { Task { await RecShare.shared.dismiss(m.id) } }

    /// nach einem Auftrag einige Minuten lang auf die Antwort sehen, im Heimnetz und auf GitHub
    private func watch() {
        follow?.cancel()
        follow = Task {
            for s in [6.0, 9, 15, 30, 30, 30, 60, 60] {
                try? await Task.sleep(for: .seconds(s))
                if Task.isCancelled { return }
                Sync.shared.syncNow()
                _ = await RecShare.shared.refresh()
            }
        }
    }
    static func day(_ d: Date) -> String {
        let c = Calendar.current
        return c.isDateInToday(d) ? "heute" : c.isDateInTomorrow(d) ? "morgen" : d.formatted(Date.FormatStyle(locale: Locale(identifier: "de_DE")).weekday(.abbreviated).day(.twoDigits).month(.twoDigits))
    }
}
