import SwiftUI

private struct Surface: UIViewRepresentable {
    let view: UIView
    func makeUIView(context: Context) -> UIView { view }
    func updateUIView(_ v: UIView, context: Context) {}
}

struct PlayerView: View {
    @StateObject private var m: PlayerModel
    @ObservedObject private var store = Store.shared
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase
    @State private var controls = true
    @State private var hide: Task<Void, Never>?
    @State private var drag: Double?
    @State private var flash: String?
    @State private var leaving = false
    @ObservedObject private var launcher = Launcher.shared
    @State private var ordering: (target: RecShare.Target, show: EpgEntry)?
    @ObservedObject private var board = RecBoard.shared
    @AppStorage("player_clock") private var clockOn = false
    @ObservedObject private var theme = Theme.shared
    private var k: CGFloat { UIDevice.current.userInterfaceIdiom == .pad ? 1.2 : 1 }

    init(_ r: PlayRequest) { _m = StateObject(wrappedValue: PlayerModel(r)) }

    var body: some View {
        GeometryReader { g in
            ZStack {
                Color.black
                Surface(view: m.surface)
                HStack(spacing: 0) {
                    side(-10)
                    side(10)
                }
                if m.loading { ProgressView().controlSize(.large).tint(.white).allowsHitTesting(false) }
                if let n = m.notice { Text(n).padding(10).background(.black.opacity(0.6), in: .capsule).offset(y: 60).allowsHitTesting(false) }
                if let flash { Text(flash).font(.title2.bold()).padding(14).background(.black.opacity(0.5), in: .capsule).allowsHitTesting(false) }
                if let p = m.problem { failure(p) } else if controls, !leaving { overlay(g.size.width, upright: g.size.height > g.size.width) }
                if leaving { Color.black }
                if clockOn, !controls {
                    TimelineView(.everyMinute) { t in Text(t.date.clock).font(.system(size: 15 * k)).monospacedDigit().opacity(0.4) }
                        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topTrailing).padding(.top, 8).padding(.trailing, 14 + max(0, g.safeAreaInsets.trailing)).allowsHitTesting(false)
                }
            }
            .onChange(of: g.size) { m.applyFit() }
        }
        .overlay { NoteBar() }
        .ignoresSafeArea()
        .foregroundStyle(.white)
        .alert("Auf „\(ordering?.target.name ?? "")“ aufnehmen", isPresented: Binding(get: { ordering != nil }, set: { if !$0 { ordering = nil } }), presenting: ordering) { o in
            Button("Aufnehmen") { Task { if await RecBoard.shared.order(o.target, m.item, o.show) { leave() } } }
            Button("Weiterschauen", role: .cancel) {}
        } message: { o in
            Text("\(o.show.title.isEmpty ? m.item.displayName : "„\(o.show.title)“") bis \(o.show.end.clock). Der Zugang erlaubt nur eine Verbindung, deshalb endet die Wiedergabe hier. Die Aufnahme beginnt, sobald der Auftrag dort ankommt: zu Hause meist sofort, im Standby spätestens nach 15 Minuten.")
        }
        .statusBarHidden(!controls)
        .persistentSystemOverlays(controls ? .automatic : .hidden)
        .onAppear { Turn.playing = true; m.open(); arm() }
        .onDisappear { m.close(); Turn.playing = false }
        .onChange(of: m.loading) { if !m.loading { arm() } }
        .onChange(of: m.finished) { if m.finished { leave() } }
        .onChange(of: launcher.quit) { leave() }
        .onChange(of: phase) {
            if phase == .background { m.background() }
            if phase == .active { m.foreground() }
        }
        .alert("Aufnahme beginnt gleich", isPresented: Binding(get: { m.recordingSoon != nil }, set: { _ in }), presenting: m.recordingSoon) { _ in
            Button("Aufnehmen lassen") { leave() }
            Button("Weiterschauen, nicht aufnehmen", role: .destructive) { m.ignoreRecording() }
        } message: { e in
            Text("„\(e.device)“ nimmt um \(e.start.clock) „\(e.title)“ auf. Der Zugang erlaubt nur eine Verbindung – beim Weiterschauen wird nicht aufgenommen. Ohne Antwort endet die Wiedergabe kurz vorher.")
        }
    }

    private func side(_ s: Double) -> some View {
        Color.clear.contentShape(.rect)
            .onTapGesture(count: 2) {
                if m.isLive { m.toggle() } else { m.skip(s); show(s > 0 ? "+10 s" : "−10 s") }
            }
            .onTapGesture { withAnimation(.easeOut(duration: 0.2)) { controls.toggle() }; arm() }
            .gesture(DragGesture(minimumDistance: 60).onEnded { v in
                if v.translation.height > 120, abs(v.translation.width) < 100 { leave() }
                else if m.isLive, abs(v.translation.width) > 120, abs(v.translation.height) < 80 { m.step(v.translation.width < 0 ? 1 : -1); controls = true; arm() }
            })
    }

    /// Erst den Film schließen und das iPhone zurückdrehen, dann die Seite dahinter zeigen – so muss sie nicht im Querformat neu aufgebaut werden
    private func leave() {
        guard !leaving else { return }
        #if DEBUG
        if Demo.old { dismiss(); return }
        #endif
        leaving = true
        hide?.cancel()
        m.close()
        guard Touch.phone else { dismiss(); return }
        Turn.playing = false
        Task { try? await Task.sleep(for: .seconds(0.45)); dismiss() }
    }

    private func show(_ t: String) {
        flash = t
        Task { try? await Task.sleep(for: .seconds(0.7)); if flash == t { flash = nil } }
    }

    private func arm() {
        hide?.cancel()
        guard controls else { return }
        #if DEBUG
        if ProcessInfo.processInfo.environment["MYIPTV_HOLD"] != nil { return }
        #endif
        hide = Task {
            try? await Task.sleep(for: .seconds(pad ? 5 : 3.5))
            if !Task.isCancelled, m.playing, !m.loading, drag == nil { withAnimation(.easeIn(duration: 0.3)) { controls = false } }
        }
    }

    private func failure(_ t: String) -> some View {
        VStack(spacing: 18) {
            Image(systemName: "exclamationmark.triangle").font(.largeTitle)
            Text(t).multilineTextAlignment(.center).frame(maxWidth: 420)
            HStack {
                Button("Zurück") { leave() }.buttonStyle(GlassButton())
                Button("Erneut versuchen") { m.retry() }.buttonStyle(GlassButton(on: true))
            }
        }
        .padding(30).background(LinearGradient(colors: theme.toast, startPoint: .topLeading, endPoint: .bottomTrailing), in: .rect(cornerRadius: 18)).overlay(RoundedRectangle(cornerRadius: 18).strokeBorder(theme.edge))
    }

    private var pad: Bool { !Touch.phone }
    private func overlay(_ width: CGFloat, upright: Bool) -> some View {
        // Abstand der Tasten nach der Bildbreite – hochkant passen sonst nicht alle nebeneinander
        let n = CGFloat(1 + (m.hasQueue ? 2 : 0) + (m.isLive ? 0 : 2)), room = width - 40 - (n - 1) * key - 52
        // das Bild füllt den ganzen Schirm, deshalb kennt diese Ansicht den Platz für Uhrzeit und Kamera nicht
        let edge = upright && !pad ? UIApplication.shared.connectedScenes.compactMap { ($0 as? UIWindowScene)?.keyWindow?.safeAreaInsets }.first ?? .zero : .zero
        return VStack(spacing: 0) {
            top
            Spacer()
            HStack(spacing: pad ? 44 : max(4, min(30, room / max(1, n - 1)))) {
                if m.hasQueue { big("backward.end.fill", "Vorheriger", m.hasPrevious) { m.step(-1) } }
                if !m.isLive { big("gobackward.10", "10 Sekunden zurück", true) { m.skip(-10) } }
                Button { m.toggle(); arm() } label: {
                    Image(systemName: m.playing ? "pause.fill" : "play.fill").font(.system(size: pad ? 46 : 25)).frame(width: pad ? 64 : 52, height: pad ? 64 : 52).contentShape(.rect)
                }
                .accessibilityLabel(m.playing ? "Anhalten" : "Abspielen")
                if !m.isLive { big("goforward.30", "30 Sekunden vor", true) { m.skip(30) } }
                if m.hasQueue { big("forward.end.fill", "Nächster", m.hasNext) { m.step(1) } }
            }
            .opacity(m.loading ? 0.35 : pad ? 1 : 0.85).shadow(color: .black.opacity(pad ? 0 : 0.6), radius: 3)
            Spacer()
            // Infofeld wie auf dem Fernseher: Glas-Kachel am unteren Rand
            if pad {
                bottom.padding(.horizontal, 18).padding(.vertical, 12)
                    .background(LinearGradient(colors: theme.info, startPoint: .topLeading, endPoint: .bottomTrailing), in: .rect(cornerRadius: 16))
                    .overlay(RoundedRectangle(cornerRadius: 16).strokeBorder(theme.edgeSoft))
            } else { slim.padding(.horizontal, 10).shadow(color: .black.opacity(0.7), radius: 3) }
        }
        .padding(.horizontal, pad ? 16 : 8).padding(.vertical, pad ? 14 : 4)
        .padding(.top, max(0, edge.top - 16)).padding(.bottom, max(0, edge.bottom - 16))
        .safeAreaPadding(.all)
        .background {
            LinearGradient(stops: [.init(color: .black.opacity(pad ? 0.7 : 0.4), location: 0), .init(color: .clear, location: pad ? 0.35 : 0.25),
                                   .init(color: .clear, location: pad ? 0.7 : 0.75), .init(color: .black.opacity(pad ? 0.35 : 0.45), location: 1)],
                           startPoint: .top, endPoint: .bottom).allowsHitTesting(false)
        }
        .transition(.opacity)
    }

    private var key: CGFloat { pad ? 48 : 44 }
    private func big(_ s: String, _ label: String, _ on: Bool, _ f: @escaping () -> Void) -> some View {
        Button { f(); arm() } label: { Image(systemName: s).font(.system(size: pad ? 28 : 16)).frame(width: key, height: key).contentShape(.rect) }
            .disabled(!on).opacity(on ? 1 : 0.3).accessibilityLabel(label)
    }

    private var top: some View {
        HStack(spacing: pad ? 18 : 2) {
            Button { leave() } label: { Image(systemName: "chevron.down").font(pad ? .title2.bold() : .system(size: 14, weight: .semibold)).frame(width: pad ? 44 : 40, height: pad ? 44 : 40).contentShape(.rect) }.accessibilityLabel("Schließen")
            Text(m.item.displayName).font(pad ? .headline : .system(size: 13, weight: .medium)).lineLimit(1).opacity(pad ? 1 : 0.85)
            Spacer()
            if !m.isFile {
                Button { store.toggleFavorite(m.item) } label: { Image(systemName: store.isFavorite(m.item) ? "star.fill" : "star").font(pad ? .title3 : .system(size: 14)).frame(width: pad ? 44 : 40, height: pad ? 44 : 40).contentShape(.rect) }
                    .accessibilityLabel("Favorit")
            }
            Menu {
                if m.isLive, board.canRecord {
                    ForEach(board.recorders, id: \.self) { t in
                        Menu("Auf „\(t.name)“ aufnehmen", systemImage: "record.circle") {
                            if let n = m.epg.first(where: \.isNow) { Button("„\(n.title)“ \(n.timeText)") { ordering = (t, n) } }
                            ForEach([30, 60, 120, 180], id: \.self) { min in
                                Button("Ab jetzt " + (min == 30 ? "30 Minuten" : min == 60 ? "1 Stunde" : "\(min / 60) Stunden")) { let d = Date(); ordering = (t, EpgEntry(title: "", text: "", start: d, end: d.addingTimeInterval(Double(min) * 60))) }
                            }
                        }
                    }
                }
                if m.audio.count > 1 {
                    Picker("Tonspur", selection: Binding(get: { m.audioID }, set: { id in m.audio.first { $0.id == id }.map(m.setAudio) })) {
                        ForEach(m.audio) { Text($0.name).tag($0.id) }
                    }.pickerStyle(.menu)
                }
                if !m.subtitles.isEmpty {
                    Picker("Untertitel", selection: Binding(get: { m.subtitleID }, set: { m.setSubtitle($0) })) {
                        Text("Aus").tag(Int32(-1))
                        ForEach(m.subtitles) { Text($0.name).tag($0.id) }
                    }.pickerStyle(.menu)
                }
                Picker("Bildformat", selection: $m.fit) { ForEach(PlayerModel.Fit.allCases, id: \.self) { Text($0.rawValue) } }.pickerStyle(.menu)
                if !m.isLive {
                    Picker("Tempo", selection: $m.rate) {
                        ForEach([Float(0.75), 1, 1.25, 1.5, 2], id: \.self) { Text("\($0.formatted())×").tag($0) }
                    }.pickerStyle(.menu)
                }
            } label: { Image(systemName: "ellipsis.circle").font(pad ? .title3 : .system(size: 14)).frame(width: pad ? 44 : 40, height: pad ? 44 : 40).contentShape(.rect) }
                .accessibilityLabel("Optionen")
        }
    }

    /// iPhone: ohne Kasten, nur eine dünne Linie mit den Zeiten bzw. die laufende Sendung
    @ViewBuilder private var slim: some View {
        if m.isLive {
            if let now = m.epg.first(where: \.isNow) {
                VStack(alignment: .leading, spacing: 5) {
                    HStack { Text(now.title).font(.system(size: 13, weight: .medium)).lineLimit(1); Spacer(); Text(now.timeText).monospacedDigit().fixedSize() }
                    GeometryReader { g in ZStack(alignment: .leading) { Capsule().fill(.white.opacity(0.25)); Capsule().fill(Look.accent).frame(width: g.size.width * now.progress) } }.frame(height: 2)
                    if let n = m.epg.first(where: { $0.start >= now.end }) { Text("Danach \(n.start.clock): \(n.title)").opacity(0.75).lineLimit(1) }
                }.font(.system(size: 11)).padding(.bottom, 6)
            }
        } else {
            HStack(spacing: 10) {
                Text(clock(drag ?? m.position))
                SeekLine(value: drag ?? m.position, total: m.duration, change: { drag = $0 }, done: { if let d = drag { m.seek(to: d); drag = nil; arm() } })
                Text(m.duration > 0 ? "−" + clock(m.duration - (drag ?? m.position)) : "")
            }.font(.system(size: 11)).monospacedDigit()
        }
    }

    @ViewBuilder private var bottom: some View {
        if m.isLive {
            VStack(alignment: .leading, spacing: 6) {
                if let now = m.epg.first(where: \.isNow) {
                    Text(m.item.displayName).font(.subheadline).foregroundStyle(theme.selText)
                    HStack { Text(now.title).font(.title3.bold()).lineLimit(1); Spacer(); Text(now.timeText).font(.body).monospacedDigit().fixedSize() }
                    ProgressView(value: now.progress).tint(Look.accent)
                    if let n = m.epg.first(where: { $0.start >= now.end }) {
                        Text("Danach \(n.start.clock): \(n.title)").font(.subheadline).foregroundStyle(.white.opacity(0.75)).lineLimit(1)
                    }
                } else {
                    Label("Live", systemImage: "dot.radiowaves.left.and.right").font(.headline)
                }
            }
        } else {
            VStack(spacing: 4) {
                Slider(value: Binding(get: { drag ?? m.position }, set: { drag = $0 }), in: 0...max(1, m.duration)) { editing in
                    if !editing, let d = drag { m.seek(to: d); drag = nil; arm() }
                }
                .tint(Look.accent).disabled(m.duration <= 0).accessibilityLabel("Position")
                HStack {
                    Text(clock(drag ?? m.position)); Spacer()
                    Text(m.duration > 0 ? "−" + clock(m.duration - (drag ?? m.position)) : "")
                }
                .font(.caption).monospacedDigit()
            }
        }
    }
}

