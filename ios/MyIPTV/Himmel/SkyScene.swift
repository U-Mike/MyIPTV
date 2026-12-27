import CoreImage
import SpriteKit

/// Der Himmel am eingestellten Ort – Nachbau von `ui/SkyView.kt` mit SpriteKit (die Grafikeinheit zeichnet, das spart Akku).
/// Alle Größen beziehen sich wie dort auf Breite `w` und Höhe `h` des Bildes; `y` zählt von oben.
@MainActor
final class SkyScene: SKScene {
    var weather: Weather? { didSet { if weather != oldValue { weatherChanged() } } }
    var showLabels = false
    var showLines = true
    /// Flächen, die Namen frei lassen (Uhr und Temperatur der Ruheansicht), Ursprung oben links
    var labelAvoid: [CGRect] = []

    private var w: Double { Double(size.width) }
    private var h: Double { Double(size.height) }
    private func at(_ x: Double, _ y: Double) -> CGPoint { CGPoint(x: x, y: h - y) }

    // Ebenen
    private let backA = SKSpriteNode(), backB = SKSpriteNode()
    private let sunBloom = SKSpriteNode(), sunDisc = SKSpriteNode(), moon = SKSpriteNode()
    private let night = SKNode(), lineLayer = SKNode(), labelLayer = SKNode()
    private let deck = SKSpriteNode(), cloudLayer = SKNode(), precip = SKNode()
    private let land = SKSpriteNode(), landNew = SKSpriteNode(), glow = SKSpriteNode(), lamps = SKSpriteNode(), water = SKSpriteNode(), bridge = SKSpriteNode()
    private let fog = SKSpriteNode(), flash = SKSpriteNode(color: .white, size: .zero)

    // Zustand
    private struct Season: Decodable { let horizon: Double; let skyline: [Double]; var focus: Double?; var rooms: [Room]? }
    private struct Room: Decodable { let steady: Bool; let alpha: Double; let panes: [[Int]] }
    private static let seasons: [String: Season] = {
        guard let u = Bundle.main.url(forResource: "himmel", withExtension: "json"), let d = try? Data(contentsOf: u) else { return [:] }
        return (try? JSONDecoder().decode([String: Season].self, from: d)) ?? [:]
    }()
    /// ein Raum in den Bildern anderer Orte: geht für sich in zufälligen Abständen an und aus (wie `WindowLights` in Android)
    private struct RoomLight { let steady: Bool; let lamps: [SKSpriteNode], glows: [SKSpriteNode]; let rects: [CGRect]; var on: Bool, level: Double, wait: Double }
    private var rooms: [RoomLight] = []
    private let roomGlow = SKNode(), roomLamps = SKNode()
    private var season = ""
    private var landRect = CGRect.zero // Ursprung oben links
    private var landImage: CGImage?
    private var horizonY = 0.0
    private var nightF = 0.0, cover = 0.25, coverSet = false, lightAlpha = 0.0
    private var lastBuild = 0.0, building = false, dirty = true
    private var last = 0.0
    private var day: SkyMath.Day?, dayStamp = Date.distantPast, dayKey = Int.min, place = SkyMath.place
    private var moonR = 0.0, moonAlpha = 0.0
    private var fixedHour: Double? = ProcessInfo.processInfo.environment["MYIPTV_HOUR"].flatMap(Double.init)

    override func didMove(to view: SKView) {
        guard backA.parent == nil else { return }
        backgroundColor = .black
        scaleMode = .resizeFill
        for (n, z) in [(backA, 0), (backB, 1), (sunBloom, 2), (sunDisc, 3), (moon, 4), (deck, 20), (land, 40), (landNew, 41), (glow, 42), (lamps, 43),
                       (water, 44), (bridge, 45), (fog, 60), (flash, 70)] as [(SKNode, CGFloat)] { n.zPosition = z; addChild(n) }
        for (n, z) in [(roomGlow, 42), (roomLamps, 43), (night, 5), (lineLayer, 6), (labelLayer, 12), (cloudLayer, 21), (precip, 50)] as [(SKNode, CGFloat)] { n.zPosition = z; addChild(n) }
        glow.blendMode = .add
        for n in [backA, backB, deck, fog, flash] { n.anchorPoint = .zero }
        makeStars()
        checkSeason()
    }

    override func didChangeSize(_ old: CGSize) {
        guard backA.parent != nil, w > 1, h > 1 else { return }
        layout()
        dirty = true
        projTime = 0
        cloudsFor = .zero
        precipKey = ""
        setupParticles()
    }

    // MARK: Landschaft

    /// Einstellung „Jahreszeit“ geht vor, sonst Datum und Schnee wie in der Android-App
    func checkSeason() {
        let d = UserDefaults.standard
        let today = Date().formatted(.iso8601.year().month().day())
        if let x = weather {
            if x.snowDepthCm > 0 { d.set(today, forKey: "snow_day") }
            if x.citySnowCm > 0 { d.set(today, forKey: "city_snow_day") }
        }
        var s = d.string(forKey: "season") ?? "auto"
        if s == "auto" {
            let m = Calendar.current.component(.month, from: Date())
            s = m == 12 || m == 1 ? "autumn" : m == 2 ? "spring" : m <= 5 ? "spring" : m <= 8 ? "summer" : "autumn"
            if s != "summer" {
                if d.string(forKey: "city_snow_day") == today { s = "winter" } else if d.string(forKey: "snow_day") == today { s = "highland" }
            }
        }
        // eigenes Bild des Orts; fehlt die Jahreszeit dort (noch), gilt das Herbstbild
        if let o = SkyMath.place.scene { s = Self.seasons["\(o)_\(s)"] != nil ? "\(o)_\(s)" : "\(o)_autumn" }
        guard s != season, Self.seasons[s] != nil else { return }
        season = s
        func image(_ n: String) -> UIImage? { Bundle.main.path(forResource: "\(s)_\(n)", ofType: "png").flatMap(UIImage.init(contentsOfFile:)) }
        landImage = image("land")?.cgImage
        for (n, i) in [(glow, "glow"), (lamps, "lamps"), (water, "water"), (bridge, "bridge")] { n.texture = image(i).map { SKTexture(image: $0) }; n.isHidden = n.texture == nil }
        makeRooms(image("lamps")?.cgImage)
        layout()
        dirty = true
    }

    // MARK: Fenster

    private static let reach = 40.0 // so weit (Bildpunkte) reicht der Lichtschein um ein Fenster

    /// wie lange (Sekunden) ein Raum hell bzw. dunkel bleibt – im Schnitt leuchten rund drei von fünf
    private static func roomTime(_ on: Bool) -> Double { on ? .random(in: 90...480) : .random(in: 60...300) }

    private func makeRooms(_ img: CGImage?) {
        roomGlow.removeAllChildren(); roomLamps.removeAllChildren(); rooms = []
        guard let list = Self.seasons[season]?.rooms, let img else { return }
        lamps.isHidden = true
        for r in list {
            let rects = r.panes.map { CGRect(x: $0[0], y: $0[1], width: $0[2] - $0[0], height: $0[3] - $0[1]) }
            let l = rects.map { SKSpriteNode(texture: img.cropping(to: $0).map { SKTexture(cgImage: $0) }) }
            let g = rects.map { b in
                let n = SKSpriteNode(texture: Self.windowGlow(b.size, bright: r.alpha)); n.blendMode = .add; return n
            }
            l.forEach(roomLamps.addChild); g.forEach(roomGlow.addChild)
            let on = r.steady || Double.random(in: 0..<1) < 0.6
            rooms.append(RoomLight(steady: r.steady, lamps: l, glows: g, rects: rects, on: on, level: on ? 1 : 0, wait: Self.roomTime(on) * .random(in: 0...1)))
        }
    }

