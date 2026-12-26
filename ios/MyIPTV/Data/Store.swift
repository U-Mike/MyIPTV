import CryptoKit
import Foundation
import Security
import SwiftUI
import UIKit

/// Zugangsdaten liegen nur im Schlüsselbund.
enum Keychain {
    private static func query(_ k: String) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: "MyIPTV", kSecAttrAccount as String: k]
    }
    static func get(_ k: String) -> Data? {
        var q = query(k); q[kSecReturnData as String] = true
        var r: CFTypeRef?
        return SecItemCopyMatching(q as CFDictionary, &r) == errSecSuccess ? r as? Data : nil
    }
    static func set(_ k: String, _ d: Data?) {
        SecItemDelete(query(k) as CFDictionary)
        guard let d else { return }
        var q = query(k)
        q[kSecValueData as String] = d
        q[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlock
        SecItemAdd(q as CFDictionary, nil)
    }
}

enum SyncList: String, CaseIterable { case fav, rec, cont }

/// Ein Eintrag der Abgleich-Protokolle: Zeitpunkt der letzten Änderung, drin/entfernt, Eintrag, bei „cont“ Stelle und Länge (ms)
struct LogEntry {
    var t: Int64
    var on: Bool
    var item: StreamItem
    var pos: Int64 = 0
    var dur: Int64 = 0

    init(t: Int64, on: Bool, item: StreamItem, pos: Int64 = 0, dur: Int64 = 0) {
        self.t = t; self.on = on; self.item = item; self.pos = pos; self.dur = dur
    }
    init?(json o: [String: Any]) {
        guard let i = o.dict("item").flatMap({ StreamItem(json: $0) }) else { return nil }
        self.init(t: o.int("t"), on: o.bool("on"), item: i, pos: o.int("pos"), dur: o.int("dur"))
    }
    func json(withURL: Bool) -> [String: Any] {
        ["t": t, "on": on, "item": item.json(withURL: withURL), "pos": pos, "dur": dur]
    }
}

func nowMs() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }

@MainActor
final class Store: ObservableObject {
    static let shared = Store()

    @Published private(set) var profiles: [Profile] = []
    @Published private(set) var activeHash = ""
    @Published private(set) var version = 0
    /// Hash der Playlist → Liste → favKey → Eintrag
    private var logs: [String: [SyncList: [String: LogEntry]]] = [:]
    private var watched: [String: Set<String>] = [:]
    private(set) var source: (any Source)?
    private var sourceKey = ""
    /// nach jeder eigenen Änderung (für den Heimnetz-Abgleich); false = nur Stelle während der Wiedergabe
    var onChange: ((Bool) -> Void)?

    private let d = UserDefaults.standard
    private let file = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent("listen.json")

    var active: Profile? { profiles.first { $0.hash == activeHash } }

    private init() {
        #if DEBUG
        // Probelauf im Simulator mit nachgebildetem Anbieter
        if let demo = ProcessInfo.processInfo.environment["MYIPTV_DEMO"] {
            profiles = [Profile(name: "Probe", type: .xtream, url: demo, user: "test", pass: "test")]
            // zweites Profil „Frank“, gleich gewählt
            if ProcessInfo.processInfo.environment["MYIPTV_ZWEI"] != nil { profiles.append(Profile(name: "Frank", type: .xtream, url: demo, user: "zwei", pass: "test")) }
            activeHash = profiles.last!.hash
            openSource()
            return
        }
        #endif
        if let p = Keychain.get("profiles"), let l = try? JSONDecoder().decode([Profile].self, from: p) { profiles = l }
        activeHash = d.string(forKey: "active") ?? ""
        if active == nil { activeHash = profiles.first?.hash ?? "" }
        readLogs()
        openSource()
    }

    private func openSource() {
        let k = active.map { $0.key + $0.pass } ?? ""
        guard k != sourceKey else { return }
        sourceKey = k
        source = active.map(makeSource)
    }

    // MARK: Playlisten

    private func write() {
        Keychain.set("profiles", try? JSONEncoder().encode(profiles))
        if active == nil { activeHash = profiles.first?.hash ?? "" }
        d.set(activeHash, forKey: "active")
        openSource()
        version += 1
    }

    func activate(_ p: Profile) { activeHash = p.hash; write() }

    /// Neu anlegen (old = nil) oder bearbeiten; Favoriten usw. ziehen bei geändertem Server/Benutzer mit um.
    func save(_ p: Profile, replacing old: Profile?, at t: Int64 = nowMs(), notify: Bool = true) {
        if let old, let i = profiles.firstIndex(where: { $0.hash == old.hash }) {
            let wasActive = activeHash == old.hash
            profiles[i] = p
            mark("edited", p.hash, t)
            if old.hash != p.hash {
                profiles = profiles.enumerated().filter { $0.offset == i || $0.element.hash != p.hash }.map(\.element)
                logs[p.hash] = logs.removeValue(forKey: old.hash) ?? logs[p.hash]
                watched[p.hash] = watched.removeValue(forKey: old.hash) ?? watched[p.hash]
                for k in Kind.allCases {
                    let h = hidden(k, old.hash)
                    if h.t > 0 { applyHidden(k, h.ids, h.t, p.hash) }
                }
                mark("added", p.hash, t)
                markMoved(old.hash, to: p.hash, t)
                mark("removed", old.hash, t)
                unmark("removed", p.hash)
                if wasActive { activeHash = p.hash }
                writeLogs()
            }
        } else if !profiles.contains(where: { $0.hash == p.hash }) {
            profiles.append(p)
            mark("added", p.hash, t)
            unmark("removed", p.hash)
        }
        if active == nil { activeHash = p.hash }
        write()
        if notify { onChange?(true) }
    }

