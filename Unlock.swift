// Unlocking the phone from the Mac.
//
// Android blacks out the lock screen's bouncer in every capture, so the mirror
// shows nothing to draw on. Instead you draw your pattern (or type your PIN)
// here, and Touch Remote's accessibility service draws it on the real bouncer.
//
// The credential is typed by you every time. It lives only in the pad's
// in-progress stroke or the PIN field until it goes out as a single
// "UNLOCK …" line, and is wiped right after. It is never stored, logged or
// echoed anywhere — keep it that way when touching this file.

import Cocoa

// MARK: - Lock state from the phone

/// Owns the phone's lock state and the replies to unlock attempts. All state
/// is main-thread only; `handle(line:)` is called from the socket queue and
/// hops over.
final class PhoneLock {
    static let shared = PhoneLock()

    /// What the phone last reported. False until it says otherwise.
    private(set) var locked = false

    /// The unlock pads currently on screen (standalone panel, mirror overlay).
    private let pads = NSHashTable<UnlockPadView>.weakObjects()

    func register(_ pad: UnlockPadView) { pads.add(pad) }
    func unregister(_ pad: UnlockPadView) { pads.remove(pad) }

    /// Status lines from the phone this class owns. False for anything else.
    /// None of these carry the credential: only state and a result word.
    func handle(line: String) -> Bool {
        if line.hasPrefix("LOCK ") {
            let v = line.dropFirst(5)
            guard v == "1" || v == "0" else { return true }
            DispatchQueue.main.async { self.setLocked(v == "1") }
            return true
        }
        if line.hasPrefix("UNLOCK ") {
            let result = String(line.dropFirst(7))
            DispatchQueue.main.async { self.deliver(result) }
            return true
        }
        if line.hasPrefix("PATPROBE ") {
            // Geometry only (where the pattern view sits) — useful when the
            // bouncer layout changes after an Android update.
            NSLog("[unlock] probe: %@", String(line.dropFirst(9)))
            return true
        }
        return false
    }

    /// Dry run on the phone: wake it, raise the bouncer, report what it found.
    func probe() { CommandServer.shared.send("PATPROBE") }

    /// Ask for the current state; the phone answers with LOCK 1 / LOCK 0.
    func query() { CommandServer.shared.send("LOCKQ") }

    /// The socket went away: whatever we knew about the lock is stale.
    func linkDropped() {
        DispatchQueue.main.async {
            // A try in flight can't be answered any more: free the pad now
            // rather than leaving it on "Unlocking…" until its timeout.
            self.pads.allObjects.forEach { $0.linkLost() }
            guard self.locked else { return }
            self.locked = false
            Mirror.shared.setLockOverlay(false)
        }
    }

    private func setLocked(_ on: Bool) {
        let changed = on != locked
        locked = on
        // A pad that just succeeded counts too: the phone sends "UNLOCK ok"
        // before its LOCK 0, and by then the pad is no longer pending.
        let wasPending = pads.allObjects.contains { $0.pending || $0.succeeded }
        pads.allObjects.forEach { $0.lockChanged(on) }
        guard changed else { return }
        if on {
            Mirror.shared.setLockOverlay(true)
        } else {
            // Leave "Unlocked" on screen for a beat if this answers a try.
            let delay: TimeInterval = wasPending ? 0.6 : 0
            DispatchQueue.main.asyncAfter(deadline: .now() + delay) {
                if !self.locked { Mirror.shared.setLockOverlay(false) }
            }
        }
    }

    private func deliver(_ result: String) {
        pads.allObjects.forEach { $0.showResult(result) }
        if result == "ok" || result == "ok already" {
            // The phone's own LOCK 0 normally follows; don't depend on it.
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.6) {
                if self.locked { self.setLocked(false) }
            }
        }
    }
}

// MARK: - The 3×3 pad

/// Draw a pattern the way you would on the phone: press, drag through the
/// dots, let go. Reports the dots (1…9, row-major) once on mouse-up and
/// forgets them straight away.
final class PatternPadView: NSView {
    /// Called on mouse-up with at least one dot. The array is the only copy.
    var onPattern: (([Int]) -> Void)?
    var enabled = true { didSet { needsDisplay = true } }
    var tint: NSColor = .white { didSet { needsDisplay = true } }

    private var chosen: [Int] = []            // 0…8 while the stroke is live
    private var cursor: CGPoint?

