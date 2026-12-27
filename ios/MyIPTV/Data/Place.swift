import Foundation

/// Ort für das Wetter (Einstellungen → Darstellung), nur dieses Gerät; Vorgabe Dresden – wie `data/WeatherPlace.kt`.
/// Er gilt für Kachel, Wetterseite, Radar und den Himmel (Wetter, Sonne, Mond, Planeten, Sterne). Das Bild bleibt Dresden, außer der Ort hat ein eigenes (`scene`).
struct Place: Codable, Hashable, Sendable {
    var name: String, region: String, lat: Double, lon: Double

    static let dresden = Place(name: "Dresden", region: "Sachsen, Deutschland", lat: 51.05, lon: 13.74)
    /// Orte mit eigenem Hintergrundbild und Schlüssel ihrer Bilder, stehen im Menü oben – wie `WeatherPlace.PICTURED`
    static let pictured: [(place: Place, scene: String?)] = [(dresden, nil), (Place(name: "Wehrsdorf", region: "Sachsen, Deutschland", lat: 51.0548, lon: 14.3875), "wehrsdorf")]
    private static let store = "weather_place"

    static var current: Place {
        #if DEBUG
        // Probelauf: Wetterseite bzw. Himmel für einen anderen Ort („Breite,Länge“)
        let env = ProcessInfo.processInfo.environment
        if let v = env["MYIPTV_ORT"]?.split(separator: ",").compactMap({ Double($0) }), v.count == 2 { return Place(name: "Test", region: "", lat: v[0], lon: v[1]) }
        if env["MYIPTV_PAGE"] == "wetterort" { return Place(name: "Rostock", region: "Mecklenburg-Vorpommern, Deutschland", lat: 54.0887, lon: 12.1405) }
        #endif
        return UserDefaults.standard.data(forKey: store).flatMap { try? JSONDecoder().decode(Place.self, from: $0) } ?? dresden
    }
    static func set(_ p: Place) {
        let d = UserDefaults.standard
        if p == dresden { d.removeObject(forKey: store) } else { d.set(try? JSONEncoder().encode(p), forKey: store) }
        SkyMath.place = p
        // der heutige Schnee gehörte zum alten Ort
        d.removeObject(forKey: "snow_day"); d.removeObject(forKey: "city_snow_day")
    }

    /// Ort mit eigenem Bild auf der Startseite („<ort>_<jahreszeit>“ aus `ios/tools/bilder.py`), sonst nil = Dresden
    var scene: String? { Self.pictured.first { abs(lat - $0.place.lat) < 0.03 && abs(lon - $0.place.lon) < 0.04 }?.scene }

    /// Zeiten kommen in der Ortszeit
    var query: String { "latitude=\(lat)&longitude=\(lon)&timezone=auto" }
    /// die gemerkte Vorhersage, je Ort eine eigene
    var file: String { "weather_\(lat)_\(lon).json" }

    /// Orte zu einem Namen, deutsche und große zuerst
    static func search(_ name: String) async throws -> [Place] {
        var c = URLComponents(string: "https://geocoding-api.open-meteo.com/v1/search")!
        c.queryItems = [URLQueryItem(name: "name", value: name), URLQueryItem(name: "count", value: "50"), URLQueryItem(name: "language", value: "de"), URLQueryItem(name: "format", value: "json")]
        guard let u = c.url?.absoluteString else { return [] }
        guard let o = try JSONSerialization.jsonObject(with: try await Http.data(u, timeout: 15)) as? [String: Any] else { return [] }
        func weight(_ x: [String: Any]) -> Double { x.str("country_code") == "DE" ? x.dbl("population") * 10 + 5000 : x.dbl("population") }
        let hits = o.list("results").enumerated().sorted { (weight($0.element), -$0.offset) > (weight($1.element), -$1.offset) }
        var out: [Place] = []
        for (_, x) in hits where x["latitude"] != nil && x["longitude"] != nil && !x.str("name").isEmpty {
            let n = x.str("name")
            var parts: [String] = []
            for k in ["admin3", "admin1", "country"] { let v = x.str(k); if !v.isEmpty, v != n, !parts.contains(v) { parts.append(v) } }
            var p = Place(name: n, region: parts.joined(separator: ", "), lat: x.dbl("latitude"), lon: x.dbl("longitude"))
            // Dresden aus der Suche = die Vorgabe (mit Hochland-Schnee)
            if n == dresden.name, abs(p.lat - dresden.lat) < 0.03, abs(p.lon - dresden.lon) < 0.03 { p = dresden }
            if !out.contains(p) { out.append(p) }
            if out.count == 12 { break }
        }
        return out
    }
}