    /// nur auf diesem Gerät; „removed“ verhindert, dass der Abgleich die Playlist wieder bringt
    func delete(_ p: Profile) {
        profiles.removeAll { $0.hash == p.hash }
        logs[p.hash] = nil
        watched[p.hash] = nil
        mark("removed", p.hash, nowMs())
        unmark("added", p.hash)
        writeLogs()
        write()
    }

    /// Zeitpunkte „added“, „removed“, „edited“ je Playlist-Hash
    func times(_ which: String) -> [String: Int64] {
        (d.dictionary(forKey: "acct_" + which) ?? [:]).mapValues { ($0 as? NSNumber)?.int64Value ?? 0 }
    }
    func mark(_ which: String, _ hash: String, _ t: Int64) {
        var m = times(which)
        guard t > m[hash] ?? 0 else { return }
        m[hash] = t
        d.set(m, forKey: "acct_" + which)
    }
    private func unmark(_ which: String, _ hash: String) { var m = times(which); m[hash] = nil; d.set(m, forKey: "acct_" + which) }
    var moved: [String: [String: Any]] { (d.dictionary(forKey: "acct_moved") as? [String: [String: Any]]) ?? [:] }
    func markMoved(_ from: String, to: String, _ t: Int64) {
        var m = moved
        guard t > m[from]?.int("t") ?? 0 else { return }
        m[from] = ["to": to, "t": t]
        d.set(m, forKey: "acct_moved")
    }

    // MARK: Favoriten, Zuletzt, Weiterschauen

    private func entries(_ l: SyncList) -> [LogEntry] { (logs[activeHash]?[l] ?? [:]).values.filter(\.on) }
    var favorites: [StreamItem] { entries(.fav).sorted { ($0.t, $0.item.name) < ($1.t, $1.item.name) }.map(\.item) }
    var recent: [StreamItem] { entries(.rec).sorted { $0.t > $1.t }.prefix(50).map(\.item) }
    var continueList: [LogEntry] { Array(entries(.cont).filter { $0.pos > 0 }.sorted { $0.t > $1.t }.prefix(20)) }
    func isFavorite(_ i: StreamItem) -> Bool { logs[activeHash]?[.fav]?[i.favKey]?.on ?? false }
    func progress(_ i: StreamItem) -> LogEntry? {
        guard let e = logs[activeHash]?[.cont]?[i.favKey], e.on, e.pos > 0 else { return nil }
        return e
    }
    func isWatched(_ i: StreamItem) -> Bool { watched[activeHash]?.contains(i.favKey) ?? false }

    private func put(_ l: SyncList, _ i: StreamItem, on: Bool, pos: Int64 = 0, dur: Int64 = 0, soon: Bool = true) {
        guard let p = active else { return }
        var item = i
        if p.type == .xtream { item.url = "" }
        logs[p.hash, default: [:]][l, default: [:]][i.favKey] = LogEntry(t: nowMs(), on: on, item: item, pos: pos, dur: dur)
        prune(p.hash, l)
        writeLogs()
        version += 1
        if l == .fav, p.type == .xtream { shareLists(p.hash) }
        onChange?(soon)
    }
    func toggleFavorite(_ i: StreamItem) { put(.fav, i, on: !isFavorite(i)) }
    func addRecent(_ i: StreamItem) { put(.rec, i, on: true) }
    func removeRecent(_ i: StreamItem) { put(.rec, i, on: false) }
    func setProgress(_ i: StreamItem, pos: Int64, dur: Int64, soon: Bool) {
        if pos <= 0, progress(i) == nil { return }
        put(.cont, i, on: pos > 0, pos: pos, dur: dur, soon: soon)
    }
    func setWatched(_ i: StreamItem, _ on: Bool) {
        if on { watched[activeHash, default: []].insert(i.favKey) } else { watched[activeHash]?.remove(i.favKey) }
        writeLogs()
        version += 1
    }

    private func prune(_ h: String, _ l: SyncList) {
        guard l != .fav, let m = logs[h]?[l], m.count > 200 else { return }
        logs[h]![l] = Dictionary(uniqueKeysWithValues: m.sorted { $0.value.t > $1.value.t }.prefix(200).map { ($0.key, $0.value) })
    }

    func logJSON(_ hash: String, _ l: SyncList) -> [String: Any] { (logs[hash]?[l] ?? [:]).mapValues { $0.json(withURL: false) } }

