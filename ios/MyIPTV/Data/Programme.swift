import Foundation

/// Gleiche Sender erkennen, Sport finden – Regeln wie `ui/GuideActivity.kt`
enum Programme {
    private static func rx(_ p: String) -> NSRegularExpression { try! NSRegularExpression(pattern: p, options: .caseInsensitive) }
    static func has(_ r: NSRegularExpression, _ s: String) -> Bool { r.firstMatch(in: s, range: NSRange(s.startIndex..., in: s)) != nil }
    private static func cut(_ r: NSRegularExpression, _ s: String, _ w: String = "") -> String { r.stringByReplacingMatches(in: s, range: NSRange(s.startIndex..., in: s), withTemplate: w) }

    private static let quality = rx("\\b(UHD|FHD|HD|SD|4K|8K|HEVC|H\\.?26[45]|2160P?|1080P?|720P?|576P?|50\\s?FPS|60\\s?FPS|RAW|HQ|LQ|BACKUP)\\b")
    private static let package = rx("^\\s*\\|?(VIP|AMZ|MAGENTA|WOW|PRIME)\\|?\\s+")
    private static let aliases = [("PROSIEBEN", "PRO7"), ("RTLZWEI", "RTL2"), ("KABEL1", "KABELEINS"), ("RTLTELEVISION", "RTL"), ("SUPERRTLTOGGO", "SUPERRTL"), ("TOGGOPLUS", "TOGGO"), ("DASERSTE", "ARD")]
    private static let fhd = rx("\\bFHD\\b|1080"), hd = rx("\\bHD\\b|720"), uhd = rx("\\bUHD\\b|\\b4K\\b|2160"), sd = rx("\\bSD\\b")

    static func key(_ name: String) -> String {
        var k = String(cut(quality, cut(package, Titles.stripCountry(name)), " ").uppercased().filter { $0.isLetter || $0.isNumber })
        for (a, b) in aliases { k = k.replacingOccurrences(of: a, with: b) }
        return k
    }
    static func rank(_ n: String) -> Int { has(fhd, n) ? 0 : has(hd, n) ? 1 : has(uhd, n) ? 3 : has(sd, n) ? 4 : 2 }
    /// Trennzeilen wie „-- DEUTSCHLAND --“ sind keine Sender
    static func isSeparator(_ name: String) -> Bool {
        let t = Titles.stripCountry(name), d = Set("-=#*~_|•─═▬★")
        return t.count >= 2 && (t.prefix(2).allSatisfy(d.contains) || t.suffix(2).allSatisfy(d.contains))
    }

    // MARK: Sport

