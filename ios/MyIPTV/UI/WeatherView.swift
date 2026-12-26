import SwiftUI

private struct Hour { let label: String; let temp: Double; let prob: Int; let code: Int; let day: Bool }
private struct Day { let date: String; let max, min, rain: Double; let prob: Int; let wind: Double; let code: Int }

@MainActor
private final class WeatherModel: ObservableObject {
    @Published var data: [String: Any]?
    @Published var stand = ""
    @Published var problem: String?
    @Published var frames: [(time: Date, image: CGImage)] = []
    private let url = "https://api.open-meteo.com/v1/forecast?current=temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,is_day,wind_speed_10m,wind_direction_10m,wind_gusts_10m,pressure_msl,cloud_cover,precipitation&hourly=temperature_2m,precipitation_probability,precipitation,weather_code,is_day&forecast_hours=24&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_sum,precipitation_probability_max,sunrise,sunset,uv_index_max,wind_speed_10m_max&forecast_days=7&"
    let place = Place.current
    private var cache: URL { FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0].appendingPathComponent(place.file) }

    func run() async {
        if let d = try? Data(contentsOf: cache), let t = (try? cache.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate, Date().timeIntervalSince(t) < 12 * 3600, let o = Self.object(d) { data = o; stand = t.clock }
        while !Task.isCancelled {
            var ok = false
            for wait in [0.0, 2, 5] {
                if wait > 0 { try? await Task.sleep(for: .seconds(wait)) }
                do {
                    let d = try await Http.data(url + place.query, timeout: 20)
                    guard let o = Self.object(d) else { throw AppError("Unerwartete Antwort") }
                    try? d.write(to: cache)
                    data = o; stand = Date().clock; problem = nil; ok = true
                    if let c = o.dict("current") { WeatherService.shared.take(c, place) }
                    break
                } catch { if Task.isCancelled { return }; problem = error.plain }
            }
            if ok, let f = try? await Radar.load(place), !f.isEmpty { frames = f }
            try? await Task.sleep(for: .seconds(ok ? 600 : 30))
        }
    }
    private static func object(_ d: Data) -> [String: Any]? { (try? JSONSerialization.jsonObject(with: d) as? [String: Any]).flatMap { $0["daily"] == nil ? nil : $0 } }
}

