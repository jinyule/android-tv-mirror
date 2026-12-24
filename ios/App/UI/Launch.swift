import AppIntents
import MirrorKit
import SwiftUI
import UIKit

/// 从主屏幕图标、快捷指令进来时要投哪台，界面起来以后来取。
@MainActor
final class LaunchInbox: ObservableObject {
    struct Request: Equatable {
        var tvId: String?
        var at = Date()
    }

    static let shared = LaunchInbox()
    @Published var request: Request?
}

/// 长按主屏幕「镜投」图标出来的「投到 某某」：指上次投的那台，和安卓一样只有一项。
@MainActor
enum QuickActions {
    private static let castType = "cast"
    private static var written: [KnownTv]?
    /// 菜单只从末尾截，先截好。
    private static let nameWidth = 10

    static func sync(_ tvs: [TvRecord]) {
        let used = tvs.filter { $0.lastUsed != nil }.sorted { $0.lastUsed! > $1.lastUsed! }
        let known = used.map { KnownTv(id: $0.id, name: $0.showName) }
        guard known != written else { return }
        written = known
        KnownTv.save(known)
        UIApplication.shared.shortcutItems = used.prefix(1).map {
            UIApplicationShortcutItem(type: castType, localizedTitle: "投到 \($0.shown.fitted(nameWidth))", localizedSubtitle: nil,
                                      icon: UIApplicationShortcutIcon(systemImageName: "tv"), userInfo: ["tv": $0.id as NSString])
        }
        if #available(iOS 16, *) { JingtouShortcuts.updateAppShortcutParameters() }
    }

    static func open(_ item: UIApplicationShortcutItem) -> Bool {
        guard item.type == castType else { return false }
        LaunchInbox.shared.request = .init(tvId: item.userInfo?["tv"] as? String)
        return true
    }
}

/// 图标的快捷操作只送到 UIKit 的代理，SwiftUI 收不到。在 JingtouApp 里加一行：
/// `@UIApplicationDelegateAdaptor(JingtouAppDelegate.self) private var delegate`
final class JingtouAppDelegate: NSObject, UIApplicationDelegate {
    func application(_ application: UIApplication, configurationForConnecting session: UISceneSession,
                     options: UIScene.ConnectionOptions) -> UISceneConfiguration {
        if let item = options.shortcutItem { _ = QuickActions.open(item) }
        let config = UISceneConfiguration(name: nil, sessionRole: session.role)
        config.delegateClass = JingtouSceneDelegate.self
        return config
    }
}

final class JingtouSceneDelegate: NSObject, UIWindowSceneDelegate {
    func windowScene(_ windowScene: UIWindowScene, performActionFor item: UIApplicationShortcutItem,
                     completionHandler: @escaping (Bool) -> Void) {
        completionHandler(QuickActions.open(item))
    }
}

/// 投过的电视，给快捷指令用（它可能在界面起来之前就来问）。
struct KnownTv: Codable, Hashable {
    var id: String
    var name: String

    private static let key = "ui.knownTvs"

    static func save(_ tvs: [KnownTv]) { UserDefaults.standard.set(try? JSONEncoder().encode(tvs), forKey: key) }

    static func load() -> [KnownTv] {
        UserDefaults.standard.data(forKey: key).flatMap { try? JSONDecoder().decode([KnownTv].self, from: $0) } ?? []
    }
}

// MARK: 快捷指令（iOS 16 起）。在「快捷指令」里能把某一台电视单独放到主屏幕，对应安卓的桌面图标。

@available(iOS 16, *)
struct TvEntity: AppEntity {
    static let typeDisplayRepresentation: TypeDisplayRepresentation = "电视"
    static let defaultQuery = TvQuery()
    var id: String
    var name: String
    var displayRepresentation: DisplayRepresentation { DisplayRepresentation(title: "\(name)", image: .init(systemName: "tv")) }
}

@available(iOS 16, *)
struct TvQuery: EntityQuery {
    func entities(for ids: [String]) async throws -> [TvEntity] {
        KnownTv.load().filter { ids.contains($0.id) }.map { TvEntity(id: $0.id, name: $0.name) }
    }

    func suggestedEntities() async throws -> [TvEntity] { KnownTv.load().map { TvEntity(id: $0.id, name: $0.name) } }
}

@available(iOS 16, *)
struct CastToTvIntent: AppIntent {
    static let title: LocalizedStringResource = "投到电视"
    static let description = IntentDescription("打开镜投，投到选好的那台电视。")
    static let openAppWhenRun = true

    @Parameter(title: "电视") var tv: TvEntity?

    static var parameterSummary: some ParameterSummary { Summary("投到\(\.$tv)") }

    @MainActor
    func perform() async throws -> some IntentResult {
        LaunchInbox.shared.request = .init(tvId: tv?.id)
        return .result()
    }
}

@available(iOS 16, *)
struct JingtouShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(intent: CastToTvIntent(), phrases: ["用\(.applicationName)投到\(\.$tv)", "用\(.applicationName)投屏"],
                    shortTitle: "投到电视", systemImageName: "tv")
    }
}