    /// weicher Lichtschein eines Fensters in halber Auflösung, am Rand der Fläche genau 0
    private static func windowGlow(_ s: CGSize, bright: Double) -> SKTexture? {
        let w = Int(s.width + 2 * reach) / 2, h = Int(s.height + 2 * reach) / 2, q = 13.9 * 2.0.squareRoot()
        func profile(_ n: Int, _ size: Double) -> [Double] {
            (0..<n).map { i in
                let x = (Double(i) + 0.5) * (size + 2 * reach) / Double(n) - reach
                return max(0, 0.5 * (erf(x / q) - erf((x - size) / q)) - 0.5 * (erf((reach + size) / q) - erf(reach / q)))
            }
        }
        let fx = profile(w, s.width), fy = profile(h, s.height)
        var px = [UInt8](repeating: 0, count: w * h * 4)
        for y in 0..<h { for x in 0..<w {
            let v = min(1, 2 * bright * fx[x] * fy[y]), i = (y * w + x) * 4
            px[i] = UInt8(205 * v); px[i + 1] = UInt8(151 * v); px[i + 2] = UInt8(77 * v); px[i + 3] = UInt8(255 * v)
        } }
        return CGDataProvider(data: Data(px) as CFData).flatMap {
            CGImage(width: w, height: h, bitsPerComponent: 8, bitsPerPixel: 32, bytesPerRow: w * 4, space: CGColorSpace(name: CGColorSpace.sRGB)!,
                    bitmapInfo: CGBitmapInfo(rawValue: CGImageAlphaInfo.premultipliedLast.rawValue), provider: $0, decode: nil, shouldInterpolate: true, intent: .defaultIntent)
        }.map { SKTexture(cgImage: $0) }
    }

    private func layoutRooms() {
        let k = landRect.width / 1344
        for r in rooms { for (i, b) in r.rects.enumerated() {
            let p = at(landRect.minX + b.midX * k, landRect.minY + b.midY * k)
            r.lamps[i].position = p; r.lamps[i].size = CGSize(width: b.width * k, height: b.height * k)
            r.glows[i].position = p; r.glows[i].size = CGSize(width: (b.width + 2 * Self.reach) * k, height: (b.height + 2 * Self.reach) * k)
        } }
    }

    private func roomsStep(_ dt: Double) {
        for i in rooms.indices {
            if !rooms[i].steady {
                rooms[i].wait -= dt
                if rooms[i].wait <= 0 { rooms[i].on.toggle(); rooms[i].wait = Self.roomTime(rooms[i].on) }
                rooms[i].level = min(1, max(0, rooms[i].level + (rooms[i].on ? dt : -dt) / 0.5))
            }
            let a = lightAlpha * rooms[i].level
            for n in rooms[i].lamps { n.alpha = a; n.isHidden = a <= 0 }
            for n in rooms[i].glows { n.alpha = a * 0.9; n.isHidden = a <= 0 }
        }
    }

    private func layout() {
        guard let s = Self.seasons[season], w > 1 else { return }
        var lw = w, lh = w * 756 / 1344, x = 0.0
        if h > w {
            // Hochformat: Ausschnitt mit der Kirche
            lh = max(lh, h * 0.6); lw = lh * 1344 / 756
            x = min(0, max(w - lw, w * 0.5 - lw * (s.focus ?? 0.24)))
        }
        // breiter als der Fernseher (iPhone quer): Horizont bleibt auf gleicher Höhe, unten fällt etwas Wasser weg
        let y = lh > h ? s.horizon * (h - lh) : h - lh
        landRect = CGRect(x: x, y: y, width: lw, height: lh)
        horizonY = y + lh * s.horizon
        for n in [land, landNew, glow, lamps, water, bridge] { n.size = landRect.size; n.position = at(x + lw / 2, y + lh / 2) }
        layoutRooms()
        for n in [backA, backB] { n.size = size; n.position = .zero }
        flash.size = size; flash.alpha = 0
        fog.size = CGSize(width: w, height: h * 0.6)
        deck.size = CGSize(width: w, height: horizonY + lh * 0.15)
        deck.position = CGPoint(x: 0, y: h - deck.size.height)
        if deck.texture == nil {
            deck.texture = gradient([(RGB(0xB4BAC4).cg(255), 0), (RGB(0xA9B0BB).cg(255), 0.6), (RGB(0xA9B0BB).cg(120), 0.8), (RGB(0xA9B0BB).cg(120), 1)])
            fog.texture = gradient([(RGB(0xC9CED6).cg(0), 0), (RGB(0xC9CED6).cg(170), 1)])
        }
    }

    private func gradient(_ s: [(CGColor, CGFloat)]) -> SKTexture {
        let f = UIGraphicsImageRendererFormat(); f.scale = 1
        return SKTexture(image: UIGraphicsImageRenderer(size: CGSize(width: 4, height: 256), format: f).image { c in
            let g = CGGradient(colorsSpace: CGColorSpace(name: CGColorSpace.sRGB), colors: s.map(\.0) as CFArray, locations: s.map(\.1))!
            c.cgContext.drawLinearGradient(g, start: .zero, end: CGPoint(x: 0, y: 256), options: [])
        })
    }

    private func skyline(_ x: Double) -> Double {
        guard let s = Self.seasons[season]?.skyline, !s.isEmpty else { return h * 0.5 }
        let i = Int((x - landRect.minX) / landRect.width * Double(s.count))
        return landRect.minY + landRect.height * s[min(s.count - 1, max(0, i))]
    }

    // MARK: ruhiger Himmel, einmal je Minute

    private static let keys: [(h: Double, top: RGB, mid: RGB, hor: RGB)] = [
        (0, RGB(0x02040E), RGB(0x080E26), RGB(0x141B3E)), (4.5, RGB(0x03061A), RGB(0x0B1230), RGB(0x1D2049)), (6, RGB(0x101A47), RGB(0x3B3F7A), RGB(0x9A5A78)),
        (7, RGB(0x27458E), RGB(0x6F7FB8), RGB(0xF2A070)), (8.5, RGB(0x1F5BB8), RGB(0x4D8AD6), RGB(0xA9CFF0)), (13, RGB(0x1652B4), RGB(0x3E80D2), RGB(0x9CC8EF)),
        (16.5, RGB(0x1D55AE), RGB(0x4F86CF), RGB(0xB5CDEB)), (18.3, RGB(0x2A3B83), RGB(0x7A6AA6), RGB(0xF29A62)), (19.5, RGB(0x1B1E55), RGB(0x4A3874), RGB(0xB45A6A)),
        (21, RGB(0x050A22), RGB(0x111739), RGB(0x2A2350)), (24, RGB(0x02040E), RGB(0x080E26), RGB(0x141B3E))]

    private struct Glow: Sendable { var x, y, r: Double; var c: RGB; var a, sharp: Double }
    private struct Back: Sendable {
        var bw, bh: Int; var end: Double; var top, mid, hor, deckColor: RGB; var deck: Double; var glow: Glow
        var sat, r, g, b: Double
    }