/// Regenradar (RainViewer, Zoomstufe 7) über der dunklen Karte von Esri (Zoomstufe 8), der Ort in der Mitte
private enum Radar {
    static let w = 768, h = 512
    private static let esri = "https://services.arcgisonline.com/ArcGIS/rest/services/Canvas"
    static func load(_ place: Place) async throws -> [(time: Date, image: CGImage)] {
        guard let o = try JSONSerialization.jsonObject(with: try await Http.data("https://api.rainviewer.com/public/weather-maps.json", timeout: 20)) as? [String: Any] else { return [] }
        let host = o.str("host"), past = (o.dict("radar")?.list("past") ?? []).suffix(7)
        let n = 256.0 * 256, lat = place.lat * Double.pi / 180
        let ox = (place.lon + 180) / 360 * n - Double(w) / 2, oy = (1 - log(tan(lat) + 1 / cos(lat)) / .pi) / 2 * n - Double(h) / 2
        func tiles(_ size: Double, _ url: @escaping @Sendable (Int, Int) -> String) async -> [(CGRect, CGImage)] {
            await withTaskGroup(of: (CGRect, CGImage)?.self) { g in
                // Spalten über die Datumsgrenze hinweg weiterzählen
                let all = Int(n / size)
                for x in Int((ox / size).rounded(.down))...Int(((ox + Double(w) - 1) / size).rounded(.down)) { for y in Int((oy / size).rounded(.down))...Int(((oy + Double(h) - 1) / size).rounded(.down)) {
                    g.addTask {
                        guard let d = try? await Http.data(url(((x % all) + all) % all, y), timeout: 20), let s = CGImageSourceCreateWithData(d as CFData, nil), let i = CGImageSourceCreateImageAtIndex(s, 0, nil) else { return nil }
                        return (CGRect(x: Double(x) * size - ox, y: Double(h) - (Double(y) * size - oy) - size, width: size, height: size), i)
                    }
                } }
                var out: [(CGRect, CGImage)] = []
                for await t in g { if let t { out.append(t) } }
                return out
            }
        }
        func canvas() -> CGContext? { CGContext(data: nil, width: w, height: h, bitsPerComponent: 8, bytesPerRow: 0, space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) }
        let map = await tiles(256) { "\(esri)/World_Dark_Gray_Base/MapServer/tile/8/\($1)/\($0)" }, names = await tiles(256) { "\(esri)/World_Dark_Gray_Reference/MapServer/tile/8/\($1)/\($0)" }
        var out: [(time: Date, image: CGImage)] = []
        for f in past {
            let path = f.str("path"), rain = await tiles(512) { "\(host)\(path)/256/7/\($0)/\($1)/2/1_1.png" }
            guard let c = canvas() else { return out }
            c.setFillColor(CGColor(srgbRed: 0.106, green: 0.133, blue: 0.188, alpha: 1)); c.fill(CGRect(x: 0, y: 0, width: w, height: h))
            for (r, i) in map { c.draw(i, in: r) }
            c.setAlpha(0.84); for (r, i) in rain { c.draw(i, in: r) }
            c.setAlpha(1); for (r, i) in names { c.draw(i, in: r) }
            let p = CGPoint(x: Double(w) / 2, y: Double(h) / 2 - 13)
            c.setFillColor(CGColor(gray: 0, alpha: 0.8)); c.fillEllipse(in: CGRect(x: p.x - 5, y: p.y - 5, width: 10, height: 10))
            c.setFillColor(CGColor(srgbRed: 0.9, green: 0.22, blue: 0.21, alpha: 1)); c.fillEllipse(in: CGRect(x: p.x - 3.6, y: p.y - 3.6, width: 7.2, height: 7.2))
            if let i = c.makeImage() { out.append((Date(timeIntervalSince1970: f.dbl("time")), i)) }
        }
        return out
    }
}

struct WeatherView: View { var body: some View { Screen(minimum: 0.7) { WeatherBody() } } }

/// Wetterseite nach `WeatherActivity`
private struct WeatherBody: View {
    @StateObject private var m = WeatherModel()
    @Environment(\.u) private var u
    @Environment(\.wide) private var wide
    private let dim = Color(hex: 0xD6DCE3), blue = Color(hex: 0x8FC1FF)

    var body: some View {
        VStack(spacing: 6 * u) {
            PageHead(title: "Wetter in \(m.place.name)") { Text(m.stand.isEmpty ? "" : "Stand \(m.stand)" + (m.problem == nil ? "" : " · keine Verbindung")).sp(wide ? 16 : 12.5).foregroundStyle(Look.dim) }
            if let o = m.data, let c = o.dict("current"), let d = o.dict("daily") {
                if wide {
                    GeometryReader { g in
                        let chart = 128 * u, top = 116 * u, rest = max(130 * u, min(g.size.width / 3, g.size.height - chart - top - 16 * u))
                        ScrollView {
                            VStack(spacing: 8 * u) {
                                HStack(spacing: 8 * u) { now(c).frame(width: 200 * u, height: top).glass(); stats(c, d, 6).frame(height: top).glass() }
                                HourChart(hours: hours(o)).padding(.horizontal, 14 * u).padding(.vertical, 5 * u).frame(height: chart).glass()
                                HStack(spacing: 8 * u) { RadarView(frames: m.frames).frame(width: rest * 1.5); days(d).frame(maxHeight: .infinity).glass() }.frame(height: rest)
                            }
                        }.scrollBounceBehavior(.basedOnSize).scrollIndicators(.hidden)
                    }
                } else {
                    ScrollView {
                        VStack(spacing: 8) {
                            now(c).frame(maxWidth: .infinity).padding(.vertical, 12).glass()
                            stats(c, d, 3).padding(.vertical, 6).glass()
                            ScrollView(.horizontal, showsIndicators: false) { HourChart(hours: hours(o)).frame(width: 760, height: 122).padding(10) }.glass()
                            RadarView(frames: m.frames).aspectRatio(1.5, contentMode: .fit)
                            days(d).frame(height: 300).glass()
                        }
                    }.scrollIndicators(.hidden)
                }
            } else if let p = m.problem { EmptyHint(text: "Wetterdaten konnten nicht geladen werden\n(\(p))\nNeuer Versuch in 30 Sekunden …") }
            else { ProgressView("Wetterdaten werden geladen …").controlSize(.large).frame(maxHeight: .infinity) }
        }
        .padding(.horizontal, wide ? 28 * u : 12).padding(.top, wide ? 10 * u : 4).padding(.bottom, wide ? 8 * u : 0)
        .task { await m.run() }
    }

