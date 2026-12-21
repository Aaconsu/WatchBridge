import SwiftUI

struct ContentView: View {
    @EnvironmentObject private var model: BridgeModel

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 6) {
                HStack {
                    Circle()
                        .fill(model.running ? Color.green : Color.gray)
                        .frame(width: 10, height: 10)
                    Text(model.running ? "运行中" : "已停止")
                        .font(.headline)
                }
                Text("蓝牙：" + model.btState)
                    .font(.footnote)
                    .foregroundColor(.secondary)
                Text("本机名称：" + model.deviceName)
                    .font(.footnote)
                    .foregroundColor(.secondary)
                Text(model.subscribed ? "安卓手机：已连接" : "安卓手机：等待连接")
                    .font(.footnote)
                    .foregroundColor(model.subscribed ? .green : .orange)

                Divider()
                HStack(alignment: .lastTextBaseline, spacing: 4) {
                    Text("\(model.heartRate)")
                        .font(.system(size: 42, weight: .bold))
                        .foregroundColor(.red)
                    Text("bpm").font(.footnote).foregroundColor(.secondary)
                }
                Text("今日步数 \(model.steps)")
                Text("活动能量 \(Int(model.kcal)) kcal")
                Text("步行距离 \(Int(model.meters)) m")
                if let date = model.lastUpdate {
                    Text("最近更新 " + timeString(date))
                        .font(.footnote)
                        .foregroundColor(.secondary)
                }
                if !model.notifications.isEmpty {
                    Divider()
                    Text("最近消息").font(.footnote).foregroundColor(.secondary)
                    ForEach(Array(model.notifications.enumerated()), id: \.offset) { item in
                        Text(item.element)
                            .font(.footnote)
                            .lineLimit(3)
                    }
                }

                Divider()
                Text(model.lastMessage)
                    .font(.footnote)
                    .foregroundColor(.secondary)
                    .lineLimit(4)

                Button(model.running ? "停止" : "开始") {
                    if model.running { model.stop() } else { model.start() }
                }
                .tint(model.running ? .red : .green)
            }
            .padding(.horizontal, 6)
        }
        .onReceive(Timer.publish(every: 5, on: .main, in: .common).autoconnect()) { _ in
            model.refreshSubscribed()
        }
    }

    private func timeString(_ date: Date) -> String {
        let f = DateFormatter()
        f.dateFormat = "HH:mm:ss"
        return f.string(from: date)
    }
}