    private func rebuild(_ now: Date) {
        guard w > 1, !building else { return }
        building = true; dirty = false
        if dayKey != SkyMath.solarDay(now) { day = SkyMath.day(now); dayKey = SkyMath.solarDay(now) }
        if !Calendar.current.isDate(dayStamp, inSameDayAs: now) { dayStamp = now; checkSeason() }
        let hour = fixedHour ?? SkyMath.skyHour(now, day)
        nightF = SkyMath.nightness(hour)
        let wx = weather
        let target = Double(wx?.cloudCover ?? 25) / 100
        cover = coverSet ? cover + min(0.05, max(-0.05, target - cover)) : target
        if wx != nil { coverSet = true }
        let i = min(Self.keys.count - 2, max(0, (Self.keys.lastIndex { $0.h <= hour }) ?? 0)), a = Self.keys[i], b = Self.keys[i + 1]
        let t = min(1, max(0, (hour - a.h) / (b.h - a.h))), s = t * t * (3 - 2 * t)
        let wet = wx?.isRain == true || wx?.isSnow == true, foggy = wx?.isFog == true
        let grey = max(0, cover - 0.35) * 0.85 + (wet ? 0.18 : 0) + (foggy ? 0.35 : 0), dark = wx?.isStorm == true ? 0.35 : 0
        let n = nightF, black = RGB(0, 0, 0)
        func tone(_ c: RGB, _ d: UInt32, _ g: UInt32) -> RGB { c.mix(RGB(d).mix(RGB(g), n), grey).mix(black, dark) }
        let top = tone(a.top.mix(b.top, s), 0x5B6675, 0x12151C), mid = tone(a.mid.mix(b.mid, s), 0x7C8695, 0x1B1F28)
        let hor = tone(a.hor.mix(b.hor, s), 0xA9B1BB, 0x262A34)
        let deckF = min(1, max(0, (cover - 0.6) / 0.4))
        let deckColor = RGB(0xB9C0C9).mix(RGB(0x8C949F), wx?.isRain == true ? 1 : 0.3).mix(RGB(0x1A1D25), n)

        let sun: (elev: Double, az: Double) = fixedHour == nil ? SkyMath.sun(now) : { let f = (hour - 6) / 14; return (60 * sin(.pi * f), 90 + 180 * f) }()
        let up = sun.elev > -1.5
        let hidden = (wet || foggy ? 0.3 : 1) * (1 - cover * 0.75) * (1 - 0.75 * deckF)
        let q = 0.7, r = h * 0.055 * q // Himmelsbild etwas gröber als der Bildschirm
        var g: Glow
        if up {
            // zieht die Sonne dort über den Norden, geht der Blick nach Norden: Osten rechts, Westen links
            let north = fixedHour == nil && SkyMath.sunNorth(now)
            let side = north ? 0.5 + (sun.az > 180 ? sun.az - 360 : sun.az) / 180 : (sun.az - 90) / 180
            let p = min(0.98, max(0.02, side)), arc = min(1, max(0, sun.elev / 30))
            let x = w * (0.08 + 0.84 * p), y = horizonY - (horizonY - h * 0.1) * min(1, sun.elev / 60)
            let low = min(1, max(0, sun.elev / 8))
            g = Glow(x: x * q, y: y * q, r: r * (5 + 5 * (1 - arc)), c: RGB(0xFF6A28).mix(RGB(0xFFF4DC), low), a: 110 * hidden, sharp: 4.2)
            placeSun(x, y, low, sun.elev, hidden * (1 - 0.9 * deckF))
            moonR = 0
        } else {
            let p = moonProgress(now), y = horizonY + h * 0.06 - (horizonY - h * 0.1) * sin(.pi * p)
            let mr = r * 0.42, lit = (1 - cos(2 * .pi * SkyMath.moonPhase(now))) / 2, clear = 1 - cover
            let k = hidden * (0.25 + 0.75 * lit) * (0.6 + 1.1 * clear)
            g = Glow(x: w * (0.08 + 0.84 * p) * q, y: y * q, r: mr * (6 + 6 * clear * lit), c: RGB(0xF4ECCF), a: min(200, 110 * k), sharp: 4)
            moonR = h * 0.055 * 0.42
            moonAlpha = hidden * (0.85 + 0.15 * clear)
            sunBloom.isHidden = true; sunDisc.isHidden = true
        }
        // Farbe der Landschaft
        let dusk = min(1, max(0, (5.5...8).contains(hour) ? 1 - abs(hour - 6.75) / 1.25 : (17...20.5).contains(hour) ? 1 - abs(hour - 18.75) / 1.75 : 0))
        let br = 1 - 0.7 * n - 0.12 * dusk - 0.1 * grey
        lightAlpha = min(1, (n + dusk * 0.6) * 1.4)
        let job = Back(bw: max(2, Int(w * q)), bh: max(2, Int(h * q)), end: horizonY * q, top: top, mid: mid, hor: hor, deckColor: deckColor, deck: deckF, glow: g,
                       sat: 1 - 0.35 * grey - 0.3 * n, r: br * (1 + 0.08 * dusk - 0.12 * n), g: br * (1 - 0.02 * dusk - 0.05 * n), b: br * (1 - 0.08 * dusk + 0.18 * n))
        // Wolkenfarbe
        let base = wx?.isRain == true || wx?.isStorm == true ? RGB(0x9AA2AD) : RGB(0xFFFFFF)
        let warm = (6...8).contains(hour) || (17.5...20).contains(hour) ? 0.35 : 0
        cloudTint = base.mix(RGB(0xFFB38A), warm).mix(hor.mix(black, 0.2), n * 0.85).ui
        let picture = landImage, light = SkyMath.moonLight(now), ms = moonR > 0 ? min(512, max(48, Int(moonR * 6))) : 0, first = backA.texture == nil
        Task.detached(priority: .userInitiated) {
            let sky = Self.paint(job), tinted = picture.flatMap { Self.tint($0, job) }, disc = ms > 0 ? Self.litMoon(light, ms) : nil
            await MainActor.run {
                self.apply(sky, tinted, disc, first)
                self.building = false
            }
        }
    }

    private func apply(_ sky: CGImage?, _ tinted: CGImage?, _ disc: CGImage?, _ first: Bool) {
        if let disc { moon.texture = SKTexture(cgImage: disc) }
        func swap(_ a: SKSpriteNode, _ b: SKSpriteNode, _ i: CGImage?, _ time: Double) {
            guard let i else { return }
            let t = SKTexture(cgImage: i)
            if first || a.texture == nil { a.texture = t; b.texture = nil; b.isHidden = true; return }
            b.removeAllActions()
            if !b.isHidden, let old = b.texture { a.texture = old }
            b.texture = t; b.alpha = 0; b.isHidden = false
            b.run(.sequence([.fadeIn(withDuration: time), .run { a.texture = t; b.isHidden = true }]))
        }
        swap(backA, backB, sky, 3)
        swap(land, landNew, tinted, 3)
        backA.size = size; backB.size = size
    }

    /// Verlauf mit feinem Rauschen gegen Farbstufen, dazu Wolkendecke und Lichtschein
    private nonisolated static func paint(_ b: Back) -> CGImage? {
        var px = [UInt8](repeating: 255, count: b.bw * b.bh * 4)
        var seed = UInt32.random(in: 1...UInt32.max)
        px.withUnsafeMutableBufferPointer { p in
            for y in 0..<b.bh {
                let t = min(1, max(0, (Double(y) + 0.5) / b.end))
                var c = t <= 0.6 ? b.top.mix(b.mid, t / 0.6) : b.mid.mix(b.hor, (t - 0.6) / 0.4)
                if b.deck > 0, Double(y) < b.end {
                    c = c.mix(b.deckColor, (t <= 0.55 ? 235 * b.deck - 85 * b.deck * (t / 0.55) : 150 * b.deck + (40 - 150 * b.deck) * ((t - 0.55) / 0.45)) / 255)
                }
                let r = Float(c.r) + 0.5, g = Float(c.g) + 0.5, bl = Float(c.b) + 0.5
                var o = y * b.bw * 4
                for _ in 0..<b.bw {
                    seed ^= seed << 13; seed ^= seed >> 17; seed ^= seed << 5
                    let n1 = seed
                    seed ^= seed << 13; seed ^= seed >> 17; seed ^= seed << 5
                    let n2 = seed
                    func noise(_ a: UInt32, _ b: UInt32) -> Float { Float(Int32(a & 255) + Int32(b & 255) - 255) / 255 }
                    p[o] = UInt8(min(255, max(0, r + noise(n1, n1 >> 8))))
                    p[o + 1] = UInt8(min(255, max(0, g + noise(n1 >> 16, n1 >> 24))))
                    p[o + 2] = UInt8(min(255, max(0, bl + noise(n2, n2 >> 8))))
                    o += 4
                }
            }
        }
        return px.withUnsafeMutableBytes { raw -> CGImage? in
            guard let c = CGContext(data: raw.baseAddress, width: b.bw, height: b.bh, bitsPerComponent: 8, bytesPerRow: b.bw * 4,
                                    space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue) else { return nil }
            let m = CGPoint(x: b.glow.x, y: Double(b.bh) - b.glow.y)
            c.drawRadialGradient(glowGradient(b.glow.c, b.glow.a, b.glow.sharp), startCenter: m, startRadius: 0, endCenter: m, endRadius: max(1, b.glow.r), options: [])
            return c.makeImage()
        }
    }

    private nonisolated static func glowGradient(_ c: RGB, _ a: Double, _ sharp: Double) -> CGGradient {
        let tail = exp(-sharp)
        let s = (0...32).map { i -> (CGColor, CGFloat) in
            let t = Double(i) / 32, f = 1 - t * t
            return (c.cg(a * (exp(-sharp * t) - tail) / (1 - tail) * f * f), CGFloat(t))
        }
        return CGGradient(colorsSpace: CGColorSpace(name: CGColorSpace.sRGB), colors: s.map(\.0) as CFArray, locations: s.map(\.1))!
    }

