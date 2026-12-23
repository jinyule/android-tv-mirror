@preconcurrency import AVFoundation
import SwiftUI
import UIKit

/// 扫电视上的码。用 AVCaptureMetadataOutput：DataScanner 要 A12 以上，老 iPhone 用不了。
struct ScanView: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase
    @StateObject private var camera: ScanCamera
    @State private var wrong: String?
    @State private var wrongTask: Task<Void, Never>?
    @State private var leaving = false

    init(state: ScanCamera.State? = nil) { _camera = StateObject(wrappedValue: ScanCamera(fixed: state)) }

    var body: some View {
        ZStack {
            Color(argb: 0xFF0B0B0D).ignoresSafeArea()
            switch camera.state {
            case .running, .starting:
                CameraPreview(session: camera.session).ignoresSafeArea()
                LinearGradient(colors: [.black.opacity(0.55), .clear, .clear, .black.opacity(0.6)], startPoint: .top, endPoint: .bottom)
                    .ignoresSafeArea().allowsHitTesting(false)
                viewfinder
            case .asking:
                message(icon: "camera", title: "扫码要用相机", body: "镜投只在这个页面打开相机，不拍照，也不保存画面。") {
                    WideButton(title: "继续") { camera.request() }
                }
            case .denied:
                message(icon: "camera", title: "没有相机权限，扫不了码",
                        body: "点「去打开」，把「相机」那一项打开，再回到这里就能扫。也可以改用搜索，或者输入电视地址。") {
                    WideButton(title: "去打开") { SystemSettings.open() }
                }
            case .missing:
                message(icon: "camera", title: "这部手机没有能用的相机", body: "可以改用搜索，或者输入电视地址。") { EmptyView() }
            case .shared:
                message(icon: "rectangle.split.2x1", title: "分屏的时候用不了相机", body: "把镜投放大到整个屏幕，就能扫了。") { EmptyView() }
            case .failed:
                message(icon: "camera", title: "相机打不开", body: "可能正被别的 App 使用。关掉它再试一次。") {
                    WideButton(title: "再试一次") { camera.start() }
                }
            }
            VStack { header; Spacer() }
        }
        .environment(\.colorScheme, .dark)
        // 去别的面板时先放开深色，不然日间打开的面板也是黑的
        .preferredColorScheme(leaving ? nil : .dark)
        .onAppear {
            camera.onCode = { found($0) }
            camera.start()
        }
        .onDisappear { camera.stop() }
        .onChange(of: model.sheet) { if $0 != .scan { leaving = true } }
        .onChange(of: scenePhase) { if $0 == .active { camera.start() } }
    }

    private var header: some View {
        HStack(spacing: 4) {
            Button { dismiss() } label: {
                Image(systemName: "xmark").font(.system(size: 18, weight: .medium)).foregroundColor(.white).frame(width: 48, height: 48)
            }
            .accessibilityLabel("关闭")
            Text("扫码添加电视").jt(17, .semibold, limit: 1.6).foregroundColor(.white).accessibilityAddTraits(.isHeader)
            Spacer()
        }
        .padding(.horizontal, 8)
        .clearOfWindowControls()
    }

    private var viewfinder: some View {
        GeometryReader { g in
            let side = min(g.size.width * 0.72, g.size.height * 0.46, 340)
            let wide = g.size.height < 480
            let layout = VStack(spacing: 8) {
                Text(wrong ?? "对准电视上的二维码").jt(17, .semibold, limit: 1.8)
                    .foregroundColor(wrong == nil ? .white : Color(argb: 0xFFF3B54A))
                Text("在电视上打开「镜投接收端」，二维码就在屏幕正中间").jt(14, limit: 1.8).foregroundColor(.white.opacity(0.85))
            }
            .multilineTextAlignment(.center)
            .fixedSize(horizontal: false, vertical: true)
            .padding(.horizontal, 28)

            VStack(spacing: wide ? 10 : 22) {
                Spacer(minLength: 48)
                Corners().stroke(Color(argb: 0xFFF3B54A), style: StrokeStyle(lineWidth: 5, lineCap: .round, lineJoin: .round))
                    .frame(width: side, height: side)
                    .accessibilityHidden(true)
                layout
                Spacer(minLength: 0)
                HStack(spacing: 12) {
                    if camera.canZoom { glass(camera.zoomed ? "还原" : "拉近") { camera.toggleZoom() } }
                    glass("改用搜索") { dismiss(); model.cast.search() }
                    glass("输入地址") { model.sheet = .manual }
                }
                .padding(.bottom, 24)
            }
            .frame(maxWidth: .infinity)
        }
    }

    private func glass(_ title: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title).jt(15, .semibold, limit: 1.4).foregroundColor(.white).lineLimit(1)
                .padding(.horizontal, 18).frame(minHeight: 46)
                .background(Capsule().fill(.ultraThinMaterial))
        }
    }

    private func message<B: View>(icon: String, title: String, body: String, @ViewBuilder button: () -> B) -> some View {
        ScrollView {
            VStack(spacing: 16) {
                Image(systemName: icon).font(.system(size: 40, weight: .light)).foregroundColor(Palette.amber).padding(.bottom, 6)
                Text(t(title)).jt(21, .semibold).foregroundColor(Palette.text1).accessibilityAddTraits(.isHeader)
                Text(t(body)).jt(15).foregroundColor(Palette.text2).lineSpacing(4)
                VStack(spacing: 10) {
                    button()
                    WideButton(title: "改用搜索", primary: false) { dismiss(); model.cast.search() }
                    WideButton(title: "输入电视地址", primary: false) { model.sheet = .manual }
                }
                .padding(.top, 10)
            }
            .multilineTextAlignment(.center)
            .frame(maxWidth: 380)
            .padding(.horizontal, 28).padding(.top, 110).padding(.bottom, 30)
            .frame(maxWidth: .infinity)
        }
    }

    private func found(_ text: String) {
        if model.add(scanned: text) {
            Haptic.success()
            camera.stop()
            dismiss()
            return
        }
        let say = text.hasPrefix("WIFI:T:ADB") ? "这不是用来投屏的码" : "这不是镜投的二维码"
        if wrong != say {
            wrong = say
            Haptic.warning()
            UIAccessibility.post(notification: .announcement, argument: say)
        }
        wrongTask?.cancel()
        wrongTask = Task {
            try? await Task.sleep(nanoseconds: 2_500_000_000)
            if !Task.isCancelled { wrong = nil }
        }
    }
}