    /// Protokoll eines anderen Geräts übernehmen: je Eintrag gewinnt die jüngere Änderung.
    func apply(_ hash: String, _ l: SyncList, _ remote: [String: Any]) {
        var changed = false
        for (k, v) in remote {
            guard let o = v as? [String: Any], let r = LogEntry(json: o), r.t > logs[hash]?[l]?[k]?.t ?? 0 else { continue }
            logs[hash, default: [:]][l, default: [:]][k] = r
            changed = true
        }
        if changed { prune(hash, l); writeLogs(); version += 1 }
    }

    private func writeLogs() {
        var o: [String: Any] = [:]
        for (h, m) in logs { o[h] = Dictionary(uniqueKeysWithValues: m.map { ($0.key.rawValue, $0.value.mapValues { $0.json(withURL: true) }) }) }
        let all: [String: Any] = ["logs": o, "watched": watched.mapValues { Array($0) }]
        guard let data = try? JSONSerialization.data(withJSONObject: all) else { return }
        try? FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        // enthält bei M3U-Playlisten Senderadressen – deshalb verschlüsselt, solange das Gerät nie entsperrt wurde
        try? data.write(to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }

    private func readLogs() {
        guard let data = try? Data(contentsOf: file), let all = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return }
        for (h, v) in all.dict("logs") ?? [:] {
            for l in SyncList.allCases {
                let m = (v as? [String: Any])?.dict(l.rawValue) ?? [:]
                logs[h, default: [:]][l] = m.compactMapValues { ($0 as? [String: Any]).flatMap { LogEntry(json: $0) } }
            }
        }
        watched = ((all["watched"] as? [String: [String]]) ?? [:]).mapValues(Set.init)
    }

    // MARK: Ausgeblendete Kategorien

    func hidden(_ k: Kind, _ hash: String? = nil) -> (ids: Set<String>, t: Int64) {
        let h = hash ?? activeHash
        return (Set(d.stringArray(forKey: "hidden_\(h)_\(k.rawValue)") ?? []), Int64(d.integer(forKey: "hidden_t_\(h)_\(k.rawValue)")))
    }
    func setHidden(_ k: Kind, _ ids: Set<String>) {
        applyHidden(k, ids, nowMs(), activeHash)
        if active?.type == .xtream { shareLists(activeHash) }
        onChange?(true)
    }

    private var sharing: [String: Task<Void, Never>] = [:]
    /// kurz warten (mehrere Änderungen sammeln), dann hochladen – auch wenn die App gleich in den Hintergrund geht
    private func shareLists(_ hash: String) {
        sharing[hash]?.cancel()
        sharing[hash] = Task {
            let id = UIApplication.shared.beginBackgroundTask(withName: "Favoriten")
            defer { UIApplication.shared.endBackgroundTask(id) }
            guard (try? await Task.sleep(for: .seconds(2))) != nil else { return }
            // eigene Aufgabe: eine weitere Änderung bricht nur das Warten ab, nicht das Hochladen
            await Task { await RecShare.shared.syncLists(changed: hash) }.value
        }
    }
    func applyHidden(_ k: Kind, _ ids: Set<String>, _ t: Int64, _ hash: String) {
        guard t > hidden(k, hash).t else { return }
        d.set(Array(ids), forKey: "hidden_\(hash)_\(k.rawValue)")
        d.set(Int(t), forKey: "hidden_t_\(hash)_\(k.rawValue)")
        version += 1
    }

    // MARK: Code für den Erwachsenen-Ordner (gleiche Prüfsumme wie Android)

    var pinHash: String { d.string(forKey: "pin") ?? "" }
    var pinStamp: Int64 { Int64(d.integer(forKey: "pin_t")) }
    func pinMatches(_ c: String) -> Bool { Self.pin(c) == pinHash }
    func setPin(_ c: String) { applyPin(Self.pin(c), nowMs()); onChange?(true) }
    func applyPin(_ h: String, _ t: Int64) {
        guard t > pinStamp else { return }
        d.set(h, forKey: "pin"); d.set(Int(t), forKey: "pin_t")
    }
    private static func pin(_ c: String) -> String { sha256("myiptv:" + c) }

    // MARK: Schlüssel der geteilten Aufnahmeliste

    var shareToken: String {
        #if DEBUG
        if ProcessInfo.processInfo.environment["MYIPTV_SHARE"] != nil { return "probe" }
        #endif
        return Keychain.get("share").flatMap { String(data: $0, encoding: .utf8) } ?? ""
    }
    /// Auftrag oder Antwort: gleich auch über das Heimnetz schicken
    func changedShare() { onChange?(true) }
    var shareStamp: Int64 { Int64(d.integer(forKey: "share_t")) }
    func applyShare(_ k: String, _ t: Int64) {
        guard t > shareStamp else { return }
        Keychain.set("share", k.isEmpty ? nil : Data(k.utf8))
        d.set(Int(t), forKey: "share_t")
    }
}

func sha256(_ s: String) -> String { SHA256.hash(data: Data(s.utf8)).map { String(format: "%02x", $0) }.joined() }