    override var isFlipped: Bool { true }     // row 0 at the top, like the phone
    override func acceptsFirstMouse(for event: NSEvent?) -> Bool { true }

    private var side: CGFloat { min(bounds.width, bounds.height) }
    private var spacing: CGFloat { side / 3 }
    private var origin: CGPoint {
        CGPoint(x: bounds.midX - side / 2, y: bounds.midY - side / 2)
    }

    private func center(_ i: Int) -> CGPoint {
        let o = origin, s = spacing
        return CGPoint(x: o.x + (CGFloat(i % 3) + 0.5) * s,
                       y: o.y + (CGFloat(i / 3) + 0.5) * s)
    }

    private func dot(near p: CGPoint) -> Int? {
        let r = spacing * 0.33
        for i in 0..<9 where !chosen.contains(i) {
            let c = center(i)
            if hypot(p.x - c.x, p.y - c.y) <= r { return i }
        }
        return nil
    }

    /// Like Android: jumping straight over an unvisited dot picks it up too.
    private func join(_ i: Int) {
        if let last = chosen.last {
            let r1 = last / 3, c1 = last % 3, r2 = i / 3, c2 = i % 3
            if (r1 + r2) % 2 == 0, (c1 + c2) % 2 == 0 {
                let mid = ((r1 + r2) / 2) * 3 + (c1 + c2) / 2
                if mid != last, mid != i, !chosen.contains(mid) { chosen.append(mid) }
            }
        }
        chosen.append(i)
    }

    private func track(_ event: NSEvent) {
        let p = convert(event.locationInWindow, from: nil)
        // Drag events are coalesced, so a fast stroke can jump clean past a
        // dot between two samples. Walk the segment from the last sample so
        // every dot the cursor actually swept over is picked up, in order.
        let from = cursor ?? p
        let dist = hypot(p.x - from.x, p.y - from.y)
        let steps = max(1, Int((dist / max(spacing * 0.1, 1)).rounded(.up)))
        for k in 1...steps {
            let t = CGFloat(k) / CGFloat(steps)
            let q = CGPoint(x: from.x + (p.x - from.x) * t, y: from.y + (p.y - from.y) * t)
            if let i = dot(near: q) { join(i) }
        }
        cursor = p
        needsDisplay = true
    }

    override func mouseDown(with event: NSEvent) {
        guard enabled else { return }
        chosen.removeAll()
        cursor = nil                          // a new stroke sweeps from here, not the last one
        track(event)
    }

    override func mouseDragged(with event: NSEvent) {
        guard enabled, cursor != nil else { return }
        track(event)
    }

    override func mouseUp(with event: NSEvent) {
        guard cursor != nil else { return }
        let dots = chosen.map { $0 + 1 }
        clear()
        if !dots.isEmpty { onPattern?(dots) }
    }

    /// Wipe the stroke — nothing of it stays on screen or in memory here.
    func clear() {
        chosen.removeAll()
        cursor = nil
        needsDisplay = true
    }

    override func draw(_ dirtyRect: NSRect) {
        let bg = NSBezierPath(roundedRect: bounds, xRadius: 18, yRadius: 18)
        NSColor(white: 0.11, alpha: 0.96).setFill()
        bg.fill()

        let s = spacing
        let ink = enabled ? tint : tint.withAlphaComponent(0.35)

        if !chosen.isEmpty {
            let path = NSBezierPath()
            path.lineWidth = max(3, s * 0.05)
            path.lineCapStyle = .round
            path.lineJoinStyle = .round
            path.move(to: center(chosen[0]))
            for i in chosen.dropFirst() { path.line(to: center(i)) }
            if let c = cursor { path.line(to: c) }
            ink.withAlphaComponent(0.55).setStroke()
            path.stroke()
        }

        for i in 0..<9 {
            let c = center(i)
            let on = chosen.contains(i)
            let r = on ? s * 0.11 : s * 0.06
            let dot = NSBezierPath(ovalIn: CGRect(x: c.x - r, y: c.y - r, width: 2 * r, height: 2 * r))
            (on ? ink : ink.withAlphaComponent(0.6)).setFill()
            dot.fill()
            if on {
                let rr = s * 0.2
                let ring = NSBezierPath(ovalIn: CGRect(x: c.x - rr, y: c.y - rr, width: 2 * rr, height: 2 * rr))
                ink.withAlphaComponent(0.18).setFill()
                ring.fill()
            }
        }
    }
}

