import AVFoundation
import SwiftUI
@preconcurrency import VLCKitSPM

struct PlayRequest: Identifiable {
    let id = UUID()
    let queue: [StreamItem]
    let index: Int
    var fromStart = false
}

struct Track: Identifiable, Hashable { let id: Int32; let name: String }

@MainActor
final class PlayerModel: ObservableObject {
    enum Fit: String, CaseIterable { case normal = "Original", fill = "Bildschirm füllen", wide = "16:9", old = "4:3" }

    let surface = UIView()
    @Published private(set) var item: StreamItem
    @Published private(set) var playing = false
    @Published private(set) var loading = true
    @Published private(set) var position: Double = 0
    @Published private(set) var duration: Double = 0
    @Published private(set) var problem: String?
    @Published private(set) var notice: String?
    @Published private(set) var epg: [EpgEntry] = []
    @Published private(set) var audio: [Track] = []
    @Published private(set) var subtitles: [Track] = []
    @Published private(set) var audioID: Int32 = -1
    @Published private(set) var subtitleID: Int32 = -1
    @Published var fit: Fit = .normal { didSet { applyFit() } }
    @Published var rate: Float = 1 { didSet { player?.rate = rate } }
    /// Aufnahme eines anderen Geräts beginnt bald über denselben Zugang
    @Published var recordingSoon: RecShare.Entry?
    /// Player soll geschlossen werden (Film zu Ende, Aufnahme beginnt)
    @Published private(set) var finished = false

    private let queue: [StreamItem]
    private var index: Int
    private var fromStart: Bool
    private var player: VLCMediaPlayer?
    private var ticker: Task<Void, Never>?
    private var starter: Task<Void, Never>?
    private var watcher: Task<Void, Never>?
    private var generation = 0

    private var started = Date()
    private var gotPicture = false
    private var lastPosition: Int32 = -1
    private var lastPictures: Int32 = 0
    private var lastMove = Date()
    private var attempts = 0
    private var quickCuts = 0
    private var pausedAt: Date?
    private var savedAt = Date.distantPast
    private var trackCheck = 0
    private var ignored: Set<String> = []

    /// Der Zugang erlaubt nur eine Verbindung: So lange ist die letzte eigene her.
    static private(set) var lastClosed = Date.distantPast

    var isLive: Bool { item.kind == .live && !isFile }
    var isFile: Bool { item.url.hasPrefix("file:") }
    var hasQueue: Bool { queue.count > 1 }
    var hasPrevious: Bool { queue.count > 1 && (isLive || index > 0) }
    var hasNext: Bool { queue.count > 1 && (isLive || index < queue.count - 1) }

    init(_ r: PlayRequest) {
        queue = r.queue; index = r.index; fromStart = r.fromStart; item = r.queue[r.index]
        surface.backgroundColor = .black
        surface.isUserInteractionEnabled = false
    }

    // MARK: Ablauf