/// dünne Zeitlinie mit kleinem Punkt; greifen lässt sie sich in ganzer Fingerbreite
private struct SeekLine: View {
    let value, total: Double
    let change: (Double) -> Void
    let done: () -> Void
    var body: some View {
        GeometryReader { g in
            let w = max(1, g.size.width), x = total > 0 ? w * min(1, max(0, value / total)) : 0
            ZStack(alignment: .leading) {
                Capsule().fill(.white.opacity(0.25)).frame(height: 2)
                Capsule().fill(Look.accent).frame(width: x, height: 2)
                Circle().fill(.white).frame(width: 9, height: 9).offset(x: x - 4.5)
            }
            .frame(height: g.size.height).contentShape(.rect)
            .gesture(DragGesture(minimumDistance: 0).onChanged { if total > 0 { change(min(1, max(0, $0.location.x / w)) * total) } }.onEnded { _ in done() })
        }
        .frame(height: 34)
        .accessibilityElement().accessibilityLabel("Position").accessibilityValue(clock(value))
        .accessibilityAdjustableAction { change(min(total, max(0, value + ($0 == .increment ? 30 : -30)))); done() }
    }
}

func clock(_ s: Double) -> String {
    let t = max(0, Int(s))
    return t >= 3600 ? String(format: "%d:%02d:%02d", t / 3600, t / 60 % 60, t % 60) : String(format: "%d:%02d", t / 60, t % 60)
}
