import Foundation

private func rad(_ d: Double) -> Double { d * .pi / 180 }
private func deg(_ r: Double) -> Double { r * 180 / .pi }
private func wrap(_ x: Double, _ m: Double) -> Double { let r = x.truncatingRemainder(dividingBy: m); return r < 0 ? r + m : r }

/// Sonne, Mond, Planeten und Sternzeit am eingestellten Ort – dieselben Formeln wie `ui/SkyView.kt`
enum SkyMath {
    /// Ort des Himmels = Ort für das Wetter; nur das Bild der Stadt bleibt Dresden. `Place.set` setzt ihn neu.
    static var place = Place.current
    static var lat: Double { place.lat }
    static var lon: Double { place.lon }
    static let sunHorizon = -0.833, nightElev = -12.0

    static func days(_ t: Date) -> Double { t.timeIntervalSince1970 / 86400 + 2440587.5 - 2451545 }
    static func siderealRad(_ t: Date) -> Double { rad(wrap(280.46061837 + 360.98564736629 * days(t) + lon, 360)) }

    private static func horizontal(_ ra: Double, _ dec: Double, _ d: Double) -> (elev: Double, az: Double) {
        let ha = rad(wrap(18.697374558 + 24.06570982441908 * d, 24) * 15 + lon) - ra, p = rad(lat)
        return (deg(asin(sin(p) * sin(dec) + cos(p) * cos(dec) * cos(ha))),
                wrap(deg(atan2(-sin(ha), tan(dec) * cos(p) - sin(p) * cos(ha))), 360))
    }
    static func sun(_ t: Date) -> (elev: Double, az: Double) {
        let d = days(t), p = sunPlace(d)
        return horizontal(p.ra, p.dec, d)
    }
    /// Zieht die Sonne dort über den Norden (Südhalbkugel, zeitweise die Tropen)?
    static func sunNorth(_ t: Date) -> Bool { deg(sunPlace(days(t)).dec) > lat }
    private static func sunPlace(_ d: Double) -> (ra: Double, dec: Double) {
        let g = rad(357.529 + 0.98560028 * d), q = 280.459 + 0.98564736 * d
        let l = rad(q + 1.915 * sin(g) + 0.02 * sin(2 * g)), e = rad(23.439 - 0.00000036 * d)
        return (atan2(cos(e) * sin(l), cos(l)), asin(sin(e) * sin(l)))
    }
    static func moon(_ t: Date) -> (elev: Double, az: Double) {
        let d = days(t)
        let m = rad(134.963 + 13.064993 * d), s = rad(357.529 + 0.98560028 * d), f = rad(93.272 + 13.22935 * d), dd = rad(297.85 + 12.190749 * d)
        let a = 6.289 * sin(m) + 1.274 * sin(2 * dd - m) + 0.658 * sin(2 * dd)
        let b = 0.214 * sin(2 * m) - 0.186 * sin(s) - 0.114 * sin(2 * f)
        let l = rad(218.316 + 13.176396 * d + a + b), la = rad(5.128 * sin(f)), e = rad(23.439 - 0.00000036 * d)
        return horizontal(atan2(sin(l) * cos(e) - tan(la) * sin(e), cos(l)), asin(sin(la) * cos(e) + cos(la) * sin(e) * sin(l)), d)
    }

    /// Licht am Mond: Richtung zur Sonne (rechts, oben, zum Betrachter) und Drehung der Scheibe
    static func moonLight(_ t: Date) -> (x: Double, y: Double, z: Double, turn: Double) {
        typealias V = SIMD3<Double>
        func vec(_ p: (elev: Double, az: Double)) -> V { let a = rad(p.elev), z = rad(p.az); return V(cos(a) * sin(z), cos(a) * cos(z), sin(a)) }
        func dot(_ a: V, _ b: V) -> Double { (a * b).sum() }
        let s = vec(sun(t)), m = vec(moon(t))
        var u = V(-m.z * m.x, -m.z * m.y, 1 - m.z * m.z)
        let n = dot(u, u).squareRoot()
        u = n < 1e-6 ? V(0, 1, 0) : u / n
        let r = V(m.y * u.z - m.z * u.y, m.z * u.x - m.x * u.z, m.x * u.y - m.y * u.x)
        let pole = V(0, cos(rad(lat)), sin(rad(lat)))
        return (dot(s, r), dot(s, u), -dot(s, m), atan2(dot(pole, r), dot(pole, u)))
    }
    static func moonPhase(_ t: Date) -> Double { wrap(t.timeIntervalSince1970 - 947_182_440, 29.530588853 * 86400) / (29.530588853 * 86400) }

    // MARK: Himmels-Uhrzeit

