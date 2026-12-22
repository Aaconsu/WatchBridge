import Foundation
import HealthKit

/// 历史回填：手机发来 `{"cmd":"hist","days":N}` 后，按天、按指标顺序查询并推送。
/// 每条消息都是一条完整 JSON，超过单帧上限由 BleCentral 自动分片。
final class HistorySync {
    private let health: HealthStore
    private let emit: ([String: Any]) -> Void
    private let progress: (String) -> Void
    private let dayFormatter: DateFormatter
    private var busy = false

    init(health: HealthStore, emit: @escaping ([String: Any]) -> Void, progress: @escaping (String) -> Void) {
        self.health = health
        self.emit = emit
        self.progress = progress
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyy-MM-dd"
        dayFormatter = f
    }

    /// 每天 9 步：steps / kcal / dist / hrh / spo2 / temp / resp / sleep / ring
    private let stepsPerDay = 9

    func start(days: Int) {
        guard !busy else { return }
        busy = true
        let cal = Calendar.current
        let today = cal.startOfDay(for: Date())
        let n = max(1, min(days, 31))
        var list: [Date] = []
        for i in stride(from: n - 1, through: 0, by: -1) {
            if let d = cal.date(byAdding: .day, value: -i, to: today) { list.append(d) }
        }
        var dayIndex = 0
        var step = 0

        func next() {
            if dayIndex >= list.count {
                busy = false
                emit(["t": "hist_done", "days": n])
                progress("历史回填完成")
                return
            }
            let day = list[dayIndex]
            let current = step
            step += 1
            if step >= stepsPerDay { step = 0; dayIndex += 1 }
            progress("回填第 \(min(dayIndex + 1, list.count))/\(list.count) 天 · 步骤 \(current + 1)/\(stepsPerDay)")
            self.run(current, day) { next() }
        }
        next()
    }

    private func run(_ step: Int, _ day: Date, _ done: @escaping () -> Void) {
        let key = dayFormatter.string(from: day)
        switch step {
        case 0:
            health.hourlySum(.stepCount, unit: .count(), day: day) { [weak self] v in
                guard let self = self else { return }
                if v.contains(where: { $0 > 0 }) { self.emit(["t": "hist", "k": "steps", "day": key, "h": v]) }
                done()
            }
        case 1:
            health.hourlySum(.activeEnergyBurned, unit: .kilocalorie(), day: day) { [weak self] v in
                guard let self = self else { return }
                if v.contains(where: { $0 > 0 }) { self.emit(["t": "hist", "k": "kcal", "day": key, "h": v]) }
                done()
            }
        case 2:
            health.hourlySum(.distanceWalkingRunning, unit: .meter(), day: day) { [weak self] v in
                guard let self = self else { return }
                if v.contains(where: { $0 > 0 }) { self.emit(["t": "hist", "k": "dist", "day": key, "h": v]) }
                done()
            }
        case 3:
            health.hourlyHeartRate(day: day) { [weak self] avg, mn, mx in
                guard let self = self else { return }
                if avg.contains(where: { $0 > 0 }) {
                    self.emit(["t": "hrh", "day": key, "avg": avg, "min": mn, "max": mx])
                }
                done()
            }
        case 4:
            health.samples(.oxygenSaturation, unit: .percent(), day: day) { [weak self] list in
                guard let self = self else { return }
                if !list.isEmpty {
                    // HealthKit 的 .percent() 单位取值是 0.0~1.0（0.98 表示 98%），转成整数百分比再发
                    self.emit(["t": "spo2", "day": key, "v": list.map { [Int($0.0), Int(($0.1 * 100).rounded())] }])
                }
                done()
            }
        case 5:
            health.samples(.appleSleepingWristTemperature, unit: .degreeCelsius(), day: day) { [weak self] list in
                guard let self = self else { return }
                if !list.isEmpty {
                    self.emit(["t": "temp", "day": key, "v": list.map { [Double(Int($0.0)), (($0.1 * 100).rounded()) / 100] }])
                }
                done()
            }
        case 6:
            health.samples(.respiratoryRate, unit: HKUnit.count().unitDivided(by: .minute()), day: day) { [weak self] list in
                guard let self = self else { return }
                if !list.isEmpty {
                    self.emit(["t": "resp", "day": key, "v": list.map { [Double(Int($0.0)), (($0.1 * 10).rounded()) / 10] }])
                }
                done()
            }
        case 7:
            health.sleepSegments(day: day) { [weak self] list in
                guard let self = self else { return }
                if !list.isEmpty {
                    self.emit(["t": "sleep", "day": key, "s": list.map { [$0.0, $0.1, $0.2] }])
                }
                done()
            }
        case 8:
            health.ring(day: day) { [weak self] ex, stand in
                guard let self = self else { return }
                if ex > 0 || stand > 0 { self.emit(["t": "ring", "day": key, "ex": ex, "stand": stand]) }
                done()
            }
        default:
            done()
        }
    }
}