    private func now(_ c: [String: Any]) -> some View {
        let t = c.dbl("temperature_2m"), code = Int(c.int("weather_code")), day = c.int("is_day") == 1
        return VStack(spacing: 0) {
            HStack(spacing: 10 * u) { Text(Weather.emoji(code, day)).sp(36); Text("\(Int(t.rounded()))°").sp(44, .medium).foregroundStyle(Weather.color(t)) }
            Text(Weather.describe(code, day)).sp(20, .medium).lineLimit(1).minimumScaleFactor(0.6)
        }.padding(.horizontal, 8 * u)
    }

    private func first(_ d: [String: Any], _ k: String) -> Double { num(d, k, 0) }
    private func num(_ d: [String: Any], _ k: String, _ i: Int) -> Double { guard let a = d[k] as? [Any], a.indices.contains(i) else { return 0 }; return (a[i] as? NSNumber)?.doubleValue ?? 0 }
    private func text(_ d: [String: Any], _ k: String, _ i: Int) -> String { guard let a = d[k] as? [Any], a.indices.contains(i) else { return "" }; return a[i] as? String ?? "" }
    private func mm(_ v: Double) -> String { String(format: "%.1f mm", v).replacingOccurrences(of: ".", with: ",") }

    private func stats(_ c: [String: Any], _ d: [String: Any], _ columns: Int) -> some View {
        func r(_ v: Double) -> Int { Int(v.rounded()) }
        let hi = first(d, "temperature_2m_max"), lo = first(d, "temperature_2m_min"), feel = c.dbl("apparent_temperature"), sum = first(d, "precipitation_sum"), prob = r(first(d, "precipitation_probability_max"))
        let from = ["N", "NO", "O", "SO", "S", "SW", "W", "NW"][Int((c.dbl("wind_direction_10m") + 382.5) / 45) % 8]
        let l: [(String, String, String, Color)] = [
            ("↑", "\(r(hi))°", "Höchstwert", Weather.color(hi)), ("↓", "\(r(lo))°", "Tiefstwert", Weather.color(lo)), ("🌡", "\(r(feel))°", "gefühlt", Weather.color(feel)),
            ("🍃", "\(r(c.dbl("wind_speed_10m"))) km/h", "Wind aus \(from)", dim), ("🌬", "\(r(c.dbl("wind_gusts_10m"))) km/h", "Böen", dim),
            ("☔", sum >= 0.1 ? mm(sum) : "\(prob) %", sum >= 0.1 ? "Regen (\(prob) %)" : "Regen", blue), ("💧", "\(c.int("relative_humidity_2m")) %", "Luftfeuchte", blue),
            ("☁️", "\(c.int("cloud_cover")) %", "Bewölkung", dim), ("⏲", "\(r(c.dbl("pressure_msl")))", "hPa", dim), ("🌅", String(text(d, "sunrise", 0).suffix(5)), "Aufgang", Color(hex: 0xFFD27A)),
            ("🌇", String(text(d, "sunset", 0).suffix(5)), "Untergang", Color(hex: 0xFFA86B)), ("☀", "\(r(first(d, "uv_index_max")))", "UV-Index", Color(hex: 0xFFE27A))]
        return VStack(spacing: 0) {
            ForEach(0..<(12 / columns), id: \.self) { row in
                if row > 0 { Color.white.opacity(0.2).frame(height: 1).padding(.horizontal, 8 * u) }
                HStack(spacing: 0) {
                    ForEach(0..<columns, id: \.self) { col in
                        let s = l[row * columns + col]
                        if col > 0 { Color.white.opacity(0.2).frame(width: 1).padding(.vertical, 5 * u) }
                        VStack(spacing: 0) {
                            HStack(spacing: 5 * u) { Text(s.0).sp(16); Text(s.1).sp(18, .medium).lineLimit(1).minimumScaleFactor(0.7) }.foregroundStyle(s.3)
                            Text(s.2).sp(12).foregroundStyle(Color(hex: 0xB0B9C3)).lineLimit(1)
                        }.frame(maxWidth: .infinity, minHeight: 50 * u)
                    }
                }
            }
        }.padding(.horizontal, 4 * u)
    }

