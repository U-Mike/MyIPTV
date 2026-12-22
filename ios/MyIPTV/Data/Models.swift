import Foundation

enum Kind: String, CaseIterable, Codable, Sendable {
    case live = "LIVE", movie = "MOVIE", series = "SERIES"
    var title: String {
        switch self { case .live: "Live-TV"; case .movie: "Filme"; case .series: "Serien" }
    }
    var symbol: String {
        switch self { case .live: "tv"; case .movie: "film"; case .series: "rectangle.stack.badge.play" }
    }
}

enum ProfileType: String, Codable, Sendable { case xtream = "XTREAM", m3u = "M3U" }

struct Profile: Codable, Equatable, Identifiable, Sendable {
    var name: String
    var type: ProfileType
    var url: String
    var user: String = ""
    var pass: String = ""

    var key: String { "\(type.rawValue)|\(url)|\(user)" }
    /// Derselbe Bezeichner wie in der Android-App (String.hashCode) – daran erkennt der Abgleich gemeinsame Playlisten.
    var hash: String { String(Self.javaHash(key)) }
    var id: String { hash }

    static func javaHash(_ s: String) -> Int32 {
        s.utf16.reduce(Int32(0)) { $0 &* 31 &+ Int32($1) }
    }
}

let categoryAll = "__all__"

struct Category: Identifiable, Hashable, Sendable {
    let id: String
    let name: String
    var isAdult: Bool { Titles.matches(Titles.adult, name) }
    func display(_ kind: Kind) -> String { kind == .live ? Titles.stripCountry(name) : Titles.stripPrefix(name) }
}

/// Sender, Film, Folge oder (folder) Serie. Bei Xtream bleibt `url` leer, damit nirgends Passwörter gespeichert werden.
struct StreamItem: Identifiable, Hashable, Sendable {
    var kind: Kind
    var id: String
    var name: String
    var icon = ""
    var url = ""
    var folder = false
    var group = ""
    var ext = ""
    var rating = ""
    var adult = false
    var added: Int64 = 0
    var year = 0
    var genre = ""

    var favKey: String { kind.rawValue + (folder ? ":F:" : ":E:") + id }
    var displayName: String { kind == .live ? Titles.stripCountry(name) : Titles.clean(name) }
    var releaseYear: Int { year > 0 ? year : Titles.year(of: name) }
    var ratingText: String? {
        guard let v = Double(rating.replacingOccurrences(of: ",", with: ".")), v > 0 else { return nil }
        return String(format: "%.1f", v).replacingOccurrences(of: ".", with: ",")
    }

    /// Gleicher Aufbau wie `StreamItem.toJson` der Android-App
    func json(withURL: Bool) -> [String: Any] {
        ["kind": kind.rawValue, "id": id, "name": name, "icon": icon, "url": withURL ? url : "", "folder": folder,
         "group": group, "ext": ext, "rating": rating, "added": added, "year": year, "genre": genre]
    }

    init(kind: Kind, id: String, name: String, icon: String = "", url: String = "", folder: Bool = false, group: String = "",
         ext: String = "", rating: String = "", adult: Bool = false, added: Int64 = 0, year: Int = 0, genre: String = "") {
        self.kind = kind; self.id = id; self.name = name; self.icon = icon; self.url = url; self.folder = folder
        self.group = group; self.ext = ext; self.rating = rating; self.adult = adult; self.added = added
        self.year = year; self.genre = genre
    }

    init?(json o: [String: Any]) {
        guard let k = Kind(rawValue: o.str("kind")), !o.str("id").isEmpty else { return nil }
        self.init(kind: k, id: o.str("id"), name: o.str("name"), icon: o.str("icon"), url: o.str("url"),
                  folder: o.bool("folder"), group: o.str("group"), ext: o.str("ext"), rating: o.str("rating"),
                  added: o.int("added"), year: Int(o.int("year")), genre: o.str("genre"))
    }
}

struct EpgEntry: Hashable, Identifiable, Sendable {
    let title: String
    let text: String
    let start: Date
    let end: Date
    var id: Date { start }
    var isNow: Bool { let n = Date(); return start <= n && n < end }
    var progress: Double { min(1, max(0, Date().timeIntervalSince(start) / max(1, end.timeIntervalSince(start)))) }
    var timeText: String { start.clock + " – " + end.clock }
}

extension Array where Element == EpgEntry {
    /// Überdeckende Sendungen bereinigen (zwei Programmfassungen gemischt) – wie in der Android-App.
    func withoutOverlaps() -> [EpgEntry] {
        let s = filter { $0.end > $0.start }.sorted { $0.start < $1.start }
        let kept = s.filter { e in
            !s.contains { o in
                o.start <= e.start && o.end >= e.end && o.end.timeIntervalSince(o.start) > e.end.timeIntervalSince(e.start)
            }
        }
        var out: [EpgEntry] = []
        for e in kept {
            guard let p = out.last, e.start < p.end else { out.append(e); continue }
            if e.start == p.start {
                if e.end > p.end { out[out.count - 1] = e }
            } else {
                out[out.count - 1] = EpgEntry(title: p.title, text: p.text, start: p.start, end: e.start)
                out.append(e)
            }
        }
        return out
    }
}