    private nonisolated static let ci = CIContext(options: [.workingColorSpace: NSNull(), .outputColorSpace: NSNull()])
    private nonisolated static func tint(_ i: CGImage, _ b: Back) -> CGImage? {
        let s = b.sat, lr = 0.213 * (1 - s), lg = 0.715 * (1 - s), lb = 0.072 * (1 - s)
        let img = CIImage(cgImage: i)
        let o = img.applyingFilter("CIColorMatrix", parameters: [
            "inputRVector": CIVector(x: (lr + s) * b.r, y: lg * b.r, z: lb * b.r, w: 0), "inputGVector": CIVector(x: lr * b.g, y: (lg + s) * b.g, z: lb * b.g, w: 0),
            "inputBVector": CIVector(x: lr * b.b, y: lg * b.b, z: (lb + s) * b.b, w: 0)])
        guard let r = ci.createCGImage(o, from: img.extent) else { return nil }
        return r.copy(colorSpace: CGColorSpace(name: CGColorSpace.sRGB)!) ?? r
    }

    // MARK: Sonne und Mond

    private func placeSun(_ x: Double, _ y: Double, _ arc: Double, _ elev: Double, _ alpha: Double) {
        let r = h * 0.019, center = RGB(0xFFC27A).mix(RGB(0xFFFFFF), arc), limb = RGB(0xEE5A1E).mix(RGB(0xFFEFC8), arc)
        func radial(_ g: CGGradient) -> SKTexture {
            SKTexture(image: UIGraphicsImageRenderer(size: CGSize(width: 128, height: 128)).image { c in
                c.cgContext.drawRadialGradient(g, startCenter: CGPoint(x: 64, y: 64), startRadius: 0, endCenter: CGPoint(x: 64, y: 64), endRadius: 64, options: [])
            })
        }
        sunDisc.texture = radial(CGGradient(colorsSpace: nil, colors: [center.cg(255), center.cg(255), limb.cg(255), limb.cg(0)] as CFArray, locations: [0, 0.55, 0.92, 1])!)
        sunBloom.texture = radial(Self.glowGradient(RGB(0xFF8A3C).mix(RGB(0xFFF8E8), arc), 230 * (0.3 + 0.7 * arc), 3))
        let d = r * 2.12, b = r * 2 * (2.2 + 2.3 * arc)
        sunDisc.size = CGSize(width: d, height: d * (1 - 0.14 * (1 - min(1, max(0, elev / 4)))))
        sunBloom.size = CGSize(width: b, height: b)
        for n in [sunBloom, sunDisc] { n.position = at(x, y); n.alpha = min(1, max(0, alpha)); n.isHidden = false }
    }

    private func moonProgress(_ now: Date) -> Double {
        if let f = fixedHour { return min(1, max(0, (f - 19 + 24).truncatingRemainder(dividingBy: 24) / 11)) }
        // auf der Südhalbkugel zieht der Mond von rechts nach links
        let p = SkyMath.nightProgress(now, day)
        return SkyMath.lat < 0 ? 1 - p : p
    }

    /// Aufnahme des Vollmonds (NASA LRO) als beleuchtete Kugel, die Nachtseite bleibt durchsichtig
    private nonisolated static func litMoon(_ l: (x: Double, y: Double, z: Double, turn: Double), _ s: Int) -> CGImage? {
        guard let p = Bundle.main.path(forResource: "mond", ofType: "jpg"), let i = UIImage(contentsOfFile: p)?.cgImage else { return nil }
        let space = CGColorSpace(name: CGColorSpace.sRGB)!, info = CGImageAlphaInfo.premultipliedLast.rawValue
        var src = [UInt8](repeating: 0, count: s * s * 4), out = src
        src.withUnsafeMutableBytes { b in
            guard let c = CGContext(data: b.baseAddress, width: s, height: s, bitsPerComponent: 8, bytesPerRow: s * 4, space: space, bitmapInfo: info) else { return }
            c.interpolationQuality = .high
            c.draw(i, in: CGRect(x: 0, y: 0, width: s, height: s))
        }
        let half = Double(s) / 2, st = sin(l.turn), ct = cos(l.turn), top = Double(s) - 1.001
        for y in 0..<s {
            for x in 0..<s {
                let nx = (Double(x) + 0.5 - half) / half, ny = (Double(y) + 0.5 - half) / half, rr = nx * nx + ny * ny
                if rr >= 1 { continue }
                let d = nx * l.x - ny * l.y + (1 - rr).squareRoot() * l.z
                let t = min(1, max(0, (d + 0.06) / 0.22)), li = t * t * (3 - 2 * t)
                if li <= 0.004 { continue }
                let a = li * min(1, max(0, (1 - rr.squareRoot()) * half / 1.2)), k = (0.82 + 0.18 * min(1, max(0, d))) * a
                let tx = min(top, max(0, (nx * ct + ny * st) * half + half - 0.5)), ty = min(top, max(0, (ny * ct - nx * st) * half + half - 0.5))
                let ix = Int(tx), iy = Int(ty), fx = tx - Double(ix), fy = ty - Double(iy), o = (y * s + x) * 4, q = (iy * s + ix) * 4
                for c in 0..<3 {
                    let v0 = Double(src[q + c]) * (1 - fx) + Double(src[q + 4 + c]) * fx, v1 = Double(src[q + s * 4 + c]) * (1 - fx) + Double(src[q + s * 4 + 4 + c]) * fx
                    out[o + c] = UInt8(min(255, (v0 * (1 - fy) + v1 * fy) * k))
                }
                out[o + 3] = UInt8(255 * a)
            }
        }
        return out.withUnsafeMutableBytes { CGContext(data: $0.baseAddress, width: s, height: s, bitsPerComponent: 8, bytesPerRow: s * 4, space: space, bitmapInfo: info)?.makeImage() }
    }

    // MARK: Sterne

    private final class Star { let s: SkyStar; let n: SKSpriteNode; var base = 0.0, phase = 0.0, speed = 0.0, bright = 0.0, vis = 1.0; init(_ s: SkyStar, _ n: SKSpriteNode) { self.s = s; self.n = n } }
    private static let tints = [RGB(0xCFE0FF).ui, .white, .white, RGB(0xFFF2D6).ui, RGB(0xFFE2C4).ui]
    private lazy var dot: SKTexture = {
        let f = UIGraphicsImageRendererFormat(); f.scale = 1
        return SKTexture(image: UIGraphicsImageRenderer(size: CGSize(width: 32, height: 32), format: f).image { c in
            let g = CGGradient(colorsSpace: nil, colors: [RGB(0xFFFFFF).cg(255), RGB(0xFFFFFF).cg(255), RGB(0xFFFFFF).cg(0)] as CFArray, locations: [0, 0.6, 1])!
            c.cgContext.drawRadialGradient(g, startCenter: CGPoint(x: 16, y: 16), startRadius: 0, endCenter: CGPoint(x: 16, y: 16), endRadius: 16, options: [])
        })
    }()
    private var field: [Star] = [], figures: [(c: Constellation, stars: [Star], halos: [SKSpriteNode?], lines: [SKSpriteNode])] = []
    private var planets: [(p: SkyMath.Planet, n: SKSpriteNode, halo: SKSpriteNode, s: SkyStar, vis: Double)] = []
    private var labels: [String: SKLabelNode] = [:]
    private var planetMinute = -1
    private var projTime = 0.0, labelFade = 0.0, lineFade = 1.0

    private func sprite(_ c: UIColor) -> SKSpriteNode { let n = SKSpriteNode(texture: dot); n.color = c; n.colorBlendFactor = 1; return n }