// MARK: - Pad + status + PIN fallback

/// Everything needed to unlock: the pattern pad, a status line, and a PIN
/// field for when the lock isn't a pattern. Used by the standalone panel and
/// by the mirror overlay.
final class UnlockPadView: NSView, NSTextFieldDelegate {
    /// Esc in the standalone panel. Nil in the mirror overlay.
    var onEscape: (() -> Void)?
    /// After a confirmed unlock.
    var onUnlocked: (() -> Void)?

    private(set) var pending = false
    private(set) var succeeded = false
    private var timeout: DispatchWorkItem?

    private let title = NSTextField(labelWithString: "Draw your pattern")
    private let status = NSTextField(labelWithString: "")
    let pad = PatternPadView()
    private let pinField = NSSecureTextField()
    private let pinButton = NSButton(title: "Unlock", target: nil, action: nil)
    private let modeButton = NSButton(title: "Use PIN instead", target: nil, action: nil)
    private var usingPIN = false

    override init(frame: NSRect) {
        super.init(frame: frame)

        title.font = .systemFont(ofSize: 15, weight: .semibold)
        title.textColor = .white
        title.alignment = .center

        status.font = .systemFont(ofSize: 12)
        status.textColor = NSColor(white: 0.8, alpha: 1)
        status.alignment = .center
        status.maximumNumberOfLines = 3
        status.lineBreakMode = .byWordWrapping
        status.cell?.wraps = true

        pad.wantsLayer = true
        pad.onPattern = { [weak self] dots in self?.sendPattern(dots) }

        pinField.placeholderString = "PIN"
        pinField.alignment = .center
        pinField.font = .monospacedDigitSystemFont(ofSize: 18, weight: .regular)
        pinField.delegate = self
        pinField.isHidden = true

        pinButton.target = self
        pinButton.action = #selector(sendPIN)
        pinButton.bezelStyle = .rounded
        pinButton.isHidden = true

        modeButton.target = self
        modeButton.action = #selector(toggleMode)
        modeButton.isBordered = false
        modeButton.contentTintColor = NSColor(white: 0.75, alpha: 1)
        modeButton.attributedTitle = NSAttributedString(
            string: modeButton.title,
            attributes: [.foregroundColor: NSColor(white: 0.75, alpha: 1),
                         .font: NSFont.systemFont(ofSize: 12)])

        [title, status, pad, pinField, pinButton, modeButton].forEach(addSubview)
        layoutParts()
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    override var acceptsFirstResponder: Bool { true }
    override var isFlipped: Bool { true }

    override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        if window != nil { PhoneLock.shared.register(self) }
        else { PhoneLock.shared.unregister(self); reset() }
    }

    override func setFrameSize(_ newSize: NSSize) {
        super.setFrameSize(newSize)
        layoutParts()
    }

    /// Stacked top to bottom, centred, sized to whatever the host gives us.
    private func layoutParts() {
        let w = bounds.width, h = bounds.height
        guard w > 0, h > 0 else { return }
        let padSide = max(120, min(w - 32, h - 130, 300))
        let total = 28 + 56 + padSide + 10 + 22
        var y = max(8, (h - total) / 2)
        title.frame = CGRect(x: 8, y: y, width: w - 16, height: 22); y += 28
        status.frame = CGRect(x: 12, y: y, width: w - 24, height: 48); y += 56
        let x = (w - padSide) / 2
        pad.frame = CGRect(x: x, y: y, width: padSide, height: padSide)
        // The PIN row takes the pad's place when it's showing.
        let fieldW = min(padSide, 220)
        pinField.frame = CGRect(x: (w - fieldW) / 2, y: y + padSide / 2 - 40, width: fieldW, height: 30)
        pinButton.frame = CGRect(x: (w - 100) / 2, y: y + padSide / 2 + 2, width: 100, height: 30)
        y += padSide + 10
        modeButton.frame = CGRect(x: (w - 180) / 2, y: y, width: 180, height: 22)
    }

    // MARK: Sending

    private func sendPattern(_ dots: [Int]) {
        guard !pending else { say("Still working on the last try…"); return }
        guard dots.count >= 4 else { say("Connect at least 4 dots", color: .systemOrange); return }
        guard CommandServer.shared.hasClient else { say("Phone isn't connected", color: .systemOrange); return }
        CommandServer.shared.send("UNLOCK PAT " + dots.map(String.init).joined(separator: "-"))
        began()
    }

