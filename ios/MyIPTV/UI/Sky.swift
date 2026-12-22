import SwiftUI

/// Dresden-Bild der Android-App vor einem Himmel nach echtem Sonnenstand
struct SkyView: View {
    @AppStorage("season") private var season = "auto"
    static let seasons = ["auto": "Automatisch", "spring": "Frühling", "summer": "Sommer", "autumn": "Herbst", "winter": "Winter"]

    private var image: String {
        if season != "auto" { return "dresden_\(season)" }
        // Winterbild nur von Hand: ohne Wetterdaten ist nicht bekannt, ob Schnee liegt
        switch Calendar.current.component(.month, from: Date()) {
        case 2...5: return "dresden_spring"
        case 6...8: return "dresden_summer"
        default: return "dresden_autumn"
        }
    }

    /// Sonnenhöhe über Dresden in Grad
    static func elevation(_ d: Date) -> Double {
        let n = d.timeIntervalSince1970 / 86400 - 10957.5, r = Double.pi / 180
        let g = (357.529 + 0.98560028 * n) * r
        let l = (280.459 + 0.98564736 * n + 1.915 * sin(g) + 0.02 * sin(2 * g)) * r
        let dec = asin(sin(23.44 * r) * sin(l)), ra = atan2(cos(23.44 * r) * sin(l), cos(l))
        let sid = (280.46062 + 360.98564737 * n + 13.738) * r
        let lat = 51.051 * r
        return asin(sin(lat) * sin(dec) + cos(lat) * cos(dec) * cos(sid - ra)) / r
    }

    private static func colors(_ e: Double) -> [Color] {
        typealias C = (Double, Double, Double)
        let stops: [(Double, C, C)] = [
            (-12, (0.01, 0.02, 0.07), (0.05, 0.08, 0.20)), (-6, (0.04, 0.07, 0.20), (0.35, 0.22, 0.36)),
            (0, (0.17, 0.28, 0.52), (0.98, 0.58, 0.34)), (8, (0.24, 0.48, 0.80), (0.76, 0.84, 0.92)), (30, (0.16, 0.42, 0.80), (0.62, 0.80, 0.95))]
        let x = min(30, max(-12, e))
        let i = max(0, (stops.firstIndex { $0.0 >= x } ?? 1) - 1)
        let a = stops[i], b = stops[i + 1], f = (x - a.0) / (b.0 - a.0)
        func mix(_ p: C, _ q: C) -> Color { Color(red: p.0 + (q.0 - p.0) * f, green: p.1 + (q.1 - p.1) * f, blue: p.2 + (q.2 - p.2) * f) }
        return [mix(a.1, b.1), mix(a.2, b.2)]
    }

    private static let stars: [(x: Double, y: Double, r: Double, a: Double)] = {
        var s: UInt64 = 7
        func n() -> Double { s = s &* 6364136223846793005 &+ 1442695040888963407; return Double(s >> 33) / Double(1 << 31) }
        return (0..<170).map { _ in (n(), n(), 0.4 + n() * 0.9, 0.3 + n() * 0.7) }
    }()

    var body: some View {
        TimelineView(.everyMinute) { t in
            let e = Self.elevation(t.date)
            let night = min(1, max(0, (3 - e) / 12))
            GeometryReader { g in
                let h = max(g.size.width * 756 / 1344, g.size.height * (g.size.width < g.size.height * 0.7 ? 0.76 : 0.62))
                ZStack(alignment: .bottom) {
                    LinearGradient(colors: Self.colors(e), startPoint: .top, endPoint: UnitPoint(x: 0.5, y: 0.72))
                    Canvas { c, s in
                        for p in Self.stars {
                            c.fill(Path(ellipseIn: CGRect(x: p.x * s.width, y: p.y * s.height * 0.62, width: p.r * 2, height: p.r * 2)), with: .color(.white.opacity(p.a)))
                        }
                    }
                    .opacity(min(1, max(0, (-6 - e) / 6)))
                    Image(image).resizable().frame(width: h * 1344 / 756, height: h)
                        .colorMultiply(Color(red: 1 - 0.62 * night, green: 1 - 0.58 * night, blue: 1 - 0.42 * night))
                        // Hochformat: Ausschnitt mit der Frauenkirche
                        .offset(x: max(0, (h * 1344 / 756 - g.size.width) / 2 - h * 0.06))
                        .frame(width: g.size.width, height: h).clipped()
                }
                .frame(width: g.size.width, height: g.size.height)
            }
        }
        .ignoresSafeArea()
        .accessibilityHidden(true)
    }
}