    struct Day: Sendable { var rise, noon, set, darkStart, darkEnd: Double }
    static func day(_ t: Date) -> Day? {
        let start = Date(timeIntervalSince1970: (Double(solarDay(t)) - lon / 360) * 86400)
        var rise = -1.0, set = -1.0, noon = 12.0, de = -1.0, ds = -1.0, best = -90.0, prev = sun(start).elev
        for m in stride(from: 2, through: 1440, by: 2) {
            let e = sun(start + Double(m) * 60).elev, h = Double(m) / 60
            if prev < sunHorizon, e >= sunHorizon, rise < 0 { rise = h }
            if prev >= sunHorizon, e < sunHorizon { set = h }
            if prev < nightElev, e >= nightElev, de < 0 { de = h }
            if prev >= nightElev, e < nightElev { ds = h }
            if e > best { best = e; noon = h }
            prev = e
        }
        guard rise > 0, set > rise else { return nil }
        if ds < set || de > rise { ds = -1; de = -1 }
        return Day(rise: rise, noon: noon, set: set, darkStart: ds, darkEnd: de)
    }
    /// Sonnentag am Ort, unabhängig von der Zeitzone des Geräts
    static func solarDay(_ t: Date) -> Int { Int((t.timeIntervalSince1970 / 86400 + lon / 360).rounded(.down)) }
    /// Uhrzeit nach dem Sonnenstand am Ort in Stunden, 12 = Mittag (auf eine Viertelstunde)
    static func clock(_ t: Date) -> Double { wrap(t.timeIntervalSince1970 / 86400 + lon / 360, 1) * 24 }

    static func skyHour(_ now: Date, _ day: Day?) -> Double {
        let real = clock(now)
        guard let t = day else {
            // Polartag bzw. -nacht: allein nach dem Sonnenstand
            let e = sun(now).elev
            if e >= sunHorizon { let f = min(1, (e - sunHorizon) / 12); return real < 12 ? 7 + f * 6 : 18.6 - f * 5.6 }
            let f = min(1, (sunHorizon - e) / (sunHorizon - nightElev))
            return real < 12 ? 7 - f * 2.5 : 18.6 + f * 2.4
        }
        if real >= t.rise, real <= t.set {
            return real <= t.noon ? 7 + (real - t.rise) / (t.noon - t.rise) * 6 : 13 + (real - t.noon) / (t.set - t.noon) * 5.6
        }
        if t.darkStart > 0, t.darkEnd > 0, real >= t.darkStart || real < t.darkEnd {
            let since = real >= t.darkStart ? real - t.darkStart : real + 24 - t.darkStart
            return (21 + min(1, max(0, since / (24 - t.darkStart + t.darkEnd))) * 7.5).truncatingRemainder(dividingBy: 24)
        }
        let depth = min(1, max(0, (sunHorizon - sun(now).elev) / (sunHorizon - nightElev)))
        return real > t.set ? 18.6 + depth * 2.4 : 7 - depth * 2.5
    }
    static func nightProgress(_ now: Date, _ day: Day?) -> Double {
        guard let t = day else { return 0.5 }
        let real = clock(now)
        return min(1, max(0, (real >= t.set ? real - t.set : real + 24 - t.set) / (24 - t.set + t.rise)))
    }
    static func nightness(_ h: Double) -> Double { h < 5 ? 1 : h < 7.5 ? 1 - (h - 5) / 2.5 : h < 18.5 ? 0 : h < 21 ? (h - 18.5) / 2.5 : 1 }

    // MARK: Planeten

    struct Planet { let name: String; let color: RGB; let mag: Double; let el: [Double] }
    static let planets = [
        Planet(name: "Merkur", color: RGB(0xFFF0D8), mag: 0, el: [0.38709927, 0.20563593, 7.00497902, 252.2503235, 77.45779628, 48.33076593, 0.00000037, 0.00001906, -0.00594749, 149472.67411175, 0.16047689, -0.12534081]),
        Planet(name: "Venus", color: RGB(0xFFF8E8), mag: -4.2, el: [0.72333566, 0.00677672, 3.39467605, 181.9790995, 131.60246718, 76.67984255, 0.0000039, -0.00004107, -0.0007889, 58517.81538729, 0.00268329, -0.27769418]),
        Planet(name: "Mars", color: RGB(0xFFB27A), mag: 0.5, el: [1.52371034, 0.0933941, 1.84969142, -4.55343205, -23.94362959, 49.55953891, 0.00001847, 0.00007882, -0.00813131, 19140.30268499, 0.44441088, -0.29257343]),
        Planet(name: "Jupiter", color: RGB(0xFFF0D0), mag: -2.4, el: [5.202887, 0.04838624, 1.30439695, 34.39644051, 14.72847983, 100.47390909, -0.00011607, -0.00013253, -0.00183714, 3034.74612775, 0.21252668, 0.20469106]),
        Planet(name: "Saturn", color: RGB(0xFFE8B8), mag: 0.6, el: [9.53667594, 0.05386179, 2.48599187, 49.95424423, 92.59887831, 113.66242448, -0.0012506, -0.00050991, 0.00193609, 1222.49362201, -0.41897216, -0.28867794])]
    private static let earth = [1.00000261, 0.01671123, -0.00001531, 100.46457166, 102.93768193, 0, 0.00000562, -0.00004392, -0.01294668, 35999.37244981, 0.32327364, 0]