    struct Sport {
        let label: String, noun: String
        let named: (String) -> Bool
        let broadcaster, main, category: NSRegularExpression
        let content, live: (EpgEntry) -> Bool
        let teams: NSRegularExpression?
        let length: TimeInterval
    }
    /// Kennungen der Sport-Reiter für die Einstellung „Programmübersicht“, Reihenfolge wie `sports`
    static let sportKeys = [("nfl", "NFL", "NFL"), ("cl", "CL", "Champions League")]
    static var sportsOff: Set<String> { Set((UserDefaults.standard.string(forKey: "guide_off") ?? "").split(separator: ",").map(String.init)) }
    /// eingeschaltete Sport-Reiter (Stellen in `sports`)
    static var sportsOn: [Int] { let off = sportsOff; return sportKeys.indices.filter { !off.contains(sportKeys[$0].0) } }
    static var firstTab: String { sportsOn.first.map { "sport\($0)" } ?? categoryAll }
    static let gamePass = rx("GAME[\\s-]?PASS")
    private static let nflName = rx("\\bNFL\\b|RED\\s?ZONE")
    private static let nflContent = rx("\\bNFL\\b|SUPER\\s?BOWL|AMERICAN\\s?FOOTBALL|RED\\s?ZONE|NIGHT\\s?FOOTBALL|TOUCHDOWN|\\bRAN\\s?FOOTBALL")
    private static let nflTeams = rx("\\b(Chiefs|Eagles|Patriots|Packers|Cowboys|49ers|Steelers|Ravens|Bills|Bengals|Broncos|Raiders|Chargers|Dolphins|Jets|Giants|Commanders|Bears|Lions|Vikings|Saints|Buccaneers|Falcons|Panthers|Seahawks|Rams|Cardinals|Texans|Colts|Jaguars|Titans|Browns)\\b")
    private static let liveMark = rx("\\bLIVE\\b|\\(L\\)|\\bLive-|\\bLIVE:")
    private static let notLive = rx("Highlights?|Wiederholung|Replay|Re-?Live|Zusammenfassung|Rückblick|Classics?|Best of|Magazin|Vorbericht|Recap|Rewind|\\(WH\\)|\\(W\\)")
    private static let clName = rx("CHAMPIONS[\\s-]?LEAGUE|\\bUCL\\b"), clContent = rx("CHAMPIONS[\\s-]?LEAGUE|\\bUCL\\b|KÖNIGSKLASSE")
    private static let clOther = rx("(\\bCAF|\\bAFC|CONCACAF|\\bOFC|\\bEHF|\\bCEV|\\bFIBA|AFRI[CK]A\\w*|ASIA\\w*|ASIEN|ARAB\\w*|AMERI[CK]A\\w*|OZEANI\\w*|OCEANIA\\w*|BASKETBALL|HANDBALL|VOLLEY\\w*|HOCKEY|FUTSAL|DARTS?|WOMEN'?S?|FRAUEN)\\W{0,3}$")
    private static let clNot = rx("YOUTH|WOMEN|FRAUEN|\\bU\\s?19\\b|MAGAZIN|MAGAZINE|\\bSHOW\\b|HIGHLIGHT|GOALS|\\bTORE\\b|RÜCKBLICK|COUNTDOWN|PRESSEKONFERENZ|AUSLOSUNG|\\bDRAW\\b|HANDBALL|BASKETBALL|EISHOCKEY|HOCKEY|VOLLEY|FUTSAL|DARTS|TISCHTENNIS|ESPORTS?|KONFERENZ-?ANALYSE")
    private static let region = rx("\\b(BAYERN|NORD|HESSEN|NRW|NORDRHEIN|WESTFALEN|HAMBURG|NIEDERSACHSEN|BREMEN|SCHLESWIG|HOLSTEIN|HH|HB|NDS|SACHSEN|THÜRINGEN|BERLIN|BRANDENBURG|BADEN|WÜRTTEMBERG|RHEINLAND|PFALZ)\\b")
    private static let foreign = rx("SPANISH|FRENCH BROADCAST|PRIME VISION|ESPAÑOL"), german = rx("GERMAN|DEUTSCH")
    private static let eventDe = rx("\\((\\d{1,2})\\.(\\d{1,2})\\.?(\\d{4})?\\s+(\\d{1,2}):(\\d{2})\\)\\s*$")
    private static let eventIso = rx("\\((\\d{4})-(\\d{2})-(\\d{2})\\s+(\\d{1,2}):(\\d{2})(?::\\d{2})?\\)\\s*$")
    private static let brackets = rx("\\([^)]*\\)")

    /// nur die europäische Champions League der Männer
    private static func uefa(_ t: String) -> Bool {
        let n = t as NSString
        return clContent.matches(in: t, range: NSRange(location: 0, length: n.length)).contains { m in
            if !n.substring(with: m.range).uppercased().hasPrefix("CHAMPIONS") { return true }
            let a = max(0, m.range.location - 30)
            return !has(clOther, n.substring(with: NSRange(location: a, length: m.range.location - a)))
        }
    }
    private static func liveShow(_ e: EpgEntry) -> Bool { has(liveMark, e.title + " " + e.text) && !has(notLive, e.title) }

    static let sports = [
        Sport(label: "🏈 NFL", noun: "NFL", named: { has(nflName, $0) },
              broadcaster: rx("NFL|ESPN|DAZN|NITRO|\\bRTL\\b|PRO\\s?7\\s?MAXX|PROSIEBEN\\s?MAXX|\\bRAN\\b|SPORT|\\bFOX\\b|\\bCBS\\b|\\bNBC\\b|\\bABC\\b|PRIME|AMAZON|PEACOCK|PARAMOUNT|NETFLIX|YOUTUBE"),
              main: rx("SKY\\s?SPORT|DAZN|\\bRTL\\b|NITRO|\\bRAN\\b|PRO\\s?7\\s?MAXX|PROSIEBEN\\s?MAXX|ESPN"), category: rx("SPORT|NFL|USA|\\bUS\\b|DAZN|ESPN|PPV|EVENT"),
              content: { let t = $0.title + " " + $0.text; return has(nflContent, t) || (t.localizedCaseInsensitiveContains("Football") && has(nflTeams, t)) },
              live: liveShow, teams: nflTeams, length: 4 * 3600),
        Sport(label: "⚽ CL", noun: "CL", named: { has(clName, $0) && uefa($0) },
              broadcaster: rx("DAZN|PRIME|AMAZON|SKY\\s?SPORT|SPORT|CHAMPIONS|UEFA|\\bZDF\\b|PARAMOUNT|CANAL|BEIN|TNT"),
              main: rx("DAZN|PRIME|AMAZON|CHAMPIONS\\s?LEAGUE"), category: rx("SPORT|DAZN|CHAMPIONS|PPV|EVENT|FUSSBALL|FUßBALL|FOOTBALL|SOCCER|PRIME|AMAZON"),
              content: { !has(clNot, $0.title) && uefa($0.title + " " + $0.text) },
              live: { liveShow($0) || ($0.end.timeIntervalSince($0.start) >= 6000 && !has(notLive, $0.title + " " + $0.text)) }, teams: nil, length: 9000)]

