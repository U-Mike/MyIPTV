import Foundation

enum Http {
    static let agent = "MyIPTV/1.0 (iOS)"
    static let session: URLSession = {
        let c = URLSessionConfiguration.default
        c.httpAdditionalHeaders = ["User-Agent": agent]
        c.timeoutIntervalForRequest = 60
        c.requestCachePolicy = .reloadIgnoringLocalCacheData
        c.urlCache = nil
        return URLSession(configuration: c)
    }()

    static func data(_ address: String, timeout: TimeInterval = 60) async throws -> Data {
        guard let u = URL(string: address) else { throw AppError("Adresse ungültig") }
        let (d, r) = try await session.data(for: URLRequest(url: u, timeoutInterval: timeout))
        if let h = r as? HTTPURLResponse, !(200...299).contains(h.statusCode) {
            throw AppError("Server antwortet mit HTTP \(h.statusCode)")
        }
        return d
    }
}

/// Einheitlicher Zugriff auf Xtream-Codes-Server und M3U-Playlisten.
protocol Source: Actor {
    func check() async throws
    func categories(_ kind: Kind) async throws -> [Category]
    func items(_ kind: Kind, _ category: String) async throws -> [StreamItem]
    func series(_ id: String) async throws -> SeriesInfo
    func movie(_ item: StreamItem) async throws -> MovieInfo
    func epg(_ item: StreamItem, limit: Int) async -> [EpgEntry]
    func connections() async -> (active: Int, max: Int)?
    func expiry() async -> Date?
    /// Zeitpunkt, zu dem die Gesamtliste geladen wurde
    func libraryTime() async -> Date?
    /// schon geladene Filmdetails (Genre, Freigabe) nach Film-Nummer
    func known() async -> [String: MovieInfo]
    func reload() async
    nonisolated func streamURL(_ item: StreamItem) -> URL?
}

func makeSource(_ p: Profile) -> any Source { p.type == .xtream ? XtreamSource(p) : M3uSource(p) }