    private func makeStars() {
        var g = SystemRandomNumberGenerator()
        func r() -> Double { Double.random(in: 0..<1, using: &g) }
        for _ in 0..<1500 {
            let m = r(); var dec = 0.0
            repeat { dec = asin(1 - r() * (1 + sin(40 * .pi / 180))); let pd = min(100, 90 - dec * 180 / .pi) / 90; if r() <= (1 + 2.2 * pd * pd) / 3.8 { break } } while true
            let s = Star(SkyStar(ra: r() * 2 * .pi, dec: dec), sprite(Self.tints[Int(r() * 5)]))
            s.base = 0.35 + m * m * m * 1.6; s.bright = (s.base - 0.35) / 1.6; s.phase = r() * 6.28; s.speed = 1.2 + r() * 3.2
            field.append(s); night.addChild(s.n)
        }
        // Südhimmel: über Dresden nie zu sehen, nur nahe dem Äquator und südlich davon
        for _ in 0..<480 {
            let m = r(), from: Double = sin(40 * Double.pi / 180)
            let s = Star(SkyStar(ra: r() * 2 * .pi, dec: -asin(from + r() * (1 - from))), sprite(Self.tints[Int(r() * 5)]))
            s.base = 0.35 + m * m * m * 1.6; s.bright = (s.base - 0.35) / 1.6; s.phase = r() * 6.28; s.speed = 1.2 + r() * 3.2
            field.append(s); night.addChild(s.n)
        }
        for c in Constellation.load() {
            let st = c.stars.indices.map { i -> Star in
                let s = Star(c.stars[i], sprite(Self.tints[min(4, max(0, c.tint[i]))])); s.bright = c.bright[i]; s.n.isHidden = c.hidden[i]; night.addChild(s.n); return s
            }
            let halos = c.stars.indices.map { i -> SKSpriteNode? in
                guard c.bright[i] > 0.8, !c.hidden[i] else { return nil }
                let n = sprite(Self.tints[min(4, max(0, c.tint[i]))]); night.addChild(n); return n
            }
            let lines = stride(from: 0, to: c.lines.count, by: 2).map { _ -> SKSpriteNode in
                let n = SKSpriteNode(color: RGB(0xB8C8E8).ui, size: CGSize(width: 1, height: 1)); lineLayer.addChild(n); return n
            }
            figures.append((c, st, halos, lines))
        }
        for p in SkyMath.planets { let a = sprite(p.color.ui), b = sprite(p.color.ui); night.addChild(b); night.addChild(a); planets.append((p, a, b, SkyStar(ra: 0, dec: 0), 0)) }
    }

    private func starsStep(_ t: Double, _ dt: Double, _ now: Date) {
        let sky = nightF * (1 - cover * 0.9)
        night.isHidden = nightF <= 0.02; lineLayer.isHidden = night.isHidden; labelLayer.isHidden = night.isHidden
        if night.isHidden { return }
        let unit = h / 1080 * 2, moved = t - projTime > 0.25
        if moved {
            projTime = t
            let lst = SkyMath.siderealRad(now), sl = sin(lst), cl = cos(lst), la = SkyMath.lat * .pi / 180, sp = sin(la), cp = cos(la)
            // ab der Breite von Dresden steht der Pol immer oben im Bild, an südlicheren Orten im selben Maßstab tiefer
            let scale = (horizonY - h * 0.07) / tan(max(la, Place.dresden.lat * .pi / 180) / 2)
            // stereografisch um den Nordpunkt: Polarstern oben mittig, Horizont gerade von Westen bis Osten
            func project(_ s: SkyStar) -> (x: Double, y: Double, vis: Double) {
                let sh = sl * s.cr - cl * s.sr, ch = cl * s.cr + sl * s.sr, alt = sp * s.sd + cp * s.cd * ch, d = 1 + cp * s.sd - sp * s.cd * ch
                return d < 0.25 ? (-1e4, 1e4, -1) : (w / 2 - scale * s.cd * sh / d, horizonY - scale * alt / d, min(1, max(0, alt / 0.05)))
            }
            for s in field {
                let p = project(s.s)
                s.n.isHidden = p.x < -4 || p.x > w + 4 || p.y < -4 || p.y > horizonY + h * 0.05
                if !s.n.isHidden { s.n.position = at(p.x, p.y); let d = max(0.75, (0.45 + s.base * 0.3) * unit * 1.25); s.n.size = CGSize(width: d, height: d) }
            }
            for f in figures {
                for (i, s) in f.stars.enumerated() {
                    let p = project(s.s); s.vis = p.vis; s.n.position = at(p.x, p.y)
                    let d = max(0.9, (0.4 + 0.75 * s.bright) * unit * 1.25); s.n.size = CGSize(width: d, height: d)
                    if let n = f.halos[i] { n.position = s.n.position; n.size = CGSize(width: d * 2.2, height: d * 2.2) }
                }
                for (k, n) in f.lines.enumerated() {
                    let a = f.stars[f.c.lines[2 * k]], b = f.stars[f.c.lines[2 * k + 1]]
                    n.isHidden = min(a.vis, b.vis) < 0 || max(a.vis, b.vis) <= 0
                    if n.isHidden { continue }
                    let p = a.n.position, q = b.n.position
                    n.position = CGPoint(x: (p.x + q.x) / 2, y: (p.y + q.y) / 2)
                    n.size = CGSize(width: hypot(q.x - p.x, q.y - p.y), height: max(0.5, unit * 0.35 * (1 + 0.4 * labelFade)))
                    n.zRotation = atan2(q.y - p.y, q.x - p.x)
                }
            }
            let minute = Int(now.timeIntervalSince1970 / 60)
            for i in planets.indices {
                if minute != planetMinute { let e = SkyMath.radec(planets[i].p, now); planets[i].s = SkyStar(ra: e.ra, dec: e.dec) }
                let p = project(planets[i].s), b = min(1.6, max(0.3, (5 - planets[i].p.mag) / 5)), d = (0.45 + 0.55 * b) * unit * 1.25
                planets[i].vis = p.vis
                planets[i].n.position = at(p.x, p.y); planets[i].halo.position = at(p.x, p.y)
                planets[i].n.size = CGSize(width: d, height: d); planets[i].halo.size = CGSize(width: d * 2.4, height: d * 2.4)
                planets[i].n.alpha = max(0, sky * p.vis * min(1, 0.55 + 0.35 * b)); planets[i].halo.alpha = planets[i].n.alpha * 0.14 * b
            }
            planetMinute = minute
        }
        for s in field where !s.n.isHidden {
            let f = sin(t * s.speed + s.phase) * sin(t * s.speed * 1.73 + s.phase * 2.1)
            s.n.alpha = sky * min(1, max(0, 0.8 + (0.12 + 0.2 * s.bright) * f)) * (0.4 + 0.5 * s.bright)
        }
        let step = dt / 0.8
        labelFade = showLabels ? min(1, labelFade + step) : max(0, labelFade - step)
        lineFade = showLines ? min(1, lineFade + step) : max(0, lineFade - step)
        for (n, f) in figures.enumerated() {
            for (i, s) in f.stars.enumerated() where !f.c.hidden[i] {
                let k = sin(t * (1.5 + Double(i) * 0.37) + Double(n) * 2.1 + Double(i))
                let a = max(0, sky * s.vis * (0.35 + 0.6 * min(1, s.bright)) * (0.88 + 0.12 * k))
                s.n.alpha = a; f.halos[i]?.alpha = a / 8
            }
            for (k, l) in f.lines.enumerated() where !l.isHidden {
                let v = max(f.stars[f.c.lines[2 * k]].vis, f.stars[f.c.lines[2 * k + 1]].vis)
                l.alpha = sky >= 0.15 ? (22 + 38 * labelFade) / 255 * sky * v * lineFade : 0
            }
        }
        if moved || labelFade < 1 { placeLabels(sky) }
    }