    /// Anstoß im Namen eines Event-Senders, deutsche Zeit
    static func eventStart(_ name: String) -> Date? {
        let n = name as NSString, all = NSRange(location: 0, length: n.length)
        func g(_ m: NSTextCheckingResult, _ i: Int) -> Int? { m.range(at: i).location == NSNotFound ? nil : Int(n.substring(with: m.range(at: i))) }
        var c = Calendar(identifier: .gregorian); c.timeZone = TimeZone(identifier: "Europe/Berlin")!
        if let m = eventIso.firstMatch(in: name, range: all) {
            return c.date(from: DateComponents(year: g(m, 1), month: g(m, 2), day: g(m, 3), hour: g(m, 4), minute: g(m, 5)))
        }
        guard let m = eventDe.firstMatch(in: name, range: all) else { return nil }
        let y = g(m, 3), d = DateComponents(year: y ?? c.component(.year, from: Date()), month: g(m, 2), day: g(m, 1), hour: g(m, 4), minute: g(m, 5))
        guard let t = c.date(from: d) else { return nil }
        return y == nil && t.timeIntervalSinceNow < -180 * 86400 ? c.date(byAdding: .year, value: 1, to: t) : t
    }
    static func eventTitle(_ n: String) -> String { cut(eventIso, cut(eventDe, Titles.stripCountry(n))).trimmingCharacters(in: .whitespaces) }
    /// dasselbe Spiel auf mehreren Event-Sendern
    static func gameKey(_ n: String, _ s: Sport) -> String {
        let t = n as NSString
        let teams = s.teams?.matches(in: n, range: NSRange(location: 0, length: t.length)).map { t.substring(with: $0.range).uppercased() } ?? []
        return teams.count >= 2 ? teams.joined(separator: "-") : String(cut(brackets, eventTitle(n)).uppercased().filter { $0.isLetter || $0.isNumber })
    }
    static func isRegional(_ n: String) -> Bool { has(region, Titles.stripCountry(n)) }
    static func mainKey(_ n: String) -> String { key(cut(region, n, " ")) }
    static func showRank(_ n: String) -> Int { (has(german, n) ? 0 : has(foreign, n) ? 2 : 1) * 1000 + (isRegional(n) ? 500 : 0) + key(n).count }
}