    private func hours(_ o: [String: Any]) -> [Hour] {
        guard let h = o.dict("hourly"), let t = h["time"] as? [String] else { return [] }
        return t.indices.map { i in Hour(label: String(t[i].suffix(5).prefix(2)), temp: num(h, "temperature_2m", i), prob: Int(num(h, "precipitation_probability", i)), code: Int(num(h, "weather_code", i)), day: num(h, "is_day", i) == 1) }
    }

    private func days(_ d: [String: Any]) -> some View {
        let dates = d["time"] as? [String] ?? []
        let p = DateFormatter(); p.locale = Locale(identifier: "en_US_POSIX"); p.dateFormat = "yyyy-MM-dd"
        let f = DateFormatter(); f.locale = Locale(identifier: "de_DE"); f.dateFormat = wide ? "EE dd.MM." : "EE"
        return GeometryReader { g in
            let w = g.size.width - 32 * u
            VStack(spacing: 0) {
                ForEach(dates.indices, id: \.self) { i in
                    let hi = num(d, "temperature_2m_max", i), lo = num(d, "temperature_2m_min", i), sum = num(d, "precipitation_sum", i)
                    if i > 0 { Color.white.opacity(0.2).frame(height: 1) }
                    HStack(spacing: 0) {
                        Text(i == 0 ? "Heute" : p.date(from: dates[i]).map(f.string) ?? "").sp(16, i == 0 ? .medium : .regular).frame(width: w * 0.2, alignment: .leading)
                        Text(Weather.emoji(Int(num(d, "weather_code", i)), true)).sp(18).frame(width: w * 0.09, alignment: .leading)
                        Text("↑ \(Int(hi.rounded()))°").sp(17, .medium).foregroundStyle(Weather.color(hi)).frame(width: w * 0.135, alignment: .leading)
                        Text("↓ \(Int(lo.rounded()))°").sp(17).foregroundStyle(Weather.color(lo)).frame(width: w * 0.135, alignment: .leading)
                        Text("💧 " + (sum >= 0.1 ? mm(sum) : "–")).sp(14).foregroundStyle(blue).frame(width: w * 0.18, alignment: .leading)
                        Text("\(Int(num(d, "precipitation_probability_max", i))) %").sp(14).foregroundStyle(blue).frame(width: w * 0.1, alignment: .trailing)
                        Text("\(Int(num(d, "wind_speed_10m_max", i).rounded())) km/h").sp(14).foregroundStyle(dim).frame(width: w * 0.16, alignment: .trailing)
                    }
                    .lineLimit(1).minimumScaleFactor(0.6).frame(maxHeight: .infinity)
                }
            }.padding(.horizontal, 16 * u).padding(.vertical, 6 * u)
        }
    }
}

