import SwiftUI

/// Wetter von Open-Meteo für den eingestellten Ort (`Place`, wie `data/Weather.kt`)
struct Weather: Equatable, Sendable {
    var code = 0, cloudCover = 25
    var temperature = 0.0, precipitation = 0.0
    var isDay = true
    var snowDepthCm = 0.0, citySnowCm = 0.0, windSpeed = 0.0, windDirection = 0.0

    /// Blick nach Norden: Westwind treibt nach rechts
    var windScreenX: Double { -sin(windDirection * .pi / 180) * windSpeed }
    var isRain: Bool { (51...67).contains(code) || (80...82).contains(code) || code >= 95 }
    var isSnow: Bool { (71...77).contains(code) || (85...86).contains(code) }
    var isFog: Bool { code == 45 || code == 48 }
    var isStorm: Bool { code >= 95 }
    var isDrizzle: Bool { (51...57).contains(code) }
    var intensity: Int {
        guard isRain || isSnow else { return 0 }
        let byCode = switch code { case 51, 56, 61, 66, 71, 77, 80, 85: 1; case 53, 63, 73, 81: 2; default: 3 }
        return max(byCode, precipitation >= 4 ? 3 : precipitation >= 1 ? 2 : 1)
    }

    static func describe(_ code: Int, _ day: Bool) -> String {
        switch code {
        case 0: day ? "Sonnig" : "Klar"
        case 1: day ? "Überwiegend sonnig" : "Überwiegend klar"
        case 2: "Teils bewölkt"
        case 3: "Bedeckt"
        case 45: "Nebel"
        case 48: "Reifnebel"
        case 51: "Leichter Nieselregen"
        case 53: "Nieselregen"
        case 55: "Starker Nieselregen"
        case 56, 57: "Gefrierender Nieselregen"
        case 61: "Leichter Regen"
        case 63: "Regen"
        case 65: "Starker Regen"
        case 66, 67: "Gefrierender Regen"
        case 71: "Leichter Schneefall"
        case 73: "Schneefall"
        case 75: "Starker Schneefall"
        case 77: "Schneegriesel"
        case 80: "Leichte Regenschauer"
        case 81: "Regenschauer"
        case 82: "Starke Regenschauer"
        case 85: "Leichte Schneeschauer"
        case 86: "Starke Schneeschauer"
        case 95: "Gewitter"
        case 96, 99: "Gewitter mit Hagel"
        default: "Wechselhaft"
        }
    }
    static func emoji(_ code: Int, _ day: Bool) -> String {
        switch code {
        case 0: day ? "☀️" : "🌙"
        case 1: day ? "🌤" : "🌙"
        case 2: "⛅"
        case 45, 48: "🌫"
        case 51, 53, 55, 56, 57: "🌦"
        case 61, 63, 65, 66, 67, 80, 81, 82: "🌧"
        case 71, 73, 75, 77, 85, 86: "🌨"
        case 95, 96, 99: "⛈"
        default: "☁️"
        }
    }
    /// weißes Symbol für die Wetterkachel der Startseite
    static func icon(_ code: Int, _ day: Bool) -> String {
        switch code {
        case 0: day ? "ic_wx_sun" : "ic_wx_moon"
        case 1: day ? "ic_wx_partly" : "ic_wx_moon"
        case 2: day ? "ic_wx_partly" : "ic_wx_partly_night"
        case 45, 48: "ic_wx_fog"
        case 51, 53, 55, 56, 57: "ic_wx_drizzle"
        case 61, 63, 65, 66, 67, 80, 81, 82: "ic_wx_rain"
        case 71, 73, 75, 77, 85, 86: "ic_wx_snow"
        case 95, 96, 99: "ic_wx_storm"
        default: "ic_wx_cloud"
        }
    }
    static func color(_ t: Double) -> Color {
        let s: [(Double, UInt32)] = [(-10, 0x4F8DFF), (0, 0x8FD0FF), (10, 0xF2F6FA), (18, 0xFFE27A), (25, 0xFFA043), (32, 0xFF4B33)]
        if t <= s[0].0 { return Color(hex: s[0].1) }
        guard let i = s.firstIndex(where: { $0.0 > t }) else { return Color(hex: s[5].1) }
        return RGB(s[i - 1].1).mix(RGB(s[i].1), (t - s[i - 1].0) / (s[i].0 - s[i - 1].0)).color
    }
}

