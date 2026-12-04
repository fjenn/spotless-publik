// SPDX-License-Identifier: GPL-3.0-or-later
// publik edition (publik/README.md): draws the gate's screens before the app (Publik.swift decides which
// screen, when, and the words), and Sign in with publik inside the app: publik's page in a full-screen
// web view that keeps nothing of publik. No browser opens.
import SwiftUI
import WebKit

@MainActor @Observable
final class PublikGateModel {
    var passed = false
    var screen: Publik.Screen?
    var signInURL: URL?
    var signingIn = false // after /embed/done: "Signing you in…" while the wallet is read again
    private var press: CheckedContinuation<String, Never>?
    private var end: CheckedContinuation<String, Never>?
    private var startedGate = false

    func start() {
        guard !startedGate else { return }
        startedGate = true
        if ProcessInfo.processInfo.environment["PUBLIK_SELF_TEST"] == "1" { Task { print(await Publik.selfTest()) } }
        let ui = Publik.UI(
            show: { s in await withCheckedContinuation { c in Task { @MainActor in self.press = c; self.signingIn = false; self.screen = s } } },
            signIn: { url in await withCheckedContinuation { c in Task { @MainActor in self.end = c; self.signInURL = URL(string: url) } } }
        )
        Task {
            await Publik.ensureSignedIn(ui)
            await MainActor.run { self.passed = true; self.screen = nil }
        }
    }
    func tap(_ action: String) { let c = press; press = nil; c?.resume(returning: action) }
    func finishSignIn(_ result: String) {
        guard let c = end else { return }
        end = nil; signInURL = nil; screen = nil; signingIn = result == "done"
        c.resume(returning: result)
    }
}

/// Nothing of the app renders before the gate passes.
struct PublikGate<Content: View>: View {
    @State private var model = PublikGateModel()
    @ViewBuilder var content: () -> Content

    var body: some View {
        Group {
            if model.passed { content() } else { gate }
        }
        .onAppear { model.start() }
    }

    private var gate: some View {
        ZStack {
            Palette.base.ignoresSafeArea()
            if let s = model.screen {
                VStack(spacing: 16) {
                    Image("LaunchMark2").resizable().scaledToFit().frame(width: 72, height: 72)
                    Text(s.title).font(Typo.font(26, .bold)).foregroundStyle(Palette.text).multilineTextAlignment(.center)
                    Text(s.body).font(Typo.font(16)).foregroundStyle(Palette.text.opacity(0.7)).multilineTextAlignment(.center)
                    ForEach(Array(s.buttons.enumerated()), id: \.offset) { _, b in
                        Button { model.tap(b.action) } label: {
                            Text(b.label).font(Typo.font(17, .bold)).foregroundStyle(.white)
                                .frame(maxWidth: .infinity).padding(.vertical, 16)
                                .background(Palette.accent, in: Capsule())
                        }
                        .accessibilityIdentifier("publik-\(b.action)")
                    }
                    .padding(.top, 8)
                    if let note = s.note {
                        Text(note).font(Typo.font(14)).foregroundStyle(Palette.text.opacity(0.6)).multilineTextAlignment(.center)
                    }
                }
                .padding(.horizontal, 32)
                .frame(maxWidth: 440)
            } else {
                VStack(spacing: 16) {
                    ProgressView().tint(Palette.text)
                    if model.signingIn {
                        Text("Signing you in…").font(Typo.font(16)).foregroundStyle(Palette.text.opacity(0.7))
                    }
                }
            }
        }
        .fullScreenCover(isPresented: Binding(get: { model.signInURL != nil }, set: { if !$0 { model.finishSignIn("closed") } })) {
            if let url = model.signInURL {
                PublikSignIn(url: url) { model.finishSignIn($0) }
            }
        }
    }
}

/// publik's sign-in page, full screen. "done" when it reaches /embed/done; "closed" on Close.
private struct PublikSignIn: View {
    let url: URL
    let onEnd: (String) -> Void
    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Spacer()
                Button("Close") { onEnd("closed") }
                    .font(.system(size: 16, weight: .semibold)).padding(12)
                    .accessibilityIdentifier("publik-close")
            }
            PublikWebView(url: url, onDone: { onEnd("done") })
        }
        .background(Color.white.ignoresSafeArea())
        .preferredColorScheme(.light)
    }
}

private struct PublikWebView: UIViewRepresentable {
    let url: URL
    let onDone: () -> Void

    func makeCoordinator() -> Coordinator { Coordinator(onDone: onDone) }

    func makeUIView(context: Context) -> WKWebView {
        let cfg = WKWebViewConfiguration()
        cfg.websiteDataStore = .nonPersistent() // a store in memory only: no cookie or session of publik stays on the phone
        cfg.preferences.javaScriptCanOpenWindowsAutomatically = false
        let v = WKWebView(frame: .zero, configuration: cfg)
        v.navigationDelegate = context.coordinator
        v.uiDelegate = context.coordinator
        v.load(URLRequest(url: url))
        return v
    }
    func updateUIView(_ v: WKWebView, context: Context) {}

    final class Coordinator: NSObject, WKNavigationDelegate, WKUIDelegate {
        let onDone: () -> Void
        private var ended = false
        init(onDone: @escaping () -> Void) { self.onDone = onDone }
        // https only; a refused URL goes nowhere, and nothing opens another app
        func webView(_ w: WKWebView, decidePolicyFor a: WKNavigationAction, decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
            decisionHandler(a.request.url?.scheme == "https" || a.request.url?.scheme == "about" ? .allow : .cancel)
        }
        // a link that asks for a new window loads in this view
        func webView(_ w: WKWebView, createWebViewWith c: WKWebViewConfiguration, for a: WKNavigationAction, windowFeatures f: WKWindowFeatures) -> WKWebView? {
            if a.targetFrame == nil, let u = a.request.url, u.scheme == "https" { w.load(URLRequest(url: u)) }
            return nil
        }
        func webView(_ w: WKWebView, didFinish n: WKNavigation!) {
            if !ended, Publik.isEmbedDoneUrl(w.url) { ended = true; onDone() }
        }
    }
}
