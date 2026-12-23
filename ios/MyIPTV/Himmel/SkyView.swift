import SpriteKit
import SwiftUI

struct SkyView: UIViewRepresentable {
    static let seasons = [("auto", "Automatisch"), ("spring", "Frühling"), ("summer", "Sommer"), ("autumn", "Herbst"), ("winter", "Winter"), ("highland", "Schnee im Hochland")]
    var weather: Weather?
    var labels = false
    var lines = true
    var avoid: [CGRect] = []
    /// nur sichtbar rechnen: unter einer anderen Seite oder dem Player steht das Bild
    var active = true
    var season = ""

    func makeUIView(context: Context) -> SKView {
        let v = SKView()
        v.preferredFramesPerSecond = 30
        v.ignoresSiblingOrder = true
        v.isUserInteractionEnabled = false
        v.backgroundColor = .black
        let s = SkyScene(size: CGSize(width: 1, height: 1))
        s.scaleMode = .resizeFill
        s.weather = weather
        v.presentScene(s)
        return v
    }
    func updateUIView(_ v: SKView, context: Context) {
        guard let s = v.scene as? SkyScene else { return }
        s.weather = weather
        s.showLabels = labels; s.showLines = lines; s.labelAvoid = avoid
        s.checkSeason()
        v.isPaused = !active
    }
}