    private static func helio(_ el: [Double], _ t: Double) -> SIMD3<Double> {
        let a = el[0] + el[6] * t, e = el[1] + el[7] * t, inc = rad(el[2] + el[8] * t), l = el[3] + el[9] * t
        let peri = el[4] + el[10] * t, node = el[5] + el[11] * t, w = rad(peri - node), o = rad(node)
        let m = rad(wrap(l - peri + 180, 360) - 180)
        var ea = m + e * sin(m)
        for _ in 0..<8 { ea -= (ea - e * sin(ea) - m) / (1 - e * cos(ea)) }
        let xp = a * (cos(ea) - e), yp = a * (1 - e * e).squareRoot() * sin(ea)
        let cw = cos(w), sw = sin(w), co = cos(o), so = sin(o), ci = cos(inc), si = sin(inc)
        let x = (cw * co - sw * so * ci) * xp + (-sw * co - cw * so * ci) * yp
        let y = (cw * so + sw * co * ci) * xp + (-sw * so + cw * co * ci) * yp
        return SIMD3(x, y, sw * si * xp + cw * si * yp)
    }
    static func radec(_ p: Planet, _ now: Date) -> (ra: Double, dec: Double) {
        let t = days(now) / 36525, v = helio(p.el, t) - helio(earth, t), e = rad(23.43928)
        let y = v.y * cos(e) - v.z * sin(e), z = v.y * sin(e) + v.z * cos(e)
        return (atan2(y, v.x), atan2(z, (v.x * v.x + y * y).squareRoot()))
    }
}

/// Stern mit vorberechneten Winkelfunktionen
struct SkyStar {
    let sr, cr, sd, cd: Double
    init(ra: Double, dec: Double) { sr = sin(ra); cr = cos(ra); sd = sin(dec); cd = cos(dec) }
}

struct Constellation {
    let name: String?
    let stars: [SkyStar], bright: [Double], tint: [Int], hidden: [Bool], lines: [Int]
    init(_ name: String?, _ d: [[Double]], _ l: [Int]) {
        self.name = name; lines = l
        stars = d.map { SkyStar(ra: rad($0[0] * 15), dec: rad($0[1])) }
        bright = d.map { min(1.1, max(0.05, (5 - $0[2]) / 5)) }
        tint = d.map { Int($0[3]) }; hidden = d.map { $0[2] > 90 }
    }
    static func load() -> [Constellation] {
        var out = [
            Constellation("Kleiner Wagen", [[2.53, 89.264, 1.98, 3], [17.537, 86.586, 4.36, 1], [16.766, 82.037, 4.21, 1], [15.734, 77.795, 4.32, 1],
                                            [14.845, 74.156, 2.08, 4], [15.346, 71.834, 3.05, 1], [16.292, 75.755, 4.95, 1]], [0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 3]),
            Constellation("Großer Wagen", [[11.062, 61.751, 1.79, 4], [11.031, 56.382, 2.37, 1], [11.897, 53.695, 2.44, 1], [12.257, 57.033, 3.31, 1],
                                           [12.9, 55.96, 1.77, 1], [13.399, 54.925, 2.27, 1], [13.792, 49.313, 1.86, 0], [13.42, 54.988, 3.99, 1]], [0, 1, 1, 2, 2, 3, 3, 0, 3, 4, 4, 5, 5, 6])]
        if let u = Bundle.main.url(forResource: "sternbilder", withExtension: "txt"), let s = try? String(contentsOf: u, encoding: .utf8) {
            for row in s.split(whereSeparator: \.isNewline) where !row.hasPrefix("//") {
                let p = row.split(separator: "|")
                guard p.count == 3 else { continue }
                let l = p[1].split { $0 == " " || $0 == "," }.compactMap { Int($0) }
                let d = p[2].split(separator: " ").map { $0.split(separator: ",").compactMap { Double($0) } }
                if d.allSatisfy({ $0.count >= 4 }), l.allSatisfy({ d.indices.contains($0) }), l.count % 2 == 0 { out.append(Constellation(String(p[0]), d, l)) }
            }
        }
        out.append(Constellation(nil, [[3.791, 24.105, 2.87, 0], [3.819, 24.053, 3.62, 0], [3.747, 24.113, 3.7, 0], [3.764, 24.368, 3.87, 0],
                                       [3.772, 23.948, 4.18, 0], [3.753, 24.467, 4.3, 0]], []))
        return out
    }
}