struct MovieInfo: Sendable {
    var plot = "", genre = "", director = "", cast = "", country = "", year = "", rating = "", age = "", tech = ""
    var seconds = 0
    var poster = ""
    var backdrop = ""
}

struct Season: Identifiable, Sendable {
    let number: Int
    let episodes: [StreamItem]
    var id: Int { number }
}

struct SeriesInfo: Sendable {
    var plot = "", genre = "", cast = "", cover = "", backdrop = ""
    var seasons: [Season] = []
}

enum Titles {
    static let adult = rx("(\\bxxx\\b|\\badult|18\\s*\\+|\\+\\s*18|\\bporn|erotik|erotic|\\bsex\\b|hentai|erwachsen)", ci: true)
    private static let prefix = rx("^\\s*[(\\[][^)\\]]{1,12}[)\\]]\\s*[-–:|]?\\s*")
    private static let yearEnd = rx("\\s*(?:[-–]\\s*|[(\\[])(?:19|20)\\d{2}[)\\]]?\\s*$")
    private static let yearNum = rx("(?:19|20)\\d{2}")
    private static let country = rx("^\\s*DE\\s*(?:[:|\\-]\\s*|\\s+)")
    private static let pipe = rx("^\\s*\\|[^|]{1,10}\\|\\s*")

    private static func rx(_ p: String, ci: Bool = false) -> NSRegularExpression {
        // feste Muster aus dem Programm – ein Fehler hier fiele schon beim ersten Start auf
        try! NSRegularExpression(pattern: p, options: ci ? [.caseInsensitive] : [])
    }
    private static func cut(_ r: NSRegularExpression, _ s: String) -> String {
        r.stringByReplacingMatches(in: s, range: NSRange(s.startIndex..., in: s), withTemplate: "")
    }
    private static func trimmed(_ s: String, or full: String) -> String {
        let t = s.trimmingCharacters(in: .whitespacesAndNewlines)
        return t.isEmpty ? full : t
    }
    static func matches(_ r: NSRegularExpression, _ s: String) -> Bool {
        r.firstMatch(in: s, range: NSRange(s.startIndex..., in: s)) != nil
    }
    static func stripCountry(_ n: String) -> String { trimmed(cut(country, cut(pipe, cut(country, n))), or: n) }
    static func stripPrefix(_ n: String) -> String { trimmed(cut(prefix, n), or: n) }
    static func clean(_ n: String) -> String { trimmed(cut(yearEnd, cut(prefix, n)), or: n) }
    static func year(of n: String) -> Int {
        guard let m = yearEnd.firstMatch(in: n, range: NSRange(n.startIndex..., in: n)), let r = Range(m.range, in: n) else { return 0 }
        let part = String(n[r])
        guard let y = yearNum.firstMatch(in: part, range: NSRange(part.startIndex..., in: part)), let yr = Range(y.range, in: part) else { return 0 }
        return Int(part[yr]) ?? 0
    }
    static func simple(_ s: String) -> String {
        s.folding(options: [.diacriticInsensitive, .caseInsensitive], locale: Locale(identifier: "de_DE"))
    }
}

/// Anbieter liefern Zahlen mal als Text, mal als Zahl – deshalb tolerant lesen.
extension Dictionary where Key == String, Value == Any {
    func str(_ k: String) -> String {
        switch self[k] {
        case let s as String: s
        case let n as NSNumber: n.stringValue
        default: ""
        }
    }
    func int(_ k: String) -> Int64 {
        switch self[k] {
        case let n as NSNumber: n.int64Value
        case let s as String: Int64(s) ?? 0
        default: 0
        }
    }
    func bool(_ k: String) -> Bool {
        switch self[k] {
        case let n as NSNumber: n.boolValue
        case let s as String: s == "1" || s == "true"
        default: false
        }
    }
    func dict(_ k: String) -> [String: Any]? { self[k] as? [String: Any] }
    func list(_ k: String) -> [[String: Any]] { (self[k] as? [Any])?.compactMap { $0 as? [String: Any] } ?? [] }
}

extension Date {
    /// immer 24 Stunden, auch wenn das Gerät anders eingestellt ist
    var clock: String { Self.clockFormat.string(from: self) }
    private static let clockFormat: DateFormatter = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "HH:mm"
        return f
    }()
}

struct AppError: LocalizedError {
    let text: String
    init(_ t: String) { text = t }
    var errorDescription: String? { text }
}

extension Error {
    /// Lesbare Meldung ohne Adresse (darin stünden die Zugangsdaten)
    var plain: String {
        if let a = self as? AppError { return a.text }
        switch (self as? URLError)?.code {
        case .notConnectedToInternet, .dataNotAllowed: return "Keine Internetverbindung"
        case .timedOut: return "Der Server antwortet nicht"
        case .cannotFindHost, .dnsLookupFailed: return "Server nicht gefunden"
        case .cannotConnectToHost, .networkConnectionLost: return "Keine Verbindung zum Server"
        default: return "Laden fehlgeschlagen"
        }
    }
}
