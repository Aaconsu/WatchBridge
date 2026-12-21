import SwiftUI

@main
struct WatchBridgeiOSApp: App {
    var body: some Scene {
        WindowGroup {
            VStack(spacing: 14) {
                Image(systemName: "applewatch")
                    .font(.system(size: 56))
                Text("WatchBridge")
                    .font(.title2).bold()
                Text("这个 App 本身不做事，只是用来把 WatchBridge 安装到 Apple Watch。\n\n"
                     + "1. 打开 iPhone 自带的「Watch」App\n"
                     + "2. 滑到最下面「可用 App」，点 WatchBridge → 安装\n"
                     + "3. 在手表上打开 WatchBridge，允许「健康」和「蓝牙」权限\n"
                     + "4. 点「开始」，然后用安卓手机上的 WatchBridge 连接")
                    .multilineTextAlignment(.center)
                    .font(.footnote)
                    .foregroundColor(.secondary)
            }
            .padding()
        }
    }
}