    func open() {
        guard ticker == nil else { return }
        try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .moviePlayback)
        try? AVAudioSession.sharedInstance().setActive(true)
        UIApplication.shared.isIdleTimerDisabled = true
        if !isFile { Downloads.shared.hold() }
        Self.open += 1
        begin()
        ticker = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(for: .milliseconds(500))
                self?.tick()
            }
        }
        if !isFile { watchRecordings() }
    }

    func close() {
        guard ticker != nil else { return }
        remember(soon: true)
        ticker?.cancel(); ticker = nil
        watcher?.cancel(); starter?.cancel()
        generation += 1
        Self.open -= 1
        let old = take()
        Task {
            await Self.end(old)
            Downloads.shared.release()
            // Die Tonausgabe erst danach und abseits der Oberfläche abmelden: das kann dauern
            guard Self.open == 0 else { return }
            DispatchQueue.global(qos: .utility).async { try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation) }
        }
        UIApplication.shared.isIdleTimerDisabled = false
    }

    /// Hält den alten Player, bis er abseits der Oberfläche freigegeben ist
    private final class Old: @unchecked Sendable {
        var player: VLCMediaPlayer?
        init(_ p: VLCMediaPlayer) { player = p }
    }
    private func take() -> Old? {
        guard let p = player else { return nil }
        player = nil
        p.drawable = nil
        return Old(p)
    }

    /// `stop()` kehrt in VLCKit 3.6 sofort zurück; gewartet wird erst beim Freigeben des Players (dealloc → vlc_join).
    /// Geschah das auf dem Hauptthread, stand die App still – für immer, wenn VLC gerade die Bildfläche öffnete, denn dafür
    /// braucht es selbst den Hauptthread. Deshalb: die letzte Referenz immer im Hintergrund loslassen. Vorher zweimal durch
    /// die Hauptschlange, weil VLCKit dort nach der Zustandsmeldung noch einen Block mit dem Player ablegt.
    private static func end(_ old: Old?) async {
        guard let old else { return }
        await withCheckedContinuation { (k: CheckedContinuation<Void, Never>) in
            let once = Once(k)
            #if DEBUG
            if Demo.old { old.player?.stop(); DispatchQueue.main.async { old.player = nil; once.go() }; return }
            #endif
            DispatchQueue.global(qos: .userInitiated).async {
                old.player?.stop()
                DispatchQueue.main.async { DispatchQueue.main.async { DispatchQueue.global(qos: .userInitiated).async {
                    autoreleasepool { old.player = nil }
                    once.go()
                } } }
            }
            // hängt der Anbieter, nicht ewig auf das Ende warten
            DispatchQueue.global().asyncAfter(deadline: .now() + 4) { once.go() }
        }
        lastClosed = Date()
    }
    private final class Once: @unchecked Sendable {
        private let lock = NSLock()
        private var k: CheckedContinuation<Void, Never>?
        init(_ c: CheckedContinuation<Void, Never>) { k = c }
        func go() { lock.lock(); let c = k; k = nil; lock.unlock(); c?.resume() }
    }
    private static var open = 0

    private func begin() {
        item = queue[index]
        attempts = 0; quickCuts = 0; problem = nil; notice = nil; epg = []; audio = []; subtitles = []
        position = 0; duration = 0; rate = 1; pausedAt = nil
        var at = 0.0
        if !isLive, !fromStart, let e = Store.shared.progress(item) { at = Double(e.pos) / 1000; duration = Double(e.dur) / 1000 }
        fromStart = false
        if !isFile { Store.shared.addRecent(item) }
        position = at
        connect(at: at)
        if isLive {
            let i = item
            Task {
                let e = await EpgLoader.shared.load(i, limit: 4)
                if i.id == item.id { epg = e }
            }
        }
    }

    private func connect(at: Double, after delay: Double = 0) {
        generation += 1
        let g = generation
        let old = take()
        loading = true; gotPicture = false; lastPosition = -1; lastPictures = 0; trackCheck = 0
        guard let url = isFile ? URL(string: item.url) : Store.shared.source?.streamURL(item) else {
            problem = "Keine Adresse für diesen Eintrag"; loading = false; return
        }
        started = Date(); lastMove = Date()
        starter?.cancel()
        starter = Task {
            await Self.end(old)
            // Der Anbieter braucht einen Augenblick, bis er die vorige Verbindung als beendet zählt
            let gap = isFile || isLive ? 0 : max(0, 1.5 - Date().timeIntervalSince(Self.lastClosed))
            if delay + gap > 0 { try? await Task.sleep(for: .seconds(delay + gap)) }
            guard !Task.isCancelled, g == generation else { return }
            let p = VLCMediaPlayer()
            let m = VLCMedia(url: url)
            m.addOption(":http-user-agent=\(Http.agent)")
            m.addOption(":network-caching=\(isLive ? 2500 + 1000 * UserDefaults.standard.integer(forKey: "live_reserve") : 3000)")
            m.addOption(":http-reconnect")
            m.addOption(":audio-language=\(UserDefaults.standard.string(forKey: "audio_lang") ?? "de,deu,ger")")
            m.addOption(":sub-track=-1")
            if at > 1 { m.addOption(":start-time=\(Int(at))") }
            p.media = m
            p.drawable = surface
            player = p
            started = Date(); lastMove = Date()
            p.play()
            playing = true
            applyFit()
        }
    }

    // MARK: Überwachung

    private func tick() {
        guard let p = player, problem == nil else { return }
        let state = p.state
        let ms = p.time.intValue
        let pics = p.media?.statistics.displayedPictures ?? 0
        if ms != lastPosition || pics != lastPictures {
            if ms > 0 || pics > 0 { gotPicture = true }
            lastPosition = ms; lastPictures = pics; lastMove = Date()
            if gotPicture { loading = false; notice = nil }
        }
        if gotPicture, !isLive {
            position = Double(ms) / 1000
            let l = Double(p.media?.length.intValue ?? 0) / 1000
            if l > 0 { duration = l }
        }
        if gotPicture, Date().timeIntervalSince(started) > 30 { attempts = 0; quickCuts = 0 }
        playing = pausedAt == nil
        if gotPicture { readTracks(p) }
        if Date().timeIntervalSince(savedAt) > 10, playing { remember(soon: false) }
        guard pausedAt == nil else { return }

        let still = Date().timeIntervalSince(lastMove)
        if still > 1.5, gotPicture { loading = true }
        let over = state == .ended || state == .error || (state == .stopped && Date().timeIntervalSince(started) > 3)
        if over, !isLive, gotPicture, state == .ended, duration <= 0 || position >= duration - max(20, duration * 0.02) {
            ended()
        } else if over || still > (gotPicture ? (isLive ? 10 : 25) : 25) {
            lost()
        }
    }

    private func ended() {
        Store.shared.setProgress(item, pos: 0, dur: 0, soon: true)
        Store.shared.setWatched(item, true)
        if item.kind == .series, hasNext { step(1) } else { finished = true }
    }

    /// Verbindung verloren: Live verbindet neu, Filme setzen an der gleichen Stelle fort.
    private func lost() {
        attempts += 1
        if isFile { fail("Diese Datei lässt sich nicht abspielen."); return }
        if isLive {
            if Date().timeIntervalSince(started) < 8, gotPicture { quickCuts += 1 }
            if quickCuts >= 4 { fail("Die Verbindung wird immer wieder getrennt. Wahrscheinlich nutzt gerade ein anderes Gerät denselben Zugang."); return }
            if !gotPicture, attempts >= 6 { fail("Von diesem Sender kommt gerade nichts."); return }
            notice = "Verbindung wird neu aufgebaut …"
            connect(at: 0, after: [0.5, 1.5, 2, 3, 5][min(attempts - 1, 4)])
        } else {
            if attempts > 4 {
                fail(gotPicture || position > 0 ? "Die Verbindung zum Anbieter ist abgerissen." : "Der Anbieter liefert hier kein abspielbares Video.")
                return
            }
            notice = "Verbindung wird neu aufgebaut …"
            connect(at: position, after: [1, 3, 6, 10][attempts - 1])
        }
    }

    private func fail(_ t: String) {
        problem = t; loading = false; notice = nil
        generation += 1
        let old = take()
        Task { await Self.end(old) }
    }

    func retry() {
        problem = nil; attempts = 0; quickCuts = 0
        connect(at: isLive ? 0 : position)
    }

    // MARK: Bedienung

    func toggle() {
        if problem != nil { retry(); return }
        guard let p = player else { return }
        if let since = pausedAt {
            pausedAt = nil
            lastMove = Date()
            // Live: Nach längerer Pause hat der Anbieter getrennt – gleich neu verbinden
            if isLive, Date().timeIntervalSince(since) > 8 { connect(at: 0) } else { p.play() }
        } else {
            pausedAt = Date(); p.pause(); remember(soon: true)
        }
        playing = pausedAt == nil
    }

    func seek(to s: Double) {
        guard !isLive, let p = player else { return }
        let t = max(0, duration > 0 ? min(s, duration - 3) : s)
        position = t; lastMove = Date(); loading = true
        p.time = VLCTime(int: Int32(t * 1000))
    }
    func skip(_ s: Double) { seek(to: position + s) }

    func step(_ n: Int) {
        guard queue.count > 1 else { return }
        remember(soon: true)
        let next = index + n
        if isLive { index = (next + queue.count) % queue.count }
        else if queue.indices.contains(next) { index = next }
        else { return }
        begin()
    }

    /// App im Hintergrund: Verbindung freigeben, damit andere Geräte schauen können
    func background() {
        remember(soon: true)
        guard isLive else {
            if pausedAt == nil, player != nil { pausedAt = Date(); player?.pause(); playing = false }
            return
        }
        generation += 1
        starter?.cancel()
        let old = take()
        Task { await Self.end(old) }
    }
    func foreground() {
        if isLive, player == nil, problem == nil, ticker != nil { pausedAt = nil; connect(at: 0) }
    }

    private func remember(soon: Bool) {
        guard !isLive, gotPicture, position > 15 else { return }
        savedAt = Date()
        let done = duration > 0 && position > duration * 0.95
        if done { Store.shared.setWatched(item, true) }
        Store.shared.setProgress(item, pos: done ? 0 : Int64(position * 1000), dur: Int64(duration * 1000), soon: soon)
    }

    // MARK: Spuren und Bildformat

    private func readTracks(_ p: VLCMediaPlayer) {
        trackCheck += 1
        guard trackCheck % 4 == 1 else { return }
        func list(_ n: [Any], _ i: [Any]) -> [Track] {
            zip(n, i).compactMap { a, b in
                guard let name = a as? String, let id = (b as? NSNumber)?.int32Value, id >= 0 else { return nil }
                return Track(id: id, name: name)
            }
        }
        let a = list(p.audioTrackNames, p.audioTrackIndexes), s = list(p.videoSubTitlesNames, p.videoSubTitlesIndexes)
        if a != audio { audio = a }
        if s != subtitles { subtitles = s }
        if audioID != p.currentAudioTrackIndex { audioID = p.currentAudioTrackIndex }
        if subtitleID != p.currentVideoSubTitleIndex { subtitleID = p.currentVideoSubTitleIndex }
    }
    func setAudio(_ t: Track) { player?.currentAudioTrackIndex = t.id; audioID = t.id }
    func setSubtitle(_ id: Int32) { player?.currentVideoSubTitleIndex = id; subtitleID = id }

    func applyFit() {
        guard let p = player else { return }
        let b = surface.bounds.size
        func set(_ s: String?, _ apply: (UnsafeMutablePointer<CChar>?) -> Void) {
            guard let s else { apply(nil); return }
            s.withCString { apply(UnsafeMutablePointer(mutating: $0)) }
        }
        set(fit == .wide ? "16:9" : fit == .old ? "4:3" : nil) { p.videoAspectRatio = $0 }
        set(fit == .fill && b.height > 0 ? "\(Int(b.width)):\(Int(b.height))" : nil) { p.videoCropGeometry = $0 }
    }

    // MARK: Aufnahmen anderer Geräte

    private func watchRecordings() {
        guard let p = Store.shared.active, let acct = RecShare.account(p) else { return }
        watcher = Task { [weak self] in
            while !Task.isCancelled {
                if await RecShare.shared.refresh(maxAge: 50), let e = await RecShare.shared.upcoming(acct, within: 300) {
                    guard let self else { return }
                    if !self.ignored.contains(e.key) {
                        if self.recordingSoon?.key != e.key { self.recordingSoon = e }
                        // Ohne Antwort hat die Aufnahme Vorrang: 20 s vorher aufhören
                        if e.start.timeIntervalSinceNow < 25 { self.finished = true; return }
                    }
                }
                let soon = self?.recordingSoon != nil
                try? await Task.sleep(for: .seconds(soon ? 5 : 60))
            }
        }
    }
    /// weiterschauen: Die Aufnahme wird ausgelassen bzw. der eigene Auftrag zurückgezogen
    func ignoreRecording() {
        guard let e = recordingSoon else { return }
        ignored.insert(e.key); recordingSoon = nil
        Task { if e.pending { await RecShare.shared.cancel(e) } else if await !RecShare.shared.answer(e, "skip") { RecBoard.shared.say("GitHub ist nicht erreichbar – „\(e.device)“ nimmt vielleicht trotzdem auf") } }
    }
}
