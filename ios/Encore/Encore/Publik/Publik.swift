// SPDX-License-Identifier: GPL-3.0-or-later
// publik edition (publik/README.md): Sign in with publik and usage counting on the iPhone, ported from
// publik's phone module (https://publikhq.com/sdk/publik.rn.md) to Swift. At app start, before any
// screen of the app, PublikGate runs `await Publik.ensureSignedIn(ui)`. It
//   1. loads or provisions this phone's publik key (POST /api/v1/installs), kept in the Keychain;
//   2. shows Sign in with publik until GET /api/v1/wallet says "claimed" (no other way past it).
//      The sign-in runs inside the app (ui.signIn: a full-screen web view, PublikGate.swift); no browser opens;
//   3. starts usage counting: app_opened now, active_session every 30 minutes in the foreground (POST /api/v1/telemetry).
// The app calls no model (USES_AI = false), so there is never a plan screen.
import Foundation
import Security
import UIKit

enum Publik {
    static let APP_SLUG = "spotless"
    static let USES_AI = false
    static var APP_VERSION: String { (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? "0.0.0" }
    static let ORIGIN = ProcessInfo.processInfo.environment["PUBLIK_ORIGIN"] ?? "https://publikhq.com" // PUBLIK_ORIGIN: tests only
    static let OS = "ios"
    static let TELEMETRY_INTERVAL_SECONDS: TimeInterval = 1_800
    /// publik's app token (`pat_`, public by design: it only mints capped keys for this app), bundled from publik-app-token.txt.
    static let APP_TOKEN: String = {
        guard let url = Bundle.main.url(forResource: "publik-app-token", withExtension: "txt"),
              let s = try? String(contentsOf: url, encoding: .utf8) else { return "" }
        return s.trimmingCharacters(in: .whitespacesAndNewlines)
    }()

    static let UNREACHABLE = "publik is not reachable. Check your connection."
    static let SIGN_IN_NO_LINK = "publik did not send a sign-in link for this phone. Tap Sign in with publik to try again."

    struct Screen: Equatable {
        let id: String // "sign_in" | "unreachable"
        let title: String
        let body: String
        let note: String?
        let buttons: [(action: String, label: String)]
        static func == (a: Screen, b: Screen) -> Bool { a.id == b.id && a.body == b.body && a.note == b.note }
    }

    struct Wallet { let claimed: Bool; let claimUrl: String?; let embedUrl: String? }

    struct Stored: Codable { var key: String; var installId: String; var claimUrl: String?; var embedUrl: String?; var claimed: Bool }

    /// show(): draw the screen and return the button tapped. signIn(): publik's embed page full screen inside the app;
    /// "done" at /embed/done, "closed" when the person closes it.
    struct UI {
        let show: (Screen) async -> String
        let signIn: (String) async -> String
    }

    // ---------- the key, in the Keychain ----------
    private static let service = "publik"
    private static let INSTALL_KEY = "publik.install", TELEMETRY_ID_KEY = "publik.telemetry_install_id"

    static func keychainGet(_ account: String) -> String? {
        let q: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service,
                                kSecAttrAccount as String: account, kSecReturnData as String: true, kSecMatchLimit as String: kSecMatchLimitOne]
        var out: CFTypeRef?
        guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess, let d = out as? Data else { return nil }
        return String(data: d, encoding: .utf8)
    }
    @discardableResult static func keychainSet(_ account: String, _ value: String) -> Bool {
        keychainRemove(account)
        let q: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service,
                                kSecAttrAccount as String: account, kSecValueData as String: Data(value.utf8),
                                kSecAttrAccessible as String: kSecAttrAccessibleWhenUnlockedThisDeviceOnly]
        return SecItemAdd(q as CFDictionary, nil) == errSecSuccess
    }
    static func keychainRemove(_ account: String) {
        let q: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service, kSecAttrAccount as String: account]
        SecItemDelete(q as CFDictionary)
    }

    /// The stored key, or nil: a store that cannot be read is "no key" (the gate mints a new one), never a lockout.
    static func load() -> Stored? {
        if let env = ProcessInfo.processInfo.environment["PUBLIK_API_KEY"], env.hasPrefix("pk_") { // tests only
            return Stored(key: env, installId: "", claimUrl: nil, embedUrl: nil, claimed: true)
        }
        guard let s = keychainGet(INSTALL_KEY), let st = try? JSONDecoder().decode(Stored.self, from: Data(s.utf8)), st.key.hasPrefix("pk_") else { return nil }
        return st
    }
    @discardableResult static func save(_ s: Stored) -> Bool {
        guard let d = try? JSONEncoder().encode(s), let str = String(data: d, encoding: .utf8) else { return false }
        return keychainSet(INSTALL_KEY, str)
    }
    /// Sign out on this phone: forget the key and stop counting. The next start shows Sign in with publik again.
    static func signOut() { stopTelemetry(); keychainRemove(INSTALL_KEY) }

    // ---------- links ----------
    static func isSafePublikLink(_ u: Any?) -> Bool {
        guard let s = u as? String, let a = URL(string: s), let b = URL(string: ORIGIN) else { return false }
        return a.scheme == b.scheme && a.host == b.host && a.port == b.port
    }
    static func isEmbedClaimUrl(_ u: Any?) -> Bool {
        guard let s = u as? String else { return false }
        return s.hasPrefix("\(ORIGIN)/embed/claim/") && s.rangeOfCharacter(from: CharacterSet.whitespacesAndNewlines.union(CharacterSet(charactersIn: "\\"))) == nil
    }
    static func isEmbedDoneUrl(_ u: URL?) -> Bool { u?.absoluteString.hasPrefix("\(ORIGIN)/embed/done") ?? false }
    static func embedUrlFor(_ embed: String?, _ claim: String?) -> String? {
        let url = embed ?? claim?.replacingOccurrences(of: "/claim/", with: "/embed/claim/")
        return isEmbedClaimUrl(url) ? url : nil
    }

    // ---------- publik's requests ----------
    private static func request(_ path: String, method: String = "GET", key: String? = nil, body: [String: Any]? = nil, timeout: TimeInterval = 15) async -> (Int, [String: Any]?)? {
        guard let url = URL(string: "\(ORIGIN)\(path)") else { return nil }
        var r = URLRequest(url: url, timeoutInterval: timeout)
        r.httpMethod = method
        if let key { r.setValue("Bearer \(key)", forHTTPHeaderField: "authorization") }
        if let body { r.setValue("application/json", forHTTPHeaderField: "content-type"); r.httpBody = try? JSONSerialization.data(withJSONObject: body) }
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = timeout
        guard let (data, res) = try? await URLSession(configuration: cfg).data(for: r), let http = res as? HTTPURLResponse else { return nil }
        return (http.statusCode, (try? JSONSerialization.jsonObject(with: data)) as? [String: Any])
    }

    /// POST /api/v1/installs: this phone's publik key. A replay (200) or a disconnected install gets a new install ID.
    static func provision() async -> (stored: Stored?, message: String?) {
        guard APP_TOKEN.hasPrefix("pat_") else { return (nil, "This build has no publik app token. Ask the developer for a new build.") }
        let prior = load()
        var installId = prior?.installId.isEmpty == false ? prior!.installId : UUID().uuidString.lowercased()
        for _ in 0..<2 {
            let body: [String: Any] = ["app_token": APP_TOKEN, "app_slug": APP_SLUG, "app_version": APP_VERSION, "os": OS,
                                       "os_version": String(UIDevice.current.systemVersion.prefix(32)), "device_name": "iPhone",
                                       "install_id": installId, "disclosure_version": 1, "dialects": ["chat_completions"]]
            guard let (status, b) = await request("/api/v1/installs", method: "POST", body: body) else { return (nil, nil) }
            let b2 = b ?? [:]
            if status == 201, let key = b2["key"] as? String, key.hasPrefix("pk_") {
                let st = Stored(key: key, installId: (b2["install_id"] as? String) ?? installId,
                                claimUrl: isSafePublikLink(b2["claim_url"]) ? b2["claim_url"] as? String : nil,
                                embedUrl: isEmbedClaimUrl(b2["embed_url"]) ? b2["embed_url"] as? String : nil,
                                claimed: (b2["claim_state"] as? String) == "claimed")
                guard save(st) else { return (nil, "This phone could not keep its publik key. Restart the app and try again.") }
                return (st, nil)
            }
            let err = b2["error"] as? [String: Any]
            if status == 200 || (err?["type"] as? String) == "install_revoked" { installId = UUID().uuidString.lowercased(); continue }
            if status == 401 { return (nil, "This app token is not valid. Ask the developer for a new build.") }
            if status == 429 { return (nil, "Too many phones on this network signed in to publik in the last hour. Try again later.") }
            if status == 408 || status >= 500 { return (nil, nil) }
            return (nil, (err?["message"] as? String) ?? "publik could not set up this phone (\(status)).")
        }
        return (nil, nil)
    }

    /// GET /api/v1/wallet. nil: publik did not answer (no connection, a captive portal, 408, 429, 5xx).
    /// A 401 or 403 counts (the key is gone) only with publik's own JSON error.
    static func readWallet(_ key: String) async -> (status: Int, wallet: Wallet?, message: String?)? {
        guard let (status, b) = await request("/api/v1/wallet", key: key), let b else { return nil }
        if status == 408 || status == 429 || status >= 500 { return nil }
        if !(200..<300).contains(status) {
            guard let e = b["error"] as? [String: Any], e["type"] is String || e["message"] is String else { return nil }
            return (status, nil, e["message"] as? String)
        }
        guard let cs = b["claim_state"] as? String else { return nil }
        return (status, Wallet(claimed: cs == "claimed", claimUrl: isSafePublikLink(b["claim_url"]) ? b["claim_url"] as? String : nil,
                               embedUrl: isEmbedClaimUrl(b["embed_url"]) ? b["embed_url"] as? String : nil), nil)
    }

    /// The words of the gate. The same in every publik module; a phone says Tap.
    static func gateScreen(_ id: String, note: String? = nil, message: String? = nil) -> Screen {
        if id == "unreachable" { return Screen(id: id, title: "Sign in with publik", body: message ?? UNREACHABLE, note: note, buttons: [("retry", "Retry")]) }
        return Screen(id: "sign_in", title: "Sign in with publik",
                      body: "This app uses your publik account. Tap Sign in with publik and sign in here. No browser opens.",
                      note: note, buttons: [("sign_in", "Sign in with publik")])
    }

    /// The gate. Returns once the person is signed in.
    static func ensureSignedIn(_ ui: UI) async {
        var signNote: String? = nil
        var refused = 0
        while true {
            var stored = load()
            if stored == nil {
                let p = await provision()
                guard let st = p.stored else { _ = await ui.show(gateScreen("unreachable", message: p.message)); continue }
                stored = st
            }
            guard var st = stored else { continue }
            guard let r = await readWallet(st.key) else {
                // publik did not answer. A phone that signed in before opens on that sign-in.
                if st.claimed { startTelemetry(); return }
                _ = await ui.show(gateScreen("unreachable"))
                continue
            }
            if r.status == 401 || r.status == 403 {
                // publik refused the key: forget it and provision again, once; a second refusal in a row waits for Retry.
                keychainRemove(INSTALL_KEY)
                refused += 1
                if refused < 2 { continue }
                refused = 0
                _ = await ui.show(gateScreen("unreachable", message: r.message ?? "publik did not accept the key of this phone."))
                continue
            }
            refused = 0
            guard let w = r.wallet else { continue }
            if st.claimed != w.claimed, !st.installId.isEmpty { st.claimed = w.claimed; save(st) }
            if !w.claimed {
                let a = await ui.show(gateScreen("sign_in", note: signNote))
                if a == "sign_in" {
                    if let embed = embedUrlFor(w.embedUrl ?? st.embedUrl, w.claimUrl ?? st.claimUrl) {
                        signNote = nil
                        _ = await ui.signIn(embed) // "done" or "closed": read GET /wallet again
                    } else { signNote = SIGN_IN_NO_LINK }
                }
                continue
            }
            startTelemetry()
            return
        }
    }

    // ---------- usage counting: https://publikhq.com/skills/telemetry.md ----------
    @MainActor private static var timer: Timer?
    @MainActor private static var started = false
    @MainActor private static var observers: [NSObjectProtocol] = []

    /// publik/consent.json in the app's own storage: `"usage": false` turns counting off (a setting can write it).
    static var consentFile: URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        return base.appendingPathComponent("publik/consent.json")
    }
    static func usageOff() -> Bool {
        let env = ProcessInfo.processInfo.environment
        let dnt = (env["DO_NOT_TRACK"] ?? "").trimmingCharacters(in: .whitespaces).lowercased()
        if !["", "0", "false"].contains(dnt) { return true }
        if ["0", "false", "off"].contains((env["PUBLIK_TELEMETRY"] ?? "").lowercased()) { return true }
        guard let d = try? Data(contentsOf: consentFile), let j = try? JSONSerialization.jsonObject(with: d) as? [String: Any] else { return false }
        return (j["usage"] as? Bool) == false
    }
    /// A setting in the app: "Count app use". On unless the person turns it off.
    static func setCountUse(_ on: Bool) {
        try? FileManager.default.createDirectory(at: consentFile.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? JSONSerialization.data(withJSONObject: ["usage": on]).write(to: consentFile, options: .atomic)
    }
    /// One random UUID for this app on this phone (telemetry only).
    static func telemetryInstallId() -> String {
        if let saved = keychainGet(TELEMETRY_ID_KEY), UUID(uuidString: saved) != nil { return saved }
        let fresh = UUID().uuidString.lowercased()
        keychainSet(TELEMETRY_ID_KEY, fresh)
        return fresh
    }
    static func sendEvent(_ event: String) async {
        let debug = ProcessInfo.processInfo.environment["PUBLIK_TELEMETRY_DEBUG"] == "1"
        if usageOff() { if debug { print("publik-telemetry: \(event) -> off (opt-out)") }; return }
        let body: [String: Any] = ["v": 1, "app": APP_SLUG, "install_id": telemetryInstallId(), "event": event,
                                   "app_version": APP_VERSION.hasPrefix("v") ? String(APP_VERSION.dropFirst()) : APP_VERSION, "os": OS]
        let r = await request("/api/v1/telemetry", method: "POST", key: load()?.key, body: body, timeout: 5)
        if debug { print("publik-telemetry: \(event) -> \(r.map { String($0.0) } ?? "error")") }
    }
    @MainActor private static func arm() {
        let s = Double(ProcessInfo.processInfo.environment["PUBLIK_TELEMETRY_INTERVAL_SECONDS"] ?? "") ?? 0 // tests only
        timer = Timer.scheduledTimer(withTimeInterval: (1...86_400).contains(s) ? s : TELEMETRY_INTERVAL_SECONDS, repeats: true) { _ in
            Task { await sendEvent("active_session") }
        }
    }
    @MainActor private static func pause() { timer?.invalidate(); timer = nil }
    /// Called by the gate. app_opened now, active_session every 30 minutes while the app is in the foreground; never fails the app.
    static func startTelemetry() {
        Task { @MainActor in
            if started { return }
            started = true
            arm()
            let nc = NotificationCenter.default
            observers = [
                nc.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main) { _ in MainActor.assumeIsolated { pause() } },
                nc.addObserver(forName: UIApplication.willEnterForegroundNotification, object: nil, queue: .main) { _ in MainActor.assumeIsolated { if timer == nil { arm() } } },
            ]
            Task { await sendEvent("app_opened") }
        }
    }
    static func stopTelemetry() {
        Task { @MainActor in
            pause()
            observers.forEach { NotificationCenter.default.removeObserver($0) }
            observers = []
            started = false
        }
    }

    /// The builder's check (a phone app has no PUBLIK_SELF_TEST launch switch): a real POST /installs + GET /wallet.
    static func selfTest() async -> String {
        let p = await provision()
        guard let st = p.stored else { return "publik self-test: failed: \(p.message ?? UNREACHABLE)" }
        guard let r = await readWallet(st.key) else { return "publik self-test: failed: \(UNREACHABLE)" }
        guard r.wallet != nil else { return "publik self-test: failed: \(r.message ?? "GET /wallet answered \(r.status)")" }
        return "publik self-test: ok \(APP_SLUG) \(APP_VERSION)"
    }
}