/// Ersatzprogramm, wenn der Anbieter nichts liefert (z. B. Sky Sport): öffentlicher Programmführer von MagentaTV, Gastzugang ohne Konto
actor PublicEpg {
    static let shared = PublicEpg()
    private let base = "https://api.prod.sngtv.magentatv.de/EPG/JSON/"
    private let session = URLSession(configuration: .ephemeral)
    private var token = ""
    private var channels: [String: String]?
    private var loading: Task<[String: String]?, Never>?
    private var failed = Date.distantPast
    private var cache: [String: (at: Date, days: Int, list: [EpgEntry])] = [:]
    private static let extra = try! NSRegularExpression(pattern: "^(WOW|VIP|AMZ|MAGENTA|PRIME)+|SPIELZEIT")
    private static func norm(_ n: String) -> String { let k = Programme.key(n); return extra.stringByReplacingMatches(in: k, range: NSRange(k.startIndex..., in: k), withTemplate: "") }

    func epg(_ name: String, days: Int = 2) async -> [EpgEntry] {
        #if DEBUG
        if ProcessInfo.processInfo.environment["MYIPTV_DEMO"] != nil { return [] }
        #endif
        guard let map = await map(), let id = map[Self.norm(name)] else { return [] }
        if let c = cache[id], c.days >= days, Date().timeIntervalSince(c.at) < 1800 { return c.list.filter { $0.end > Date() } }
        let f = DateFormatter(); f.locale = Locale(identifier: "en_US_POSIX"); f.timeZone = TimeZone(identifier: "UTC"); f.dateFormat = "yyyyMMddHHmmss"
        let o = try? await call("PlayBillList", ["count": -1, "isFillProgram": 1, "offset": 0, "type": 2, "channelid": id, "begintime": f.string(from: Date() - 43200),
            "endtime": f.string(from: Date() + Double(days) * 86400), "properties": [["name": "playbill", "include": "endtime,id,name,starttime,channelid,introduce"]]])
        guard let l = o?.list("playbilllist") else { return [] }
        f.dateFormat = "yyyy-MM-dd HH:mm:ss"
        let out = l.compactMap { e -> EpgEntry? in
            guard let a = f.date(from: String(e.str("starttime").prefix(19))), let b = f.date(from: String(e.str("endtime").prefix(19))) else { return nil }
            return EpgEntry(title: e.str("name"), text: e.str("introduce"), start: a, end: b)
        }.withoutOverlaps()
        cache[id] = (Date(), days, out)
        return out.filter { $0.end > Date() }
    }

    private func map() async -> [String: String]? {
        if let channels { return channels }
        if let loading { return await loading.value }
        guard Date().timeIntervalSince(failed) > 600 else { return nil }
        let t = Task { () -> [String: String]? in
            let o = try? await self.call("AllChannel", ["channelNamespace": 2, "filterlist": [["key": "IsHide", "value": "-1"]], "metaDataVer": "Channel/1.1", "returnSatChannel": 0,
                "properties": [["name": "logicalChannel", "include": "/channellist/logicalChannel/contentId,/channellist/logicalChannel/name"]]])
            var m: [String: String] = [:]
            for c in o?.list("channellist") ?? [] { let k = Self.norm(c.str("name")); if !k.isEmpty, m[k] == nil { m[k] = c.str("contentId") } }
            return m.isEmpty ? nil : m
        }
        loading = t
        channels = await t.value
        loading = nil
        if channels == nil { failed = Date() }
        return channels
    }

    private func call(_ method: String, _ body: [String: Any]) async throws -> [String: Any] {
        if token.isEmpty { try await login() }
        if let o = try? await post(method, body), ["", "0"].contains(o.str("retcode")) { return o }
        try await login()
        return try await post(method, body)
    }
    private func login() async throws {
        let o = try await post("Authenticate?SID=firstup&T=Windows_chrome_118", ["terminalid": "00:00:00:00:00:00", "mac": "00:00:00:00:00:00", "terminaltype": "WEBTV",
            "utcEnable": 1, "timezone": "Etc/GMT0", "userType": 3, "terminalvendor": "Unknown"])
        token = o.str("csrfToken")
        if token.isEmpty { throw AppError("kein Gastzugang") }
    }
    private func post(_ path: String, _ body: [String: Any]) async throws -> [String: Any] {
        var r = URLRequest(url: URL(string: base + path)!, timeoutInterval: 20)
        r.httpMethod = "POST"; r.httpBody = try JSONSerialization.data(withJSONObject: body)
        r.setValue("application/json", forHTTPHeaderField: "Content-Type")
        if !token.isEmpty { r.setValue(token, forHTTPHeaderField: "X_CSRFTOKEN") }
        let (d, _) = try await session.data(for: r)
        guard let o = try JSONSerialization.jsonObject(with: d) as? [String: Any] else { throw AppError("Unerwartete Antwort") }
        return o
    }
}

/// höchstens zehn Programmabfragen gleichzeitig; ohne Programm vom Anbieter das öffentliche
actor EpgLoader {
    static let shared = EpgLoader()
    private var free = 10
    private var waiting: [CheckedContinuation<Void, Never>] = []
    func load(_ i: StreamItem, limit: Int, fallback: Bool = true) async -> [EpgEntry] {
        if free > 0 { free -= 1 } else { await withCheckedContinuation { waiting.append($0) } }
        defer { if waiting.isEmpty { free += 1 } else { waiting.removeFirst().resume() } }
        if Task.isCancelled { return [] }
        let l = await Store.shared.source?.epg(i, limit: limit) ?? []
        return l.isEmpty && fallback ? await PublicEpg.shared.epg(i.name) : l
    }
}
