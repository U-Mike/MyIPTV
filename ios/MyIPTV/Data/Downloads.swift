import Foundation
import SwiftUI

struct DownloadEntry: Codable, Identifiable {
    enum State: String, Codable { case waiting, running, paused, done, failed }
    var id: String
    var title: String
    var kind: Kind
    var icon: String
    var profile: String
    var ext: String
    var fileName: String
    var state: State = .waiting
    var received: Int64 = 0
    var total: Int64 = 0
    var error: String?
    var progress: Double { total > 0 ? Double(received) / Double(total) : 0 }
}

/// Downloads nacheinander (der Zugang erlaubt nur eine Verbindung); sie laufen auch weiter, wenn die App im Hintergrund ist.
/// Fertige Dateien liegen in der App „Dateien“ unter „Auf meinem iPhone/iPad → MyIPTV“.
@MainActor
final class Downloads: NSObject, ObservableObject {
    static let shared = Downloads()
    @Published private(set) var list: [DownloadEntry] = []
    /// Player offen → keine Downloads
    private var held = false
    private var task: URLSessionDownloadTask?
    private var lastPublish = Date.distantPast
    var backgroundDone: (() -> Void)?

    private let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
    static let folder = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
    private lazy var session: URLSession = {
        let c = URLSessionConfiguration.background(withIdentifier: "de.myiptv.downloads")
        c.httpAdditionalHeaders = ["User-Agent": Http.agent]
        c.sessionSendsLaunchEvents = true
        return URLSession(configuration: c, delegate: self, delegateQueue: .main)
    }()

    func start() {
        guard list.isEmpty else { return }
        if let d = try? Data(contentsOf: support.appendingPathComponent("downloads.json")),
           let l = try? JSONDecoder().decode([DownloadEntry].self, from: d) { list = l }
        // Dateien, die in der App „Dateien“ gelöscht wurden, verschwinden auch hier
        list.removeAll { $0.state == .done && !FileManager.default.fileExists(atPath: file($0).path) }
        session.getAllTasks { tasks in
            Task { @MainActor in
                self.task = tasks.compactMap { $0 as? URLSessionDownloadTask }.first { $0.state == .running || $0.state == .suspended }
                for i in self.list.indices where self.list[i].state == .running && self.list[i].id != self.task?.taskDescription {
                    self.list[i].state = .waiting
                }
                self.next()
            }
        }
    }

    func file(_ e: DownloadEntry) -> URL { Self.folder.appendingPathComponent(e.fileName) }
    private func resumeFile(_ id: String) -> URL { support.appendingPathComponent("resume_\(sha256(id).prefix(16))") }
    func entry(_ i: StreamItem) -> DownloadEntry? { list.first { $0.id == key(i) } }
    private func key(_ i: StreamItem) -> String { Store.shared.activeHash + "|" + i.favKey }

    /// Profil des Downloads – auch wenn Server oder Benutzer inzwischen geändert wurden
    private func owner(_ e: DownloadEntry) -> String {
        let s = Store.shared
        var h = e.profile
        for _ in 0..<10 {
            if s.profiles.contains(where: { $0.hash == h }) { return h }
            guard let to = s.moved[h]?.str("to"), !to.isEmpty else { break }
            h = to
        }
        return h
    }
    /// nur die Downloads des gewählten Profils (Nutzerwunsch 26.12.2026)
    var shown: [DownloadEntry] { list.filter { owner($0) == Store.shared.activeHash } }

    /// Eintrag zum Abspielen der fertigen Datei
    func item(_ e: DownloadEntry) -> StreamItem {
        StreamItem(kind: e.kind, id: String(e.id.split(separator: ":").last ?? "0"), name: e.title, icon: e.icon, url: file(e).absoluteString, ext: e.ext)
    }

    func add(_ i: StreamItem, title: String) {
        guard entry(i) == nil, let s = Store.shared.source, s.streamURL(i) != nil else { return }
        let ext = i.ext.isEmpty ? "mp4" : i.ext
        let bad = CharacterSet(charactersIn: "/\\:*?\"<>|\n\r\t")
        let base = String(title.components(separatedBy: bad).joined(separator: " ").prefix(100))
        var name = "\(base).\(ext)"
        if list.contains(where: { $0.fileName == name }) || FileManager.default.fileExists(atPath: Self.folder.appendingPathComponent(name).path) {
            name = "\(base) \(i.id.suffix(8)).\(ext)"
        }
        list.append(DownloadEntry(id: key(i), title: title, kind: i.kind, icon: i.icon, profile: Store.shared.activeHash, ext: ext, fileName: name))
        save(); next()
    }

    private func update(_ id: String, _ f: (inout DownloadEntry) -> Void) {
        guard let n = list.firstIndex(where: { $0.id == id }) else { return }
        f(&list[n])
    }

