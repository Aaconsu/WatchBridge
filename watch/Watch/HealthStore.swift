import HealthKit

/// HealthKit 读取 + 后台常驻会话（有活动会话时 watchOS 不会挂起本 App，心率也会持续产生新样本）。
final class HealthStore {
    let store = HKHealthStore()
    private var session: HKWorkoutSession?

    var isAvailable: Bool { HKHealthStore.isHealthDataAvailable() }

    func requestAuthorization(_ completion: @escaping (Bool, Error?) -> Void) {
        guard isAvailable else { completion(false, nil); return }
        let read: Set<HKSampleType> = [
            HKQuantityType(.heartRate),
            HKQuantityType(.stepCount),
            HKQuantityType(.activeEnergyBurned),
            HKQuantityType(.distanceWalkingRunning)
        ]
        store.requestAuthorization(toShare: [], read: read, completion: completion)
    }

    /// 开一个「其他」类型的锻炼会话，仅用于保活和持续心率；不保存任何锻炼记录。
    func startSession() throws {
        guard session == nil else { return }
        let config = HKWorkoutConfiguration()
        config.activityType = .other
        config.locationType = .indoor
        let s = try store.workoutSession(with: config)
        s.startActivity(with: Date())
        session = s
    }

    func stopSession() {
        session?.end()
        session = nil
    }

    private static let bpmUnit = HKUnit.count().unitDivided(by: .minute())

    /// 长驻查询：每当有新的心率样本就回调。
    func heartRateQuery(_ handler: @escaping (Int) -> Void) -> HKStatisticsQuery {
        let type = HKQuantityType(.heartRate)
        let unit = HealthStore.bpmUnit
        let query = HKStatisticsQuery(quantityType: type, quantitySamplePredicate: nil,
                                      options: [.discreteAverage]) { _, result, _ in
            if let q = result?.averageQuantity() {
                handler(Int(q.doubleValue(for: unit).rounded()))
            }
        }
        store.execute(query)
        return query
    }

    /// 读取最近一条心率样本。
    func currentHeartRate(_ completion: @escaping (Int) -> Void) {
        let type = HKQuantityType(.heartRate)
        let sort = NSSortDescriptor(key: HKSampleSortIdentifierEndDate, ascending: false)
        let unit = HealthStore.bpmUnit
        let query = HKSampleQuery(sampleType: type, predicate: nil, limit: 1, sortDescriptors: [sort]) { _, samples, _ in
            let q = (samples?.first as? HKQuantitySample)?.quantity
            completion(q.map { Int($0.doubleValue(for: unit).rounded()) } ?? 0)
        }
        store.execute(query)
    }

    /// 今日累计值。
    func dailySum(_ id: HKQuantityTypeIdentifier, unit: HKUnit, _ completion: @escaping (Double) -> Void) {
        let start = Calendar.current.startOfDay(for: Date())
        let predicate = HKQuery.predicateForSamples(withStart: start, end: nil, options: [])
        let query = HKStatisticsQuery(quantityType: HKQuantityType(id), quantitySamplePredicate: predicate,
                                      options: .cumulativeSum) { _, result, _ in
            completion(result?.sumQuantity()?.doubleValue(for: unit) ?? 0)
        }
        store.execute(query)
    }
}
