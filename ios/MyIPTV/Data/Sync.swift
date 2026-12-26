import Foundation
import Network

/// Abgleich mit den anderen MyIPTV-Geräten im Heimnetz – gleiches Protokoll wie die Android-App (`data/Sync.kt`):
/// Geräte melden sich per mDNS als `_myiptv._tcp`, ausgetauscht wird je eine JSON-Zeile. iPhone und iPad fragen nur an;
/// der Austausch geht trotzdem in beide Richtungen. Übertragen werden auch die Playlisten samt Zugangsdaten.
@MainActor
final class Sync: ObservableObject {
    static let shared = Sync()
    @Published private(set) var devices = 0
    @Published private(set) var lastSync: Date?

    private var browser: NWBrowser?
    private var peers: [NWEndpoint] = []
    private var pending: Task<Void, Never>?
    private var periodic: Task<Void, Never>?
    private var busy: Set<NWEndpoint> = []

    func start() {
        #if DEBUG
        if ProcessInfo.processInfo.environment["MYIPTV_DEMO"] != nil { return }
        #endif
        stop()
        Store.shared.onChange = { [weak self] soon in self?.changed(soon) }
        let b = NWBrowser(for: .bonjour(type: "_myiptv._tcp", domain: nil), using: .tcp)
        b.browseResultsChangedHandler = { results, _ in
            let found = results.map(\.endpoint)
            Task { @MainActor in
                let new = found.filter { !self.peers.contains($0) }
                self.peers = found
                self.devices = found.count
                new.forEach(self.exchange)
            }
        }
        b.start(queue: .main)
        browser = b
        Task { await RecShare.shared.syncLists() }
        periodic = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(300))
                if !Task.isCancelled { self?.syncNow() }
            }
        }
    }

    func stop() {
        browser?.cancel(); browser = nil
        periodic?.cancel(); pending?.cancel(); pending = nil
        peers = []
    }

    func syncNow() {
        peers.forEach(exchange)
        // Favoriten und Kategorien auch über GitHub – für unterwegs
        Task { await RecShare.shared.syncLists() }
    }

    private func changed(_ soon: Bool) {
        if !soon, pending != nil { return }
        pending?.cancel()
        pending = Task { [weak self] in
            try? await Task.sleep(for: .seconds(soon ? 2 : 60))
            guard !Task.isCancelled else { return }
            self?.pending = nil
            self?.syncNow()
        }
    }

    private func exchange(_ e: NWEndpoint) {
        guard busy.insert(e).inserted else { return }
        Task {
            var state = localState()
            if let d = await RecShare.shared.lanFile(), let f = try? JSONSerialization.jsonObject(with: d) { state["shareFile"] = f }
            guard var line = try? JSONSerialization.data(withJSONObject: state) else { busy.remove(e); return }
            line.append(0x0A)
            let reply = await Self.talk(e, line)
            busy.remove(e)
            guard let reply, let o = try? JSONSerialization.jsonObject(with: reply) as? [String: Any], o.str("app") == "MyIPTV" else { return }
            lastSync = Date()
            if let f = o.dict("shareFile"), let d = try? JSONSerialization.data(withJSONObject: f) { await RecShare.shared.mergeLan(d) }
            // neue Playlisten: Deren Listen schickt das andere Gerät erst, wenn wir danach fragen
            if merge(o) { exchange(e) }
        }
    }

    private nonisolated static func talk(_ e: NWEndpoint, _ line: Data) async -> Data? {
        let c = NWConnection(to: e, using: .tcp)
        let timeout = Task { try await Task.sleep(for: .seconds(12)); c.cancel() }
        defer { timeout.cancel(); c.cancel() }
        c.start(queue: .global())
        do {
            try await withCheckedThrowingContinuation { (k: CheckedContinuation<Void, Error>) in
                c.send(content: line, completion: .contentProcessed { err in
                    if let err { k.resume(throwing: err) } else { k.resume() }
                })
            }
            var all = Data()
            while true {
                let (part, done): (Data, Bool) = try await withCheckedThrowingContinuation { k in
                    c.receive(minimumIncompleteLength: 1, maximumLength: 1 << 18) { d, _, done, err in
                        if let err { k.resume(throwing: err) } else { k.resume(returning: (d ?? Data(), done)) }
                    }
                }
                if let n = part.firstIndex(of: 0x0A) { all.append(part[..<n]); return all }
                all.append(part)
                if done { return all.isEmpty ? nil : all }
            }
        } catch { return nil }
    }

    private func localState() -> [String: Any] {
        let s = Store.shared
        var profiles: [String: Any] = [:]
        for p in s.profiles where p.type == .xtream {
            var o: [String: Any] = [:]
            for l in SyncList.allCases { o[l.rawValue] = s.logJSON(p.hash, l) }
            var h: [String: Any] = [:]
            for k in Kind.allCases { let v = s.hidden(k, p.hash); h[k.rawValue] = ["t": v.t, "ids": Array(v.ids)] as [String: Any] }
            o["hidden"] = h
            profiles[p.hash] = o
        }
        let added = s.times("added"), edited = s.times("edited")
        let accounts: [[String: Any]] = s.profiles.map {
            ["name": $0.name, "type": $0.type.rawValue, "url": $0.url, "user": $0.user, "pass": $0.pass,
             "t": added[$0.hash, default: 1], "e": edited[$0.hash, default: 0]]
        }
        return ["app": "MyIPTV", "v": 1, "profiles": profiles, "accounts": accounts, "removed": [String: Any](), "moved": s.moved,
                "pin": ["h": s.pinHash, "t": s.pinStamp] as [String: Any], "share": ["k": s.shareToken, "t": s.shareStamp] as [String: Any]]
    }

    /// true = neue Playlisten sind hinzugekommen
    private func merge(_ o: [String: Any]) -> Bool {
        let s = Store.shared
        var remote: [String: (p: Profile, o: [String: Any])] = [:]
        for a in o.list("accounts") {
            guard let t = ProfileType(rawValue: a.str("type")), !a.str("url").isEmpty else { continue }
            let p = Profile(name: a.str("name"), type: t, url: a.str("url"), user: a.str("user"), pass: a.str("pass"))
            remote[p.hash] = (p, a)
        }
        func local(_ h: String) -> Profile? { s.profiles.first { $0.hash == h } }
        // hier gelöscht und dort inzwischen unter anderem Server/Benutzer: bleibt hier trotzdem weg
        let moves = (o.dict("moved") ?? [:]).compactMap { k, v in (v as? [String: Any]).map { (from: k, to: $0.str("to"), t: $0.int("t")) } }
        for _ in moves { for m in moves where s.times("removed")[m.from] != nil && local(m.to) == nil && !m.to.isEmpty { s.mark("removed", m.to, max(1, m.t)) } }
        // dort Server/Benutzer geändert
        for (from, v) in o.dict("moved") ?? [:] {
            guard let m = v as? [String: Any] else { continue }
            let to = m.str("to"), t = m.int("t")
            if let l = local(from), let r = remote[to]?.p, s.times("edited")[from] ?? 0 <= t { s.save(r, replacing: l, at: t, notify: false) }
            s.markMoved(from, to: to, t)
        }
        // dort Name/Passwort geändert
        for (h, r) in remote {
            let e = r.o.int("e")
            guard let l = local(h), e > s.times("edited")[h] ?? 0 else { continue }
            if l == r.p { s.mark("edited", h, e) } else { s.save(r.p, replacing: l, at: e, notify: false) }
        }
        // Löschen gilt nur auf dem Gerät selbst (Nutzerwunsch 25.12.2026): „removed“ anderer Geräte zählt nicht,
        // und was hier gelöscht wurde, kommt durch den Abgleich nie zurück – nur durch Eintippen.
        var new = false
        for (h, r) in remote where local(h) == nil {
            let t = max(1, r.o.int("t"))
            if s.times("removed")[h] != nil { continue }
            s.save(r.p, replacing: nil, at: t, notify: false)
            new = true
        }
        if let p = o.dict("pin") { s.applyPin(p.str("h"), p.int("t")) }
        if let k = o.dict("share") { s.applyShare(k.str("k"), k.int("t")) }
        let lists = o.dict("profiles") ?? [:]
        for p in s.profiles {
            guard let r = lists.dict(p.hash) else { continue }
            for l in SyncList.allCases { if let m = r.dict(l.rawValue) { s.apply(p.hash, l, m) } }
            for k in Kind.allCases {
                guard let h = r.dict("hidden")?.dict(k.rawValue), let ids = h["ids"] as? [Any] else { continue }
                s.applyHidden(k, Set(ids.map { "\($0)" }), h.int("t"), p.hash)
            }
        }
        return new
    }
}