    /// Namen ohne Überschneidung setzen, immer ganz im Bild und über der Stadt
    private func placeLabels(_ sky: Double) {
        guard labelFade > 0 else { labelLayer.removeAllChildren(); labels = [:]; return }
        struct L { let text: String; let x, y, a: Double; let stars: [CGPoint] }
        var list: [L] = []
        let base = sky * labelFade * 0.55
        func top(_ p: CGPoint) -> CGPoint { CGPoint(x: p.x, y: h - p.y) }
        func fixed(_ t: String, _ p: CGPoint, _ dy: Double, _ a: Double) {
            let x = p.x, y = p.y + dy
            if a > 0.01, x >= 0, x <= w, y >= 0, y <= skyline(x) + h * 0.03 { list.append(L(text: t, x: x, y: y, a: a, stars: [])) }
        }
        if figures[0].stars[0].vis > 0 { fixed("Polarstern", top(figures[0].stars[0].n.position), h * 0.03, base) }
        if let p = figures.last, p.stars[0].vis > 0 { fixed("Plejaden", top(p.stars[0].n.position), h * 0.025, base) }
        for p in planets where p.vis > 0 { fixed(p.p.name, top(p.n.position), h * 0.028, base * p.vis) }
        for f in figures {
            guard let name = f.c.name else { continue }
            let seen = f.stars.filter { $0.vis > 0 }.map { top($0.n.position) }.filter { $0.x >= 0 && $0.x <= w && $0.y >= 0 && $0.y <= skyline($0.x) }
            if seen.count >= 2 { list.append(L(text: name, x: seen.map(\.x).reduce(0, +) / Double(seen.count), y: seen.map(\.y).reduce(0, +) / Double(seen.count), a: base, stars: seen)) }
        }
        let fs = max(9, h * 0.019), lh = fs * 1.25
        let slots: [(Double, Double)] = [(0, 0), (0, -1), (0, 1), (0, -2), (0, 2), (1.2, 0), (-1.2, 0), (1.2, -1), (-1.2, -1), (1.2, 1), (-1.2, 1), (0, -3), (0, 3), (0, -4), (0, 4)]
        var placed = labelAvoid, used = Set<String>()
        for l in list.sorted(by: { $0.stars.count < $1.stars.count }) {
            let n = labels[l.text] ?? {
                let n = SKLabelNode(fontNamed: "HelveticaNeue-Light")
                n.text = l.text; n.fontColor = RGB(0xC8D6F0).ui; n.verticalAlignmentMode = .center; labels[l.text] = n; labelLayer.addChild(n); return n
            }()
            n.fontSize = fs
            let half = n.frame.width / 2 + fs * 0.4
            var spots: [(Double, Double)] = []
            for o in slots { spots.append((l.x + o.0 * half, l.y + o.1 * lh)) }
            for q in l.stars { spots.append((Double(q.x), Double(q.y) + lh)); spots.append((Double(q.x), Double(q.y) - lh)) }
            for p in spots where half * 2 < w {
                let x = min(w - half, max(half, p.0))
                let low = (0...8).map { skyline(x - half + half * Double($0) / 4) }.min()! - lh * 0.65
                if low < lh * 0.6 { continue }
                let y = min(low, max(lh * 0.6, p.1)), r = CGRect(x: x - half, y: y - lh / 2, width: half * 2, height: lh)
                if placed.contains(where: { $0.intersects(r) }) { continue }
                placed.append(r); used.insert(l.text)
                n.position = at(x, y); n.alpha = l.a
                break
            }
        }
        for (k, n) in labels where !used.contains(k) { n.removeFromParent(); labels[k] = nil }
    }

    // MARK: Satelliten und Sternschnuppen

    private final class Mover { var x, y, vx, vy, t, life, out, `in`: Double; let n: SKSpriteNode
        init(_ x: Double, _ y: Double, _ vx: Double, _ vy: Double, _ life: Double, _ out: Double, _ fadeIn: Double, _ n: SKSpriteNode) { self.x = x; self.y = y; self.vx = vx; self.vy = vy; t = 0; self.life = life; self.out = out; self.in = fadeIn; self.n = n } }
    private var satellites: [Mover] = []
    private var meteor: (m: Mover, bright: Double, tail: Double)?
    private var lastMeteors: [CGPoint] = []

    private func moversStep(_ dt: Double) {
        let sky = nightF * (1 - cover * 0.9), unit = h / 1080 * 2
        func rnd(_ a: Double, _ b: Double) -> Double { Double.random(in: a...b) }
        func smooth(_ v: Double) -> Double { let x = min(1, max(0, v)); return x * x * (3 - 2 * x) }
        if satellites.count < 3, nightF >= 0.6, rnd(0, 1) < dt / 30 {
            let v = w * rnd(0.018, 0.035), shadow = rnd(0, 1) < 0.1, side = max(1, horizonY * 0.8)
            var x = 0.0, y = 0.0, a = 0.0, fade = 0.0
            if rnd(0, 1) < 0.1 { x = w * rnd(0.05, 0.95); y = rnd(h * 0.04, horizonY * 0.75); a = rnd(0, 2 * .pi); fade = 3 } else {
                let p = rnd(0, 2 * w + 2 * side)
                if p < w { x = p; y = -6; a = .pi * rnd(0.1, 0.9) }
                else if p < w + side { x = -6; y = rnd(h * 0.03, side); a = .pi * rnd(-0.45, 0.45) }
                else if p > w + 2 * side { x = p - w - 2 * side; y = skyline(x) - h * 0.04 - 1; a = -.pi * rnd(0.15, 0.85) }
                else { x = w + 6; y = rnd(h * 0.03, side); a = .pi * rnd(0.55, 1.45) }
            }
            let n = sprite(RGB(0xF2F4FF).ui); let d = max(1.1, unit * 0.7); n.size = CGSize(width: d, height: d); n.zPosition = 10; addChild(n)
            satellites.append(Mover(x, y, v * cos(a), v * sin(a), shadow ? rnd(15, 40) : 600, shadow ? 6 : 3, fade, n))
        }
        satellites.removeAll { s in
            let f = 0.08 + 0.92 * pow(min(1, max(0, (horizonY - s.y) / horizonY)), 1.4)
            s.x += s.vx * f * dt; s.y += s.vy * f * dt; s.t += dt
            let edge = skyline(s.x) - h * 0.04
            if s.t > s.life || s.x < -8 || s.x > w + 8 || s.y < -8 || s.y > edge { s.n.removeFromParent(); return true }
            s.n.position = at(s.x, s.y)
            s.n.alpha = sky * (s.in > 0 ? smooth(s.t / s.in) : 1) * smooth((s.life - s.t) / s.out) * smooth((edge - s.y) / (h * 0.15))
            return false
        }
        if let e = meteor {
            let m = e.m; m.t += dt
            if m.t > m.life { m.n.removeFromParent(); meteor = nil; return }
            let x = m.x + m.vx * m.t, y = m.y + m.vy * m.t, len = hypot(m.vx, m.vy) * e.tail
            m.n.size = CGSize(width: len, height: max(0.6, h / 1000)); m.n.anchorPoint = CGPoint(x: 1, y: 0.5)
            m.n.position = at(x, y); m.n.zRotation = atan2(-m.vy, m.vx)
            m.n.alpha = e.bright * sin(.pi * m.t / m.life) * (1 - cover * 0.6)
            return
        }
        let clear = min(1, max(0, (0.95 - cover) / 0.95))
        guard nightF > 0.6, clear > 0, rnd(0, 1) < dt / 20 * clear else { return }
        var from = CGPoint.zero, gap = -1.0
        for _ in 0..<8 {
            let x = w * rnd(0.02, 0.98), p = CGPoint(x: x, y: max(h * 0.1, skyline(x) - h * 0.12) * rnd(0, 1))
            let g = lastMeteors.map { hypot((p.x - $0.x) / w, (p.y - $0.y) / h) }.min() ?? .infinity
            if g > gap { gap = g; from = p }
        }
        let v = w * rnd(0.55, 1), a = rnd(0.1, 1.2), r = rnd(0, 1), vx = (Bool.random() ? v : -v) * cos(a), vy = v * sin(a)
        var life = rnd(0.25, 0.5), t = 0.0
        while t < life { if from.y + vy * t > skyline(from.x + vx * t) - h * 0.04 { life = t * 0.9; break }; t += 0.01 }
        if life < 0.15 { return }
        let n = SKSpriteNode(texture: tailTexture); n.zPosition = 10; n.alpha = 0; addChild(n)
        meteor = (Mover(from.x, from.y, vx, vy, life, 0, 0, n), 0.25 + 0.45 * r * r * r, 0.03 + 0.025 * r)
        lastMeteors.append(from); if lastMeteors.count > 6 { lastMeteors.removeFirst() }
    }
    private lazy var tailTexture: SKTexture = {
        let f = UIGraphicsImageRendererFormat(); f.scale = 1
        return SKTexture(image: UIGraphicsImageRenderer(size: CGSize(width: 64, height: 2), format: f).image { c in
            let g = CGGradient(colorsSpace: nil, colors: [RGB(0xFFFFFF).cg(0), RGB(0xFFFFFF).cg(255)] as CFArray, locations: [0, 1])!
            c.cgContext.drawLinearGradient(g, start: .zero, end: CGPoint(x: 64, y: 0), options: [])
        })
    }()