actor XtreamSource: Source {
    private let p: Profile
    private var cats: [Kind: [Category]] = [:]
    private var all: [Kind: [StreamItem]] = [:]
    private var lists: [String: [StreamItem]] = [:]
    private var running: [Kind: Task<[StreamItem], Error>] = [:]
    private var epgCache: [String: (at: Date, limit: Int, list: [EpgEntry])] = [:]
    private var movies: [String: MovieInfo] = [:]
    private var shows: [String: SeriesInfo] = [:]

    init(_ p: Profile) { self.p = p }

    private nonisolated func enc(_ s: String) -> String {
        var ok = CharacterSet.alphanumerics; ok.insert(charactersIn: "-._~")
        return s.addingPercentEncoding(withAllowedCharacters: ok) ?? s
    }

    private func api(_ action: String?, _ extra: String = "", timeout: TimeInterval = 60) async throws -> Data {
        var a = "\(p.url)/player_api.php?username=\(enc(p.user))&password=\(enc(p.pass))"
        if let action { a += "&action=\(action)" }
        return try await Http.data(a + extra, timeout: timeout)
    }

    private func object(_ d: Data) throws -> [String: Any] {
        guard let o = try? JSONSerialization.jsonObject(with: d) as? [String: Any] else { throw AppError("Unerwartete Antwort vom Server") }
        return o
    }

    func check() async throws {
        guard let u = try object(await api(nil, timeout: 20)).dict("user_info") else { throw AppError("Unerwartete Antwort vom Server") }
        guard u.str("auth") == "1" else { throw AppError("Benutzername oder Passwort falsch") }
        let s = u.str("status")
        if !s.isEmpty, s.lowercased() != "active" { throw AppError("Konto-Status: \(s)") }
    }

    func expiry() async -> Date? {
        guard let d = try? await api(nil, timeout: 20), let u = try? object(d).dict("user_info") else { return nil }
        let t = u.int("exp_date")
        return t > 0 ? Date(timeIntervalSince1970: Double(t)) : nil
    }

    func connections() async -> (active: Int, max: Int)? {
        guard let d = try? await api(nil, timeout: 4), let u = try? object(d).dict("user_info"),
              let a = Int(u.str("active_cons")) else { return nil }
        return (a, Int(u.str("max_connections")) ?? 1)
    }

    func categories(_ kind: Kind) async throws -> [Category] {
        if let c = cats[kind] { return c }
        let action = switch kind { case .live: "get_live_categories"; case .movie: "get_vod_categories"; case .series: "get_series_categories" }
        let d = try await api(action)
        let arr = (try? JSONSerialization.jsonObject(with: d) as? [[String: Any]]) ?? []
        let out = arr.map { Category(id: $0.str("category_id"), name: $0.str("category_name")) }
        if !out.isEmpty { cats[kind] = out }
        return out
    }

    func items(_ kind: Kind, _ category: String) async throws -> [StreamItem] {
        if category != categoryAll {
            if let a = all[kind] { return a.filter { $0.group == category } }
            let key = "\(kind.rawValue)|\(category)"
            if let l = lists[key] { return l }
            let l = try await load(kind, category)
            lists[key] = l
            return l
        }
        if let a = all[kind] { return a }
        if let t = running[kind] { return try await t.value }
        let t = Task { () throws -> [StreamItem] in
            if let l = self.readFile(kind) { return l }
            let l = try await self.load(kind, categoryAll)
            if !l.isEmpty { self.writeFile(kind, l) }
            return l
        }
        running[kind] = t
        defer { running[kind] = nil }
        let l = try await t.value
        all[kind] = l
        return l
    }

    private func load(_ kind: Kind, _ category: String) async throws -> [StreamItem] {
        let action = switch kind { case .live: "get_live_streams"; case .movie: "get_vod_streams"; case .series: "get_series" }
        let d = try await api(action, category == categoryAll ? "" : "&category_id=" + enc(category), timeout: 120)
        return await Task.detached(priority: .userInitiated) { Self.parse(kind, d) }.value
    }

    private static func parse(_ kind: Kind, _ d: Data) -> [StreamItem] {
        guard let arr = (try? JSONSerialization.jsonObject(with: d)) as? [Any] else { return [] }
        var out: [StreamItem] = []
        out.reserveCapacity(arr.count)
        for case let o as [String: Any] in arr {
            func first(_ k: String...) -> String { k.lazy.map { o.str($0) }.first { !$0.isEmpty } ?? "" }
            let y = Int(first("year", "releaseDate", "release_date").prefix(4)) ?? 0
            out.append(StreamItem(
                kind: kind, id: o.str(kind == .series ? "series_id" : "stream_id"), name: o.str("name"),
                icon: o.str(kind == .series ? "cover" : "stream_icon"), folder: kind == .series, group: o.str("category_id"),
                ext: o.str("container_extension"), rating: kind == .live ? "" : o.str("rating"), adult: o.bool("is_adult"),
                added: kind == .live ? 0 : Int64(first("added", "last_modified")) ?? 0,
                year: (1900...2100).contains(y) ? y : 0, genre: o.str("genre")))
        }
        return kind == .live ? out : out.sorted { $0.added > $1.added }
    }

    // MARK: Gesamtliste auf dem Gerät (72.000 Filme nicht bei jedem Start neu laden)

    private nonisolated func file(_ kind: Kind) -> URL {
        FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0].appendingPathComponent("xtall_\(p.hash)_\(kind.rawValue).tsv")
    }

    private func writeFile(_ kind: Kind, _ l: [StreamItem]) {
        func c(_ s: String) -> String {
            s.contains { $0 == "\t" || $0.isNewline } ? String(s.map { $0 == "\t" || $0.isNewline ? " " : $0 }) : s
        }
        let text = l.map { i in
            [c(i.id), c(i.name), c(i.icon), c(i.group), c(i.ext), c(i.rating), i.adult ? "1" : "0", String(i.added), String(i.year), c(i.genre)]
                .joined(separator: "\t")
        }.joined(separator: "\n")
        try? text.write(to: file(kind), atomically: true, encoding: .utf8)
    }

    func libraryTime() -> Date? { (try? file(.movie).resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate }
    func known() -> [String: MovieInfo] { movies }

    private func readFile(_ kind: Kind) -> [StreamItem]? {
        let f = file(kind)
        guard let at = (try? f.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate,
              Date().timeIntervalSince(at) < 6 * 3600, let text = try? String(contentsOf: f, encoding: .utf8) else { return nil }
        let out = text.split(separator: "\n").compactMap { line -> StreamItem? in
            let c = line.split(separator: "\t", omittingEmptySubsequences: false).map(String.init)
            guard c.count == 10 else { return nil }
            return StreamItem(kind: kind, id: c[0], name: c[1], icon: c[2], folder: kind == .series, group: c[3], ext: c[4], rating: c[5],
                              adult: c[6] == "1", added: Int64(c[7]) ?? 0, year: Int(c[8]) ?? 0, genre: c[9])
        }
        return out.isEmpty ? nil : out
    }

    func reload() {
        cats = [:]; all = [:]; lists = [:]; epgCache = [:]; movies = [:]; shows = [:]
        for k in Kind.allCases { try? FileManager.default.removeItem(at: file(k)) }
    }

    // MARK: Einzelheiten

    func series(_ id: String) async throws -> SeriesInfo {
        if let s = shows[id] { return s }
        let o = try object(await api("get_series_info", "&series_id=" + enc(id)))
        let info = o.dict("info") ?? [:]
        var s = SeriesInfo(plot: info.str("plot"), genre: info.str("genre"), cast: info.str("cast"), cover: info.str("cover"),
                           backdrop: Self.firstImage(info["backdrop_path"]))
        var by: [Int: [StreamItem]] = [:]
        func add(_ n: Int, _ arr: Any) {
            for case let e as [String: Any] in (arr as? [Any]) ?? [] {
                let num = e.str("episode_num"), title = e.str("title")
                let pic = e.dict("info")?.str("movie_image") ?? ""
                by[n, default: []].append(StreamItem(
                    kind: .series, id: e.str("id"), name: num.isEmpty ? title : "S\(n) E\(num) – \(title)",
                    icon: pic.isEmpty ? s.cover : pic, ext: e.str("container_extension")))
            }
        }
        if let m = o["episodes"] as? [String: Any] {
            for (k, v) in m { add(Int(k) ?? 0, v) }
        } else if let a = o["episodes"] as? [Any] {
            for (i, v) in a.enumerated() { add(i + 1, v) }
        }
        s.seasons = by.keys.sorted().map { Season(number: $0, episodes: by[$0]!) }
        shows[id] = s
        return s
    }

    private static func firstImage(_ v: Any?) -> String {
        if let s = v as? String { return s }
        return (v as? [Any])?.compactMap { $0 as? String }.first { !$0.isEmpty } ?? ""
    }

    func movie(_ item: StreamItem) async throws -> MovieInfo {
        if let m = movies[item.id] { return m }
        let o = try object(await api("get_vod_info", "&vod_id=" + enc(item.id)))
        let i = o.dict("info") ?? [:]
        func first(_ k: String...) -> String { k.lazy.map { i.str($0) }.first { !$0.isEmpty } ?? "" }
        var secs = Int(i.int("duration_secs"))
        if secs == 0 {
            let q = i.str("duration").split(separator: ":").compactMap { Int($0) }
            if q.count == 3 { secs = q[0] * 3600 + q[1] * 60 + q[2] }
        }
        var tech: [String] = []
        if let v = i.dict("video") {
            let w = v.int("width"), h = v.int("height")
            if w >= 3200 || h >= 1800 { tech.append("4K") } else if h > 0 { tech.append("\(w >= 1900 ? 1080 : h)p") }
            if !v.str("codec_name").isEmpty { tech.append(v.str("codec_name").uppercased()) }
        }
        if let a = i.dict("audio"), !a.str("codec_name").isEmpty {
            let ch = [1: " Mono", 2: " Stereo", 6: " 5.1", 8: " 7.1"][Int(a.int("channels"))] ?? ""
            tech.append(a.str("codec_name").uppercased() + ch)
        }
        let age = first("mpaa_rating", "age")
        let rating = Double(i.str("rating")) ?? 0
        let m = MovieInfo(
            plot: first("plot", "description"), genre: i.str("genre"), director: i.str("director"), cast: first("cast", "actors"),
            country: i.str("country"), year: String(first("releasedate", "release_date", "year").prefix(4)),
            rating: rating > 0 ? String(format: "%.1f", rating).replacingOccurrences(of: ".", with: ",") : "",
            age: age == "0" ? "" : (["6", "12", "16", "18"].contains(age) ? "FSK \(age)" : age), tech: tech.joined(separator: " · "),
            seconds: secs, poster: first("movie_image", "cover_big"), backdrop: Self.firstImage(i["backdrop_path"]))
        movies[item.id] = m
        return m
    }

    func epg(_ item: StreamItem, limit: Int) async -> [EpgEntry] {
        if let c = epgCache[item.id], Date().timeIntervalSince(c.at) < 20 * 60, c.limit >= limit {
            return c.list.filter { $0.end > Date() }
        }
        guard let d = try? await api("get_short_epg", "&stream_id=\(enc(item.id))&limit=\(limit)", timeout: 15),
              let o = try? object(d) else { return [] }
        let l = o.list("epg_listings").map { e in
            EpgEntry(title: Self.b64(e.str("title")), text: Self.b64(e.str("description")),
                     start: Date(timeIntervalSince1970: Double(e.int("start_timestamp"))),
                     end: Date(timeIntervalSince1970: Double(e.int("stop_timestamp"))))
        }.withoutOverlaps()
        epgCache[item.id] = (Date(), limit, l)
        return l.filter { $0.end > Date() }
    }

    /// Titel sind meist Base64; manche Server schicken Klartext.
    private static func b64(_ s: String) -> String {
        let t = s.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !t.isEmpty, t.count % 4 == 0, let d = Data(base64Encoded: t), let r = String(data: d, encoding: .utf8) else { return s }
        return r
    }

    nonisolated func streamURL(_ item: StreamItem) -> URL? {
        if !item.url.isEmpty { return URL(string: item.url) }
        if item.folder { return nil }
        let ext = item.ext.isEmpty ? "mp4" : item.ext
        let tail = switch item.kind {
        case .live: "live/\(enc(p.user))/\(enc(p.pass))/\(item.id).ts"
        case .movie: "movie/\(enc(p.user))/\(enc(p.pass))/\(item.id).\(ext)"
        case .series: "series/\(enc(p.user))/\(enc(p.pass))/\(item.id).\(ext)"
        }
        return URL(string: "\(p.url)/\(tail)")
    }
}

actor M3uSource: Source {
    private let p: Profile
    private var all: [StreamItem]?
    init(_ p: Profile) { self.p = p }

    private func load() async throws -> [StreamItem] {
        if let all { return all }
        let d = try await Http.data(p.url, timeout: 120)
        guard let text = String(data: d, encoding: .utf8) ?? String(data: d, encoding: .isoLatin1) else { throw AppError("Playlist nicht lesbar") }
        let l = Self.parse(text)
        all = l
        return l
    }

    static func parse(_ text: String) -> [StreamItem] {
        var out: [StreamItem] = []
        var name = "", logo = "", group = ""
        func attr(_ line: String, _ k: String) -> String {
            guard let r = line.range(of: k + "=\""), let e = line[r.upperBound...].firstIndex(of: "\"") else { return "" }
            return String(line[r.upperBound..<e])
        }
        for raw in text.split(whereSeparator: \.isNewline) {
            let line = raw.trimmingCharacters(in: .whitespaces)
            if line.hasPrefix("#EXTINF") {
                let from = line.lastIndex(of: "\"") ?? line.startIndex
                name = line[from...].firstIndex(of: ",").map { String(line[line.index(after: $0)...]).trimmingCharacters(in: .whitespaces) } ?? ""
                logo = attr(line, "tvg-logo"); group = attr(line, "group-title")
            } else if line.hasPrefix("#EXTGRP:") {
                group = String(line.dropFirst(8)).trimmingCharacters(in: .whitespaces)
            } else if !line.isEmpty, !line.hasPrefix("#") {
                let path = line.split(separator: "?")[0].lowercased()
                let kind: Kind = path.contains("/series/") ? .series
                    : (path.contains("/movie/") || [".mp4", ".mkv", ".avi"].contains { path.hasSuffix($0) }) ? .movie : .live
                out.append(StreamItem(kind: kind, id: line, name: name.isEmpty ? line : name, icon: logo, url: line,
                                      group: group.isEmpty ? "Ohne Gruppe" : group))
                name = ""; logo = ""; group = ""
            }
        }
        return out
    }

    func check() async throws { if try await load().isEmpty { throw AppError("Die Playlist enthält keine Einträge") } }
    func categories(_ kind: Kind) async throws -> [Category] {
        var seen = Set<String>()
        return try await load().filter { $0.kind == kind && seen.insert($0.group).inserted }.map { Category(id: $0.group, name: $0.group) }
    }
    func items(_ kind: Kind, _ category: String) async throws -> [StreamItem] {
        try await load().filter { $0.kind == kind && (category == categoryAll || $0.group == category) }
    }
    func series(_ id: String) async throws -> SeriesInfo { SeriesInfo() }
    func movie(_ item: StreamItem) async throws -> MovieInfo { MovieInfo() }
    func epg(_ item: StreamItem, limit: Int) async -> [EpgEntry] { [] }
    func connections() async -> (active: Int, max: Int)? { nil }
    func expiry() async -> Date? { nil }
    func libraryTime() async -> Date? { nil }
    func known() -> [String: MovieInfo] { [:] }
    func reload() { all = nil }
    nonisolated func streamURL(_ item: StreamItem) -> URL? { URL(string: item.url) }
}
