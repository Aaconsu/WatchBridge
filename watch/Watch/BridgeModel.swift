import Foundation
import Combine
import HealthKit

/// 表端状态中心：把 HealthKit 数据经 BLE 通知发给安卓手机。
final class BridgeModel: ObservableObject {
    @Published var running = false
    @Published var healthAuth = false
    @Published var btState = "初始化"
    @Published var deviceName = ""
    @Published var subscribed = false
    @Published var heartRate = 0
    @Published var steps = 0
    @Published var kcal = 0.0
    @Published var meters = 0.0
    @Published var lastUpdate: Date?
    @Published var lastMessage = "点击「开始」后，在安卓手机打开 WatchBridge 即可自动连接"
    @Published var phoneMessage = ""
    @Published var notifications: [String] = []

    private let health = HealthStore()
    private var ble: BleCentral!
    private var history: HistorySync?
    private var hrQuery: HKAnchoredObjectQuery?
    private var timer: Timer?

    init() {
        ble = BleCentral()
        ble.delegate = self
        btState = ble.stateName
        deviceName = ble.localName
        history = HistorySync(health: health,
                              emit: { [weak self] dict in self?.send(dict) },
                              progress: { [weak self] text in DispatchQueue.main.async { self?.log(text) } })
        if UserDefaults.standard.bool(forKey: "autoStart") {
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak self] in self?.start() }
        }
    }

    func start() {
        guard !running else { return }
        running = true
        UserDefaults.standard.set(true, forKey: "autoStart")
        log("已启动，正在扫描安卓手机广播…")
        WatchNotifier.shared.setup()

        health.requestAuthorization { [weak self] ok, err in
            DispatchQueue.main.async {
                guard let self = self else { return }
                self.healthAuth = ok
                if let err = err { self.log("健康授权失败: \(err.localizedDescription)") }
                // 必须在授权回调之后再开会话、建查询：首次安装时授权弹窗是异步的，
                // 提前调用会在无权限状态下执行而失败（保活会话建不起来、心率查询拿不到数据）。
                if self.running {
                    do {
                        try self.health.startSession()
                    } catch {
                        self.log("后台常驻会话启动失败: \(error.localizedDescription)")
                    }
                    self.startHeartRateQuery()
                }
                self.refreshSubscribed()
            }
        }
        ble.start()

        timer?.invalidate()
        timer = Timer.scheduledTimer(withTimeInterval: 30, repeats: true) { [weak self] _ in
            self?.refreshSubscribed()
            self?.sendSnapshot()
        }
    }

    func stop() {
        guard running else { return }
        running = false
        UserDefaults.standard.set(false, forKey: "autoStart")
        timer?.invalidate()
        timer = nil
        ble.stop()
        health.stopSession()
        if let q = hrQuery { health.store.stop(q) }
        hrQuery = nil
        subscribed = false
        log("已停止")
    }

    /// 把当前摘要（步数/能量/距离）打包成一条小消息。
    func sendSnapshot() {
        guard subscribed else { return }
        let group = DispatchGroup()
        let box = SumBox()
        group.enter()
        health.dailySum(.stepCount, unit: .count()) { box.steps = $0; group.leave() }
        group.enter()
        health.dailySum(.activeEnergyBurned, unit: .kilocalorie()) { box.kcal = $0; group.leave() }
        group.enter()
        health.dailySum(.distanceWalkingRunning, unit: .meter()) { box.meters = $0; group.leave() }
        group.notify(queue: .main) { [weak self] in
            guard let self = self, self.subscribed else { return }
            self.steps = Int(box.steps)
            self.kcal = box.kcal
            self.meters = box.meters
            self.send(["t": "sum", "steps": Int(box.steps), "kcal": Int(box.kcal),
                       "m": Int(box.meters), "hr": self.heartRate, "ts": Int(Date().timeIntervalSince1970)])
            self.lastUpdate = Date()
        }
    }

    func send(_ dict: [String: Any]) {
        guard let data = try? JSONSerialization.data(withJSONObject: dict),
              let text = String(data: data, encoding: .utf8) else { return }
        // HistorySync 的 HealthKit 回调在后台线程，而 CBPeripheralManager 建在主队列，必须切回主线程
        if Thread.isMainThread {
            ble.send(text)
        } else {
            DispatchQueue.main.async { [weak self] in self?.ble.send(text) }
        }
    }

    func refreshSubscribed() {
        subscribed = ble.hasSubscriber
    }

    func log(_ s: String) {
        lastMessage = s
    }

    private func startHeartRateQuery() {
        guard hrQuery == nil else { return }
        hrQuery = health.heartRateUpdates { [weak self] bpm in
            DispatchQueue.main.async {
                guard let self = self else { return }
                self.heartRate = bpm
                if self.subscribed {
                    self.send(["t": "hr", "v": bpm, "ts": Int(Date().timeIntervalSince1970)])
                }
                self.lastUpdate = Date()
            }
        }
    }

    private func handleCommand(_ text: String) {
        guard let data = text.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return }
        switch obj["cmd"] as? String {
        case "ping":
            send(["t": "pong", "ts": Int(Date().timeIntervalSince1970)])
        case "sync":
            sendSnapshot()
            health.currentHeartRate { [weak self] bpm in
                DispatchQueue.main.async {
                    self?.heartRate = bpm
                    self?.send(["t": "hr", "v": bpm, "ts": Int(Date().timeIntervalSince1970)])
                }
            }
        case "msg":
            phoneMessage = obj["text"] as? String ?? ""
            send(["t": "ack", "cmd": "msg"])
        case "info":
            send(["t": "info", "name": deviceName,
                  "os": ProcessInfo.processInfo.operatingSystemVersionString,
                  "hr": heartRate, "steps": steps, "ts": Int(Date().timeIntervalSince1970)])
        case "hist":
            let days = (obj["days"] as? Int) ?? 7
            DispatchQueue.main.async { [weak self] in self?.history?.start(days: days) }
        case "n":
            handleNotification(app: obj["app"] as? String ?? "",
                               title: obj["title"] as? String ?? "",
                               text: obj["text"] as? String ?? "")
        default:
            break
        }
    }

    private func handleNotification(app: String, title: String, text: String) {
        let line = app + " · " + title + (text.isEmpty ? "" : "：" + text)
        notifications.insert(line, at: 0)
        if notifications.count > 5 { notifications.removeLast(notifications.count - 5) }
        phoneMessage = line
        WatchNotifier.shared.show(app: app, title: title, text: text)
    }
}

private final class SumBox {
    var steps = 0.0
    var kcal = 0.0
    var meters = 0.0
}

extension BridgeModel: BleCentralDelegate {
    func bleDidUpdateState(_ name: String) { btState = name }

    func bleDidReceive(_ text: String) { handleCommand(text) }

    func bleSubscriberChanged() {
        refreshSubscribed()
        if subscribed {
            log("安卓手机已连接")
            send(["t": "hello", "name": deviceName, "v": 2,
                  "os": ProcessInfo.processInfo.operatingSystemVersionString])
            sendSnapshot()
        } else {
            log("手机已断开，重新扫描…")
        }
    }
}