    // MARK: Wolken, Regen, Schnee

    @MainActor private final class Cloud { var x = 0.0, y = 0.0, w = 0.0, speed = 0.0, depth = 0.0; let n = SKSpriteNode() }
    private var clouds: [Cloud] = [], cloudTex: [SKTexture] = [], cloudTarget = 0, cloudCover = 0.25, cloudsFor = CGSize.zero, spawnIn = 0.0, appear = 1.0
    private var cloudTint = UIColor.white
    private struct Fall { var n: SKSpriteNode; var x, y, v, size, sway, freq, phase, spin, depth: Double }
    private var falls: [Fall] = [], precipKey = ""

    private func weatherChanged() { dirty = true; checkSeason(); setupParticles() }

    private func makeCloud(_ c: Double) -> Cloud {
        let k = Cloud(); k.depth = Double.random(in: 0..<1)
        let s = Double.random(in: 0.5..<0.95) * (0.65 + k.depth * 0.5) * (1 + c * c * 0.9) * w / 1920, th = 256 * s
        k.w = 512 * s
        k.y = Double.random(in: 0..<1) * max(1, h * 0.33 - th) * (0.5 + k.depth * 0.5) - th * 0.2
        k.speed = w * Double.random(in: 0.003..<0.007) * (0.5 + k.depth)
        k.n.texture = cloudTex.randomElement()
        k.n.anchorPoint = CGPoint(x: 0.5, y: 0)
        k.n.size = CGSize(width: k.w, height: th * Double.random(in: 0.8..<1.25))
        if Bool.random() { k.n.xScale = -1 }
        k.y += th // Unterkante
        k.n.zPosition = k.depth; k.n.colorBlendFactor = 1
        cloudLayer.addChild(k.n)
        return k
    }

    private func setupParticles() {
        guard w > 1 else { return }
        guard let wx = weather else { clouds.forEach { $0.n.removeFromParent() }; clouds = []; cloudTarget = 0; cloudsFor = .zero; return }
        if cloudTex.isEmpty { cloudTex = (0..<12).map(Self.cloudTexture) }
        let c = Double(wx.cloudCover) / 100
        cloudTarget = wx.cloudCover == 0 ? 0 : 2 + Int(c * 8 + c * c * 12)
        cloudCover = c
        if cloudsFor != size {
            cloudsFor = size
            clouds.forEach { $0.n.removeFromParent() }
            clouds = (0..<cloudTarget).map { _ in let k = makeCloud(c); k.x = Double.random(in: -0.15..<1.15) * w; return k }
            appear = 0
        }
        let lv = min(3, max(1, wx.intensity)), key = "\(wx.isRain)|\(wx.isDrizzle)|\(wx.isSnow)|\(lv)"
        if key == precipKey { return }
        precipKey = key
        precip.removeAllChildren(); falls = []
        func r(_ a: Double, _ b: Double) -> Double { Double.random(in: a...b) }
        if wx.isRain {
            let d = wx.isDrizzle, len = d ? 0.012 : 0.018 + 0.008 * Double(lv), v = d ? 0.7 : 0.95 + 0.25 * Double(lv)
            for _ in 0..<(d ? [60, 110, 170] : [110, 230, 420])[lv - 1] {
                let l = h * (len + r(0, len)), n = SKSpriteNode(color: .white, size: CGSize(width: max(0.6, h / (d ? 1300 : 1000 - Double(lv) * 100)), height: l))
                n.colorBlendFactor = 1; n.alpha = wx.isStorm ? 0.59 : Double(80 + lv * 20) / 255
                precip.addChild(n)
                falls.append(Fall(n: n, x: r(0, w), y: r(0, h), v: h * (v + r(0, 0.5)), size: l, sway: 0, freq: 0, phase: 0, spin: 0, depth: 0))
            }
        } else if wx.isSnow {
            let tex = (0..<10).map { _ in Self.flakeTexture() }
            for _ in 0..<[110, 220, 380][lv - 1] {
                let m = r(0, 1), dp = m * m * m, s = h * (0.0018 + dp * (0.007 + 0.002 * Double(lv)) + r(0, 0.0012))
                let n = SKSpriteNode(texture: tex.randomElement()!, size: CGSize(width: s * 2, height: s * 2))
                n.colorBlendFactor = 1; n.alpha = min(1, (120 + dp * 135 + r(0, 30)) / 255); n.zRotation = r(0, 6.28)
                precip.addChild(n)
                falls.append(Fall(n: n, x: r(0, w), y: r(0, h), v: h * (0.03 + dp * 0.11 + r(0, 0.02) + 0.008 * Double(lv)), size: s, sway: h * (0.006 + dp * 0.02) * r(0.5, 1.5),
                                  freq: r(0.4, 1.3), phase: r(0, 6.28), spin: r(-0.78, 0.78), depth: dp))
            }
        }
    }

    private func weatherStep(_ t: Double, _ dt: Double) {
        let wx = weather
        appear = min(1, appear + dt / 2)
        let n = nightF, alpha = (0.55 + 0.45 * min(1, cover + 0.3)) * (1 - n * 0.45) * appear
        deck.alpha = 200 / 255 * min(1, max(0, (cover - 0.6) / 0.4)) * (1 - n * 0.5) * appear
        deck.isHidden = deck.alpha <= 0; deck.color = cloudTint; deck.colorBlendFactor = 1
        let wind = wx?.windScreenX ?? 15, slant = tan(min(60, max(-60, wind)) * .pi / 180)
        var cw = min(4, max(-4, wind / 15)); if abs(cw) < 0.12 { cw = cw < 0 ? -0.12 : 0.12 }
        func enter(_ c: Cloud) { c.x = cw > 0 ? -c.w : w }
        if clouds.count < cloudTarget { spawnIn -= dt; if spawnIn <= 0 { spawnIn = Double.random(in: 4...12); let c = makeCloud(cloudCover); enter(c); clouds.append(c) } }
        var gone = 0
        clouds.removeAll { c in
            c.x += c.speed * cw * dt
            if cw > 0 ? c.x > w + c.w * 0.1 : c.x < -c.w * 1.1 { c.n.removeFromParent(); gone += 1; return true }
            c.n.position = at(c.x + c.w / 2, c.y); c.n.alpha = alpha * (0.6 + 0.4 * c.depth); c.n.color = cloudTint
            return false
        }
        for _ in 0..<gone where clouds.count < cloudTarget { let c = makeCloud(cloudCover); enter(c); clouds.append(c) }

        if wx?.isRain == true {
            let col = RGB(0xD5DDE8).mix(RGB(0x7C8AA2), n).ui, spread = abs(slant) * h
            for i in falls.indices {
                falls[i].y += falls[i].v * dt; falls[i].x += falls[i].v * slant * dt
                if falls[i].y > h { falls[i].y = -falls[i].size; falls[i].x = Double.random(in: 0...(w + spread)) - (slant > 0 ? spread : 0) }
                falls[i].n.position = at(falls[i].x, falls[i].y); falls[i].n.zRotation = atan(slant); falls[i].n.color = col
            }
        } else if wx?.isSnow == true {
            let col = RGB(0xF4F7FF).mix(RGB(0x9AA6BC), n).ui
            let gust = (sin(t * 0.13) * 0.6 + sin(t * 0.37 + 1.1) * 0.4) * h * 0.035 * min(1.5, abs(wind) / 15)
            for i in falls.indices {
                let f = falls[i]
                falls[i].y += f.v * dt
                falls[i].x += (cos(t * f.freq + f.phase) * f.sway * f.freq + f.v * slant + gust * (0.4 + f.depth)) * dt
                if falls[i].y - f.size > h { falls[i].y = -f.size * 2; falls[i].x = Double.random(in: -0.05...1.05) * w }
                if falls[i].x < -f.size * 2 { falls[i].x += w + f.size * 4 } else if falls[i].x > w + f.size * 2 { falls[i].x -= w + f.size * 4 }
                f.n.position = at(falls[i].x, falls[i].y); f.n.zRotation += f.spin * dt; f.n.color = col
                f.n.yScale = 0.75 + 0.25 * sin(t * f.freq * 1.3 + f.phase)
            }
        }
        fog.isHidden = wx?.isFog != true; fog.alpha = 0.85 + 0.15 * sin(t * 0.2)
        if wx?.isStorm == true, Double.random(in: 0..<1) < 0.004 { flash.run(.sequence([.fadeAlpha(to: 0.27, duration: 0), .wait(forDuration: 0.06), .fadeAlpha(to: 0, duration: 0)])) }
        // Lichter der Stadt
        for x in [lamps, bridge] { x.alpha = lightAlpha }
        glow.alpha = lightAlpha * 0.9
        roomsStep(dt)
        water.alpha = lightAlpha * (0.78 + 0.22 * sin(t * 2.3) * sin(t * 0.9 + 1.3))
        water.position.x = land.position.x + sin(t * 1.7) * landRect.width / 1400
    }

