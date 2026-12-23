import SwiftUI

/// Hilfe wie `ui/HelpActivity`: links die Themen, rechts der Text aus Hilfe.txt
struct HelpView: View { var body: some View { Screen { HelpBody() } } }

private struct HelpBody: View {
    private struct Line: Identifiable { let id: Int; let head: Bool; let key, text: String }
    private struct Topic: Identifiable { let id: String; let icon: String; var lines: [Line] }
    private static let topics: [Topic] = {
        guard let u = Bundle.main.url(forResource: "Hilfe", withExtension: "txt"), let s = try? String(contentsOf: u, encoding: .utf8) else { return [] }
        var out: [Topic] = []
        for (n, l) in s.split(separator: "\n").map(String.init).enumerated() {
            if l.hasPrefix("## ") { out[out.count - 1].lines.append(Line(id: n, head: true, key: "", text: String(l.dropFirst(3)))) }
            else if l.hasPrefix("# ") { let p = l.dropFirst(2).components(separatedBy: " | "); out.append(Topic(id: p[0], icon: "ic_m_" + p[1], lines: [])) }
            else if let r = l.range(of: " = ") { out[out.count - 1].lines.append(Line(id: n, head: false, key: String(l[..<r.lowerBound]), text: String(l[r.upperBound...]))) }
            else { out[out.count - 1].lines.append(Line(id: n, head: false, key: "", text: l)) }
        }
        return out
    }()
    @State private var topic = HelpBody.topics.first?.id ?? ""
    @Environment(\.u) private var u
    @Environment(\.wide) private var wide
    @ObservedObject private var theme = Theme.shared

    var body: some View {
        SplitPage(title: "Hilfe", entries: Self.topics.map { SideEntry(id: $0.id, title: $0.id) }, selected: topic, choose: { topic = $0 }) { EmptyView() } tools: { EmptyView() } main: {
            ScrollView {
                VStack(alignment: .leading, spacing: 9 * u) {
                    if let t = Self.topics.first(where: { $0.id == topic }) {
                        HStack(spacing: 10 * u) { Icon(t.icon, 24).foregroundStyle(theme.selText); Text(t.id).sp(21, .medium) }
                        ForEach(t.lines) { l in
                            if l.head { Text(l.text).sp(16, .bold).foregroundStyle(theme.selText).padding(.top, 8 * u) }
                            else if l.key.isEmpty { Text(l.text).sp(15).foregroundStyle(Color(hex: 0xDDE4EE)) }
                            else {
                                HStack(alignment: .top, spacing: 14 * u) {
                                    Text(l.key).sp(14, .medium).padding(.horizontal, 8 * u).padding(.vertical, 3 * u).glass(7).frame(width: (wide ? 200 : 132) * u, alignment: .leading)
                                    Text(l.text).sp(15).foregroundStyle(Color(hex: 0xDDE4EE)).padding(.top, 2 * u)
                                }
                            }
                        }
                    }
                }
                .padding(18 * u).frame(maxWidth: .infinity, alignment: .leading)
            }
            .id(topic).glass()
        }
    }
}