private struct Corners: Shape {
    func path(in r: CGRect) -> Path {
        let len = r.width * 0.12, c: CGFloat = 20
        var p = Path()
        for (x, y, dx, dy) in [(r.minX, r.minY, 1.0, 1.0), (r.maxX, r.minY, -1, 1), (r.maxX, r.maxY, -1, -1), (r.minX, r.maxY, 1, -1)] {
            p.move(to: CGPoint(x: x, y: y + dy * (c + len)))
            p.addLine(to: CGPoint(x: x, y: y + dy * c))
            p.addQuadCurve(to: CGPoint(x: x + dx * c, y: y), control: CGPoint(x: x, y: y))
            p.addLine(to: CGPoint(x: x + dx * (c + len), y: y))
        }
        return p
    }
}

enum SystemSettings {
    /// 直接到「设置」里镜投自己那一页：本地网络、相机都在那里。
    @MainActor static func open() {
        if let url = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(url) }
    }

    /// 直接到镜投的通知那一页；旧系统没有这个入口，到镜投自己那一页。
    @MainActor static func openNotices() {
        guard #available(iOS 16, *), let url = URL(string: UIApplication.openNotificationSettingsURLString) else { return open() }
        UIApplication.shared.open(url)
    }
}

@MainActor
final class ScanCamera: NSObject, ObservableObject {
    enum State { case asking, denied, missing, shared, failed, starting, running }

    @Published private(set) var state: State = .starting
    @Published private(set) var zoomed = false
    var onCode: (String) -> Void = { _ in }
    let session = AVCaptureSession()
    private let queue = DispatchQueue(label: "jingtou.ui.scan")
    private var device: AVCaptureDevice?
    private let fixed: State?
    private var watching = false

    init(fixed: State?) {
        self.fixed = fixed
        super.init()
        if let fixed { state = fixed }
    }

    var canZoom: Bool { (device?.activeFormat.videoMaxZoomFactor ?? 1) >= 2 }

