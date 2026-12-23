import Foundation

/// Dasselbe Spiel auf verschiedenen Sendern erkennen (`ui/SameGame.kt`) – für die Ausweichsender einer Aufnahme.
/// Lieber keinen Ausweichsender als einen mit einem anderen Spiel.
enum SameGame {
    struct Show: Sendable { let channel, title, text: String; let start: Date }
    private static let several = try! NSRegularExpression(pattern: "RED\\s?ZONE|KONFERENZ|GOAL\\s?ZONE|MULTI\\s?(VIEW|GAME|FEED)|ALLE SPIELE", options: .caseInsensitive)
    private static let stop: Set<String> = ["UEFA", "CHAMPIONS", "LEAGUE", "KÖNIGSKLASSE", "LIVE", "FUSSBALL", "FUßBALL", "FOOTBALL", "SOCCER", "MATCHDAY", "MATCH", "SPIELTAG", "SPIEL", "PHASE", "LIGAPHASE",
        "GRUPPENPHASE", "GRUPPE", "GROUP", "STAGE", "ACHTELFINALE", "VIERTELFINALE", "HALBFINALE", "FINALE", "FINAL", "ROUND", "RUNDE", "PLAYOFF", "PLAYOFFS", "HINSPIEL", "RÜCKSPIEL", "GEGEN", "ÜBERTRAGUNG",
        "LAUT", "SENDERNAME", "ZEIT", "EVENT", "GERMAN", "ENGLISH", "SPORT", "CLUB", "TEIL", "ANSTOSS", "ANPFIFF", "EINZELSPIEL", "ORIGINALTON"]

    static func same(_ a: Show, _ b: Show, _ teams: NSRegularExpression?, _ all: [Show]) -> Bool {
        guard close(a, b), !Programme.has(several, a.channel + " " + a.title), !Programme.has(several, b.channel + " " + b.title) else { return false }
        guard let teams else { return words(a, b) }
        let ta = find(a, teams), tb = find(b, teams)
        if !ta.isEmpty, !tb.isEmpty { return equal(ta, tb) }
        // nennt ein Sender die Mannschaften nicht (RTL: „NFL LIVE“), nur wenn zu der Zeit bloß ein Spiel beginnt
        let games = all.filter { close(a, $0) }.map { find($0, teams) }.filter { !$0.isEmpty }
        guard let g = !ta.isEmpty ? ta : !tb.isEmpty ? tb : games.first else { return false }
        return !games.isEmpty && games.allSatisfy { equal($0, g) }
    }
    private static func close(_ a: Show, _ b: Show) -> Bool { abs(a.start.timeIntervalSince(b.start)) <= 2700 }
    private static func equal(_ a: Set<String>, _ b: Set<String>) -> Bool { a.count <= b.count ? a.isSubset(of: b) : b.isSubset(of: a) }
    private static func find(_ s: Show, _ r: NSRegularExpression) -> Set<String> {
        func f(_ t: String) -> Set<String> { let n = t as NSString; return Set(r.matches(in: t, range: NSRange(location: 0, length: n.length)).map { n.substring(with: $0.range).uppercased() }) }
        let named = f(s.channel + " " + s.title)
        if named.count >= 2 { return named.count <= 4 ? named : [] }
        let d = f(s.title + " " + s.text)
        return (2...4).contains(d.count) ? d : []
    }
    private static func words(_ a: Show, _ b: Show) -> Bool {
        func w(_ t: String) -> Set<String> { Set(t.uppercased().split { !$0.isLetter }.map(String.init).filter { $0.count >= 4 && !stop.contains($0) }) }
        func of(_ s: Show) -> Set<String> { let n = w(Programme.eventStart(s.channel) != nil ? s.channel : s.title); return n.count >= 2 ? n : w(s.title + " " + s.text) }
        let x = of(a), y = of(b), c = x.intersection(y).count
        return c >= 2 && Double(c) >= 0.6 * Double(min(x.count, y.count))
    }
}