    private func next() {
        guard !held, task == nil, let e = list.first(where: { $0.state == .waiting }) else { return }
        let t: URLSessionDownloadTask
        if let d = try? Data(contentsOf: resumeFile(e.id)) {
            try? FileManager.default.removeItem(at: resumeFile(e.id))
            t = session.downloadTask(withResumeData: d)
        } else {
            guard let p = Store.shared.profiles.first(where: { $0.hash == owner(e) }),
                  let id = e.id.split(separator: ":").last,
                  let u = makeSource(p).streamURL(StreamItem(kind: e.kind, id: String(id), name: e.title, ext: e.ext)) else {
                update(e.id) { $0.state = .failed; $0.error = "Playlist nicht mehr vorhanden" }
                save(); next(); return
            }
            t = session.downloadTask(with: u)
        }
        t.taskDescription = e.id
        task = t
        update(e.id) { $0.state = .running; $0.error = nil }
        t.resume()
        save()
    }

    private func suspendTask(_ state: DownloadEntry.State, _ id: String) {
        update(id) { $0.state = state }
        guard let t = task, t.taskDescription == id else { save(); return }
        task = nil
        let f = resumeFile(id)
        t.cancel { d in
            try? d?.write(to: f)
            Task { @MainActor in self.save(); self.next() }
        }
    }

    func pause(_ e: DownloadEntry) { suspendTask(.paused, e.id) }
    func resume(_ e: DownloadEntry) { update(e.id) { $0.state = .waiting }; save(); next() }
    func remove(_ e: DownloadEntry) {
        list.removeAll { $0.id == e.id }
        if task?.taskDescription == e.id { task?.cancel(); task = nil }
        try? FileManager.default.removeItem(at: file(e))
        try? FileManager.default.removeItem(at: resumeFile(e.id))
        save(); next()
    }

    /// Während der Wiedergabe anhalten, danach weiterladen
    func hold() {
        held = true
        if let id = task?.taskDescription { suspendTask(.waiting, id) }
    }
    func release() { held = false; next() }

    private func save() {
        try? FileManager.default.createDirectory(at: support, withIntermediateDirectories: true)
        try? JSONEncoder().encode(list).write(to: support.appendingPathComponent("downloads.json"), options: .atomic)
    }
}

extension Downloads: URLSessionDownloadDelegate {
    // Die Sitzung meldet auf dem Hauptthread (delegateQueue: .main)
    nonisolated func urlSession(_ s: URLSession, downloadTask t: URLSessionDownloadTask, didWriteData: Int64, totalBytesWritten n: Int64,
                                totalBytesExpectedToWrite total: Int64) {
        let id = t.taskDescription ?? ""
        MainActor.assumeIsolated {
            guard Date().timeIntervalSince(lastPublish) > 0.5 else { return }
            lastPublish = Date()
            update(id) { $0.received = n; $0.total = max(0, total) }
        }
    }

    nonisolated func urlSession(_ s: URLSession, downloadTask t: URLSessionDownloadTask, didFinishDownloadingTo loc: URL) {
        let id = t.taskDescription ?? ""
        let code = (t.response as? HTTPURLResponse)?.statusCode ?? 200
        MainActor.assumeIsolated {
            guard let e = list.first(where: { $0.id == id }) else { return }
            let size = ((try? FileManager.default.attributesOfItem(atPath: loc.path))?[.size] as? NSNumber)?.int64Value ?? 0
            guard (200...299).contains(code), size > 100_000 else {
                update(id) { $0.state = .failed; $0.error = code >= 300 ? "Server antwortet mit HTTP \(code)" : "Der Anbieter liefert keine Datei" }
                return
            }
            do {
                try? FileManager.default.removeItem(at: file(e))
                try FileManager.default.moveItem(at: loc, to: file(e))
                var u = file(e)
                var v = URLResourceValues(); v.isExcludedFromBackup = true
                try? u.setResourceValues(v)
                update(id) { $0.state = .done; $0.received = size; $0.total = size }
            } catch {
                update(id) { $0.state = .failed; $0.error = "Datei nicht gespeichert – Speicher voll?" }
            }
        }
    }

    nonisolated func urlSession(_ s: URLSession, task t: URLSessionTask, didCompleteWithError err: Error?) {
        let id = t.taskDescription ?? ""
        MainActor.assumeIsolated {
            guard let cur = task, cur.taskIdentifier == t.taskIdentifier else { return }
            task = nil
            if let err {
                if let d = (err as NSError).userInfo[NSURLSessionDownloadTaskResumeData] as? Data { try? d.write(to: resumeFile(id)) }
                update(id) { $0.state = .failed; $0.error = err.plain }
            }
            save(); next()
        }
    }

    nonisolated func urlSessionDidFinishEvents(forBackgroundURLSession s: URLSession) {
        MainActor.assumeIsolated { backgroundDone?(); backgroundDone = nil }
    }
}
