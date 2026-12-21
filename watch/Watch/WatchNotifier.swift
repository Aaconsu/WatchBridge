import Foundation
import UserNotifications
import WatchKit

/// 手表端本地通知：手机转发来的消息以系统通知形式弹出并震动。
final class WatchNotifier: NSObject, UNUserNotificationCenterDelegate {
    static let shared = WatchNotifier()

    func setup() {
        let center = UNUserNotificationCenter.current()
        center.delegate = self
        center.requestAuthorization(options: [.alert, .sound]) { _, _ in }
    }

    func show(app: String, title: String, text: String) {
        WKInterfaceDevice.current().play(.notification)
        let content = UNMutableNotificationContent()
        content.title = app.isEmpty ? "新消息" : app
        if title.isEmpty {
            content.body = text
        } else if text.isEmpty {
            content.body = title
        } else {
            content.body = title + "：" + text
        }
        content.sound = .default
        let trigger = UNTimeIntervalNotificationTrigger(timeInterval: 0.1, repeats: false)
        let request = UNNotificationRequest(identifier: UUID().uuidString, content: content, trigger: trigger)
        UNUserNotificationCenter.current().add(request, withCompletionHandler: nil)
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification,
                                withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void) {
        completionHandler([.banner, .sound])
    }
}