    @objc private func sendPIN() {
        // Read and wipe in one go, so the field never holds it after a try.
        let digits = pinField.stringValue
        pinField.stringValue = ""
        guard !pending else { say("Still working on the last try…"); return }
        guard digits.count >= 4, digits.count <= 16, digits.allSatisfy({ $0.isASCII && $0.isNumber }) else {
            say("Enter your 4–16 digit PIN", color: .systemOrange); return
        }
        guard CommandServer.shared.hasClient else { say("Phone isn't connected", color: .systemOrange); return }
        CommandServer.shared.send("UNLOCK PIN " + digits)
        began()
    }

    private func began() {
        pending = true
        succeeded = false
        pad.enabled = false
        pad.tint = .white
        pinButton.isEnabled = false
        say("Unlocking…")
        timeout?.cancel()
        let t = DispatchWorkItem { [weak self] in
            guard let self, self.pending else { return }
            self.finish()
            self.say("No answer from the phone — try again", color: .systemOrange)
        }
        timeout = t
        // The phone's whole attempt tops out around 11 s.
        DispatchQueue.main.asyncAfter(deadline: .now() + 16, execute: t)
    }

    private func finish() {
        pending = false
        timeout?.cancel(); timeout = nil
        pad.enabled = true
        pinButton.isEnabled = true
    }

    @objc private func toggleMode() {
        usingPIN.toggle()
        pad.clear()
        pinField.stringValue = ""
        pad.isHidden = usingPIN
        pinField.isHidden = !usingPIN
        pinButton.isHidden = !usingPIN
        title.stringValue = usingPIN ? "Enter your PIN" : "Draw your pattern"
        let label = usingPIN ? "Use pattern instead" : "Use PIN instead"
        modeButton.attributedTitle = NSAttributedString(
            string: label,
            attributes: [.foregroundColor: NSColor(white: 0.75, alpha: 1),
                         .font: NSFont.systemFont(ofSize: 12)])
        window?.makeFirstResponder(focusTarget)
        if !pending { say("") }
    }

    /// Where typing should go: the PIN field in PIN mode, else this view (for Esc).
    var focusTarget: NSView { usingPIN ? pinField : self }

    /// Back to a clean slate: no stroke, empty field, nothing in flight.
    func reset() {
        finish()
        succeeded = false
        pad.clear()
        pad.tint = .white
        pinField.stringValue = ""
        say("")
    }

    // MARK: From the phone

    private static let alreadyText = "Phone is already unlocked"

    func lockChanged(_ on: Bool) {
        if on {
            // LOCK 1 repeats (LOCKQ replies, every reconnect): only take back
            // the "already unlocked" note, never an error or hint on screen.
            if !pending && !succeeded && status.stringValue == Self.alreadyText { say("") }
            return
        }
        if pending || succeeded {
            unlockedNow()
        } else {
            say(Self.alreadyText, color: .systemGreen)
        }
    }

    /// The socket dropped: a try in flight will never get its answer.
    func linkLost() {
        guard pending else { return }
        finish()
        say("Phone isn't connected", color: .systemOrange)
    }

    func showResult(_ result: String) {
        switch result {
        case "ok", "ok already":
            unlockedNow()
        case "fail wrong":
            finish()
            say(usingPIN ? "Wrong PIN — try again" : "Wrong pattern — try again", color: .systemRed)
            shake()
        case "fail no-touch":
            finish()
            say("Turn on Touch control on the phone: Settings \u{2192} Accessibility \u{2192} Touch Remote",
                color: .systemOrange)
        case "fail no-bouncer", "fail no-view":
            finish()
            say("Couldn't bring up the lock screen — press the phone's power button once and try again",
                color: .systemOrange)
        case "fail busy":
            say("Still working on the last try…")
        case "fail bad-request":
            finish()
            say("The phone didn't understand that — try again", color: .systemOrange)
        default:
            finish()
            say("Couldn't unlock — try again", color: .systemOrange)
        }
    }