    func start() {
        guard fixed == nil else { return }
        guard AVCaptureDevice.default(for: .video) != nil else { state = .missing; return }
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .notDetermined: state = .asking
        case .authorized: run()
        default: state = .denied
        }
    }

    func request() {
        AVCaptureDevice.requestAccess(for: .video) { ok in
            Task { @MainActor in if ok { self.run() } else { self.state = .denied } }
        }
    }

    func stop() {
        let s = session
        queue.async { if s.isRunning { s.stopRunning() } }
    }

    func toggleZoom() {
        guard let d = device, (try? d.lockForConfiguration()) != nil else { return }
        d.ramp(toVideoZoomFactor: zoomed ? 1 : min(3, d.activeFormat.videoMaxZoomFactor), withRate: 8)
        d.unlockForConfiguration()
        zoomed.toggle()
    }

    private func run() {
        if session.inputs.isEmpty {
            guard let cam = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back) ?? .default(for: .video),
                  let input = try? AVCaptureDeviceInput(device: cam), session.canAddInput(input)
            else { state = .failed; return }
            session.beginConfiguration()
            session.sessionPreset = .high
            session.addInput(input)
            let output = AVCaptureMetadataOutput()
            guard session.canAddOutput(output) else { session.commitConfiguration(); state = .failed; return }
            session.addOutput(output)
            output.setMetadataObjectsDelegate(self, queue: .main)
            output.metadataObjectTypes = output.availableMetadataObjectTypes.filter { $0 == .qr }
            // iPad 分屏、台前调度时也能用相机（支持的机型上）
            if #available(iOS 16, *), session.isMultitaskingCameraAccessSupported { session.isMultitaskingCameraAccessEnabled = true }
            session.commitConfiguration()
            device = cam
        }
        watch()
        let s = session
        queue.async {
            if !s.isRunning { s.startRunning() }
            let ok = s.isRunning
            Task { @MainActor in if self.state != .shared { self.state = ok ? .running : .failed } }
        }
    }

    private func watch() {
        guard !watching else { return }
        watching = true
        let center = NotificationCenter.default
        center.addObserver(self, selector: #selector(interrupted(_:)), name: .AVCaptureSessionWasInterrupted, object: session)
        center.addObserver(self, selector: #selector(resumed), name: .AVCaptureSessionInterruptionEnded, object: session)
        center.addObserver(self, selector: #selector(broke), name: .AVCaptureSessionRuntimeError, object: session)
    }

    @objc nonisolated private func interrupted(_ n: Notification) {
        let raw = n.userInfo?[AVCaptureSessionInterruptionReasonKey] as? Int
        let reason = raw.flatMap(AVCaptureSession.InterruptionReason.init)
        Task { @MainActor in
            switch reason {
            case .videoDeviceNotAvailableWithMultipleForegroundApps: self.state = .shared
            case .videoDeviceInUseByAnotherClient: self.state = .failed
            default: break
            }
        }
    }

    @objc nonisolated private func resumed() { Task { @MainActor in self.state = .running } }
    @objc nonisolated private func broke() { Task { @MainActor in self.state = .failed } }
}

extension ScanCamera: AVCaptureMetadataOutputObjectsDelegate {
    nonisolated func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput objects: [AVMetadataObject], from connection: AVCaptureConnection) {
        guard let text = objects.lazy.compactMap({ ($0 as? AVMetadataMachineReadableCodeObject)?.stringValue }).first else { return }
        MainActor.assumeIsolated { if state == .running { onCode(text) } }
    }
}

private struct CameraPreview: UIViewRepresentable {
    let session: AVCaptureSession

    func makeUIView(context: Context) -> PreviewView {
        let v = PreviewView()
        v.layer.session = session
        v.layer.videoGravity = .resizeAspectFill
        return v
    }

    func updateUIView(_ v: PreviewView, context: Context) { v.setNeedsLayout() }

    final class PreviewView: UIView {
        override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }
        override var layer: AVCaptureVideoPreviewLayer { super.layer as! AVCaptureVideoPreviewLayer }

        /// 横过来拿 iPad 时画面跟着转。
        override func layoutSubviews() {
            super.layoutSubviews()
            guard let c = layer.connection, c.isVideoOrientationSupported else { return }
            switch window?.windowScene?.interfaceOrientation {
            case .landscapeLeft: c.videoOrientation = .landscapeLeft
            case .landscapeRight: c.videoOrientation = .landscapeRight
            case .portraitUpsideDown: c.videoOrientation = .portraitUpsideDown
            default: c.videoOrientation = .portrait
            }
        }
    }
}