private struct RadarView: View {
    let frames: [(time: Date, image: CGImage)]
    @State private var n = 0
    @Environment(\.u) private var u
    @ObservedObject private var theme = Theme.shared
    var body: some View {
        ZStack(alignment: .topLeading) {
            Color(hex: 0x1B2230)
            if frames.indices.contains(n) {
                Image(decorative: frames[n].image, scale: 1).resizable()
                Text("\(frames[n].time.clock) Uhr" + (n == frames.count - 1 ? "  ·  aktuell" : "")).sp(13, .medium).opacity(0.85).shadow(color: .black, radius: 2, y: 1).padding(.horizontal, 10 * u).padding(.vertical, 6 * u)
            } else { Text("Radar wird geladen …").sp(13, .medium).padding(10 * u) }
        }
        .clipShape(.rect(cornerRadius: 16 * u)).overlay(RoundedRectangle(cornerRadius: 16 * u).strokeBorder(theme.edgeSoft, lineWidth: u))
        .task(id: frames.last?.time) {
            n = max(0, frames.count - 1)
            while !Task.isCancelled, !frames.isEmpty {
                // auf dem neuesten Bild etwas länger stehen bleiben
                try? await Task.sleep(for: .seconds(n == frames.count - 1 ? 2.5 : 0.6))
                if !Task.isCancelled { n = (n + 1) % frames.count }
            }
        }
        .accessibilityElement().accessibilityLabel("Regenradar")
    }
}

/// je Stunde Uhrzeit, Symbol, Temperaturkurve und Regenwahrscheinlichkeit
private struct HourChart: View {
    let hours: [Hour]
    @Environment(\.u) private var u
    var body: some View {
        Canvas { c, s in
            guard hours.count > 1 else { return }
            let k = s.height / 118, step = s.width / (CGFloat(hours.count) - 0.4), bw = step * 0.6
            let lo = hours.map(\.temp).min()!, span = max(1, hours.map(\.temp).max()! - lo)
            func x(_ i: Int) -> CGFloat { bw / 2 + step * CGFloat(i) }
            func y(_ t: Double) -> CGFloat { (72 - CGFloat((t - lo) / span) * 22) * k }
            func put(_ t: String, _ size: CGFloat, _ color: Color, _ p: CGPoint, _ w: Font.Weight = .regular) { c.draw(Text(t).font(.system(size: size * k, weight: w)).foregroundColor(color), at: p) }
            for (i, h) in hours.enumerated() {
                put(h.label, 12, Look.dim, CGPoint(x: x(i), y: 7 * k))
                if i % 2 == 0 { put(Weather.emoji(h.code, h.day), 16, .white, CGPoint(x: x(i), y: 25 * k)) }
                if i + 1 < hours.count {
                    var p = Path(); p.move(to: CGPoint(x: x(i), y: y(h.temp))); p.addLine(to: CGPoint(x: x(i + 1), y: y(hours[i + 1].temp)))
                    c.stroke(p, with: .color(Weather.color((h.temp + hours[i + 1].temp) / 2)), style: StrokeStyle(lineWidth: 3 * k, lineCap: .round))
                }
                if i % 2 == 0 { put("\(Int(h.temp.rounded()))°", 14, Weather.color(h.temp), CGPoint(x: x(i), y: y(h.temp) - 12 * k), .bold) }
                c.fill(Path(CGRect(x: x(i) - bw / 2, y: 82 * k, width: bw, height: 19 * k)), with: .color(.white.opacity(0.13)))
                if h.prob > 0 { let b = 19 * k * CGFloat(h.prob) / 100; c.fill(Path(CGRect(x: x(i) - bw / 2, y: 101 * k - b, width: bw, height: b)), with: .color(Color(hex: 0x3A8DFF, 0.35 + Double(h.prob) * 0.0065))) }
                if h.prob >= 10 { put("\(h.prob)%", 11, Look.dim, CGPoint(x: x(i), y: 110 * k)) }
            }
        }
        .accessibilityElement().accessibilityLabel("Verlauf der nächsten 24 Stunden")
    }
}