    private static func soft(_ c: CGContext, _ x: Double, _ y: Double, _ r: Double, _ s: [(CGColor, CGFloat)]) {
        let p = CGPoint(x: x, y: y)
        c.drawRadialGradient(CGGradient(colorsSpace: nil, colors: s.map(\.0) as CFArray, locations: s.map(\.1))!, startCenter: p, startRadius: 0, endCenter: p, endRadius: r, options: [])
    }

    /// flache, weiche Wolke – drei Arten wie `makeCloudTexture`
    private static func cloudTexture(_ seed: Int) -> SKTexture {
        let type = seed % 3, W = 512.0, H = 256.0
        func r() -> Double { Double.random(in: 0..<1) }
        let half = W * [0.38, 0.45, 0.26][type], cx = W / 2 + (r() - 0.5) * W * 0.06
        let bumps = (0..<(3 + Int(r() * 4))).map { _ in
            (x: cx + (r() * 2 - 1) * half * 0.8, t: H * (type == 0 ? 0.12 + r() * 0.14 : type == 1 ? 0.07 + r() * 0.07 : 0.08 + r() * 0.09), w: W * (0.07 + r() * 0.12))
        }
        let p1 = r() * 6.28, p2 = r() * 6.28, f1 = 1.5 + r() * 2, f2 = 3 + r() * 4, maxT = bumps.map(\.t).max()!
        func thick(_ x: Double) -> Double {
            bumps.reduce(H * 0.03) { m, b in let d = (x - b.x) / b.w; return max(m, b.t * exp(-d * d)) } * min(1, max(0, 1 - abs(x - cx) / half)).squareRoot()
        }
        func mid(_ x: Double) -> Double { H * 0.55 + sin(x / W * f1 * 6.28 + p1) * H * 0.05 }
        var blobs: [(x: Double, y: Double, r: Double, a: Double)] = []
        func add(_ x: Double, _ y: Double, _ rad: Double, _ a: Double) {
            if rad >= H * 0.045 { blobs.append((min(W - rad, max(rad, x)), min(H - rad, max(rad, y)), rad, a)) }
        }
        for _ in 0..<(type == 2 ? 16 : 34) { let x = cx + (r() * 2 - 1) * half, t = thick(x); if t >= H * 0.05 { add(x, mid(x) + (r() * 1.6 - 1) * t * 0.5, t * (0.9 + r() * 0.6), 95) } }
        for _ in 0..<(type == 2 ? 14 : 30) { let x = cx + (r() * 2 - 1) * half, t = thick(x); if t >= H * 0.04 { add(x, mid(x) - t * (0.5 + r() * 0.45), t * (0.45 + r() * 0.4), 75) } }
        for _ in 0..<(type == 2 ? 10 : 24) {
            let x = cx + (r() * 2 - 1) * half * 0.95, t = thick(x)
            if t >= H * 0.04 { add(x, mid(x) + (0.25 + 0.25 * sin(x / W * f2 * 6.28 + p2) + r() * 0.25) * t, t * (0.35 + r() * 0.35), 60) }
        }
        let f = UIGraphicsImageRendererFormat(); f.scale = 1; f.opaque = false
        // gleich in Viertelgröße: Das Vergrößern beim Zeichnen macht die Wolke so weich wie in der Android-App
        return SKTexture(image: UIGraphicsImageRenderer(size: CGSize(width: W / 4, height: H / 4), format: f).image { i in
            let c = i.cgContext
            c.scaleBy(x: 0.25, y: 0.25)
            for b in blobs.sorted(by: { $0.y > $1.y }) {
                let lift = min(1, max(0, (H * 0.55 + maxT * 0.6 - b.y) / max(1, maxT * 1.6))), col = RGB(196, 202, 214).mix(RGB(0xFFFFFF), 0.3 + 0.7 * lift), a = type == 2 ? b.a * 0.8 : b.a
                soft(c, b.x, b.y, b.r, [(col.cg(a), 0), (col.cg(a * 0.75), 0.35), (col.cg(a / 3), 0.7), (col.cg(0), 1)])
            }
            c.setBlendMode(.destinationOut)
            for _ in 0..<(type == 2 ? 22 : 14) {
                let x = cx + (r() * 2 - 1) * half * 1.05, t = thick(x)
                soft(c, x, mid(x) + (Bool.random() ? -1 : 0.7) * t * (0.6 + r() * 0.5), H * (0.04 + r() * 0.06), [(RGB(0, 0, 0).cg(90), 0), (RGB(0, 0, 0).cg(0), 1)])
            }
        })
    }

    private static func flakeTexture() -> SKTexture {
        let f = UIGraphicsImageRendererFormat(); f.scale = 1
        func r() -> Double { Double.random(in: 0..<1) }
        let white = RGB(0xFFFFFF)
        return SKTexture(image: UIGraphicsImageRenderer(size: CGSize(width: 64, height: 64), format: f).image { i in
            let c = i.cgContext
            soft(c, 32, 32, 15.4, [(white.cg(255), 0), (white.cg(170), 0.4), (white.cg(0), 1)])
            let bias = r() * 6.28
            for _ in 0..<(5 + Int(r() * 6)) {
                let a = r() * 6.28, d = 64 * (0.08 + r() * 0.2) * (0.6 + 0.4 * cos(a - bias)), p = 64 * (0.07 + r() * 0.11), k = 150 + r() * 90
                soft(c, min(64 - p, max(p, 32 + cos(a) * d)), min(64 - p, max(p, 32 + sin(a) * d)), p, [(white.cg(k), 0), (white.cg(k / 2), 0.5), (white.cg(0), 1)])
            }
            c.setLineWidth(1.2)
            for _ in 0..<(2 + Int(r() * 3)) {
                let a = r() * 6.28, l = 64 * (0.18 + r() * 0.14)
                c.setStrokeColor(white.cg(70 + r() * 60)); c.move(to: CGPoint(x: 32, y: 32)); c.addLine(to: CGPoint(x: 32 + cos(a) * l, y: 32 + sin(a) * l)); c.strokePath()
            }
        })
    }

    // MARK: Bildtakt

    override func update(_ t: TimeInterval) {
        guard w > 1, !season.isEmpty else { return }
        let dt = last == 0 ? 0 : min(0.1, t - last), now = Date()
        last = t
        if place != SkyMath.place { place = SkyMath.place; dayKey = .min; projTime = 0; coverSet = false; weather = nil; dirty = true; checkSeason() }
        if dirty || t - lastBuild > 60 { lastBuild = t; rebuild(now) }
        moon.isHidden = moonR <= 0 || moonAlpha <= 0.02
        if !moon.isHidden {
            let p = moonProgress(now)
            moon.position = at(w * (0.08 + 0.84 * p), horizonY + h * 0.06 - (horizonY - h * 0.1) * sin(.pi * p))
            moon.size = CGSize(width: moonR * 2, height: moonR * 2); moon.alpha = moonAlpha
        }
        starsStep(t, dt, now)
        if nightF > 0.02 { moversStep(dt) }
        weatherStep(t, dt)
    }
}