/// Farbe in 0…255 – für dieselben Mischungen wie in der Android-App
struct RGB: Sendable {
    var r, g, b: Double
    init(_ r: Double, _ g: Double, _ b: Double) { self.r = r; self.g = g; self.b = b }
    init(_ h: UInt32) { r = Double(h >> 16 & 255); g = Double(h >> 8 & 255); b = Double(h & 255) }
    func mix(_ o: RGB, _ f: Double) -> RGB {
        let t = min(1, max(0, f))
        return RGB(r + (o.r - r) * t, g + (o.g - g) * t, b + (o.b - b) * t)
    }
    var ui: UIColor { UIColor(red: r / 255, green: g / 255, blue: b / 255, alpha: 1) }
    var color: Color { Color(red: r / 255, green: g / 255, blue: b / 255) }
    func cg(_ a: Double) -> CGColor { CGColor(srgbRed: r / 255, green: g / 255, blue: b / 255, alpha: min(1, max(0, a / 255))) }
}

extension Color {
    init(hex: UInt32, _ alpha: Double = 1) {
        self.init(.sRGB, red: Double(hex >> 16 & 255) / 255, green: Double(hex >> 8 & 255) / 255, blue: Double(hex & 255) / 255, opacity: alpha)
    }
}

@MainActor
final class WeatherService: ObservableObject {
    static let shared = WeatherService()
    @Published private(set) var now: Weather?
    private var at = Date.distantPast
    private var loading = false
    private let url = "https://api.open-meteo.com/v1/forecast?current=temperature_2m,weather_code,cloud_cover,precipitation,is_day,snow_depth,wind_speed_10m,wind_direction_10m&"
    private let snow = "https://api.open-meteo.com/v1/forecast?latitude=51.035&longitude=13.905&current=snow_depth&timezone=Europe%2FBerlin"

    init() {
        #if DEBUG
        // Probelauf: „Code,Bewölkung,Temperatur“
        if let t = ProcessInfo.processInfo.environment["MYIPTV_WX"] {
            let v = t.split(separator: ",").compactMap { Double($0) }
            if v.count == 3 { now = Weather(code: Int(v[0]), cloudCover: Int(v[1]), temperature: v[2], windSpeed: 12, windDirection: 270); at = .distantFuture }
        }
        #endif
    }

    func refresh() async {
        guard !loading, Date().timeIntervalSince(at) > 600 else { return }
        loading = true
        defer { loading = false }
        func current(_ u: String) async -> [String: Any]? {
            guard let d = try? await Http.data(u, timeout: 20) else { return nil }
            return (try? JSONSerialization.jsonObject(with: d) as? [String: Any])?.dict("current")
        }
        let place = Place.current
        guard let c = await current(url + place.query) else { return }
        var w = Self.parse(c)
        w.citySnowCm = c.dbl("snow_depth") * 100
        if place == .dresden { w.snowDepthCm = await current(snow).map { $0.dbl("snow_depth") * 100 } ?? now?.snowDepthCm ?? 0 }
        // inzwischen anderer Ort eingestellt: diese Antwort gehört noch zum alten
        guard place == .current else { return }
        now = w; at = Date()
    }

    /// Ort wechseln: der Stand des alten Orts gilt nicht mehr
    func move(to p: Place) {
        guard p != .current else { return }
        Place.set(p)
        if at < Date() { now = nil; at = .distantPast }
        Task {
            // läuft gerade noch eine Abfrage für den alten Ort, erst deren Ende abwarten
            while loading { try? await Task.sleep(for: .milliseconds(200)) }
            await refresh()
        }
    }

    /// frischer Stand der Wetterseite
    func take(_ c: [String: Any], _ place: Place) {
        guard place == .current, c["weather_code"] != nil, at < Date() else { return }
        var w = Self.parse(c)
        w.citySnowCm = now?.citySnowCm ?? 0; w.snowDepthCm = now?.snowDepthCm ?? 0
        if now != nil { at = Date() }
        now = w
    }
    private static func parse(_ c: [String: Any]) -> Weather {
        Weather(code: Int(c.int("weather_code")), cloudCover: Int(c.int("cloud_cover")), temperature: c.dbl("temperature_2m"),
                precipitation: c.dbl("precipitation"), isDay: c.int("is_day") == 1, windSpeed: c.dbl("wind_speed_10m"), windDirection: c.dbl("wind_direction_10m"))
    }
}

extension Dictionary where Key == String, Value == Any {
    func dbl(_ k: String) -> Double { (self[k] as? NSNumber)?.doubleValue ?? Double(str(k)) ?? 0 }
}