    private func unlockedNow() {
        let first = !succeeded
        finish()
        succeeded = true
        pad.tint = .systemGreen
        say("Unlocked", color: .systemGreen)
        guard first else { return }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.6) { [weak self] in
            self?.onUnlocked?()
        }
    }

    func showNotConnected() { say("Phone isn't connected", color: .systemOrange) }

    private func say(_ text: String, color: NSColor = NSColor(white: 0.8, alpha: 1)) {
        status.stringValue = text
        status.textColor = color
    }

    private func shake() {
        let target: NSView = usingPIN ? pinField : pad
        target.wantsLayer = true
        let a = CAKeyframeAnimation(keyPath: "transform.translation.x")
        a.values = [0, -14, 14, -10, 10, -5, 5, 0]
        a.duration = 0.4
        target.layer?.add(a, forKey: "shake")
    }

    // MARK: Keys

    override func keyDown(with event: NSEvent) {
        if event.keyCode == 53 { onEscape?(); return }     // esc
        // Anything else is swallowed: in the mirror it must not reach the phone.
    }

    override func cancelOperation(_ sender: Any?) { onEscape?() }

    /// Digits only, at most 16 — the field refuses anything else as you type.
    func controlTextDidChange(_ obj: Notification) {
        let s = pinField.stringValue
        let clean = String(s.filter { $0.isASCII && $0.isNumber }.prefix(16))
        if clean != s { pinField.stringValue = clean }
    }

    func control(_ control: NSControl, textView: NSTextView, doCommandBy sel: Selector) -> Bool {
        if sel == #selector(NSResponder.insertNewline(_:)) { sendPIN(); return true }
        if sel == #selector(NSResponder.cancelOperation(_:)) { onEscape?(); return true }
        return false
    }
}

// MARK: - Over the mirror

/// Sits on top of the mirror while the phone is locked, so clicks land on the
/// pad instead of becoming taps on a lock screen you can't see.
final class LockOverlayView: NSView {
    let unlock = UnlockPadView()

    override init(frame: NSRect) {
        super.init(frame: frame)
        wantsLayer = true
        layer?.backgroundColor = NSColor(white: 0, alpha: 0.78).cgColor
        layer?.zPosition = 10     // above the video layer
        unlock.autoresizingMask = [.width, .height]
        unlock.frame = bounds
        addSubview(unlock)
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    override func acceptsFirstMouse(for event: NSEvent?) -> Bool { true }
    override var acceptsFirstResponder: Bool { true }

    // Swallow everything that misses the pad: the default would pass it up to
    // MirrorView, which turns it into a touch on the phone.
    override func mouseDown(with event: NSEvent) {}
    override func mouseDragged(with event: NSEvent) {}
    override func mouseUp(with event: NSEvent) {}
    override func rightMouseDown(with event: NSEvent) {}
    override func scrollWheel(with event: NSEvent) {}
    override func keyDown(with event: NSEvent) {}
}

// MARK: - Standalone panel

private final class UnlockNSPanel: NSPanel {
    override var canBecomeKey: Bool { true }
    override func cancelOperation(_ sender: Any?) { close() }
}

/// "Unlock Phone…" from the menu bar: works with or without the mirror.
final class UnlockPanel: NSObject, NSWindowDelegate {
    static let shared = UnlockPanel()
    private var panel: NSPanel?

    func show() {
        if panel == nil {
            let p = UnlockNSPanel(contentRect: NSRect(x: 0, y: 0, width: 320, height: 430),
                                  styleMask: [.titled, .closable],
                                  backing: .buffered, defer: false)
            p.title = "Unlock Phone"
            p.isReleasedWhenClosed = false
            p.hidesOnDeactivate = false
            p.level = .floating
            p.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary]
            p.backgroundColor = NSColor(white: 0.07, alpha: 1)
            p.appearance = NSAppearance(named: .darkAqua)
            p.delegate = self
            let v = UnlockPadView(frame: p.contentView?.bounds ?? .zero)
            v.autoresizingMask = [.width, .height]
            v.onEscape = { [weak p] in p?.close() }
            v.onUnlocked = { [weak p] in p?.close() }
            p.contentView = v
            p.center()
            panel = p
        }
        guard let p = panel, let v = p.contentView as? UnlockPadView else { return }
        v.reset()
        NSApp.activate(ignoringOtherApps: true)
        p.makeKeyAndOrderFront(nil)
        p.makeFirstResponder(v.focusTarget)
        if CommandServer.shared.hasClient {
            PhoneLock.shared.query()
        } else {
            v.showNotConnected()
        }
    }

    func windowWillClose(_ notification: Notification) {
        (panel?.contentView as? UnlockPadView)?.reset()
    }
}
