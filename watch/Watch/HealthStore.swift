import HealthKit

/// HealthKit 读取 + 后台常驻会话（有活动会话时 watchOS 不会挂起本 App，心率也会持续产生新样本）。
final class HealthStore: NSObject, HKWorkoutSessionDelegate {
    let store = HKHealthStore()
    private var session: HKWorkoutSession?

    var isAvailable: Bool { HKHealthStore.isHealthDataAvailable() }

    func requestAuthorization(_ completion: @escaping (Bool, Error?) -> Void) {
        guard isAvailable else { completion(false, nil); return }
        // 必须把后面要读的类型全部列进来，漏掉的类型查询会返回空
        let read: Set<HKObjectType> = [
            HKQuantityType(.heartRate),
            HKQuantityType(.restingHeartRate),
            HKQuantityType(.stepCount),
            HKQuantityType(.activeEnergyBurned),
            HKQuantityType(.distanceWalkingRunning),
            HKQuantityType(.oxygenSaturation),
            HKQuantityType(.appleSleepingWristTemperature),
            HKQuantityType(.respiratoryRate),
            HKCategoryType(.sleepAnalysis),
            HKQuantityType(.appleExerciseTime),
            HKCategoryType(.appleStandHour)
        ]
        store.requestAuthorization(toShare: [], read: read, completion: completion)
    }

    /// 开一个「其他」类型的锻炼会话，仅用于保活和持续心率；不保存任何锻炼记录。
    func startSession() throws {
        guard session == nil else { return }
        let config = HKWorkoutConfiguration()
        config.activityType = .other
        config.locationType = .indoor
        let s = try HKWorkoutSession(healthStore: store, configuration: config)
        s.delegate = self
        s.startActivity(with: Date())
        session = s
    }

    func stopSession() {
        session?.end()
        session = nil
    }

    // MARK: - HKWorkoutSessionDelegate

    func workoutSession(_ workoutSession: HKWorkoutSession, didChangeTo toState: HKWorkoutSessionState,
                        from fromState: HKWorkoutSessionState, date: Date) {
        if toState == .ended {
            DispatchQueue.main.async { [weak self] in
                if self?.session === workoutSession { self?.session = nil }
            }
        }
    }

    func workoutSession(_ workoutSession: HKWorkoutSession, didFailWithError error: Error) {
        DispatchQueue.main.async { [weak self] in
            if self?.session === workoutSession { self?.session = nil }
        }
    }

    private static let bpmUnit = HKUnit.count().unitDivided(by: .minute())

    /// 长驻查询：锚定查询会在每次有新心率样本入库时回调（HKStatisticsQuery 只会执行一次）。
    func heartRateUpdates(_ handler: @escaping (Int) -> Void) -> HKAnchoredObjectQuery {
        let type = HKQuantityType(.heartRate)
        let unit = HealthStore.bpmUnit
        let deliver: ([HKSample]?) -> Void = { samples in
            guard let latest = (samples as? [HKQuantitySample])?.last else { return }
            handler(Int(latest.quantity.doubleValue(for: unit).rounded()))
        }
        // 初始查询只取最近 10 分钟：anchor 为 nil 时若不带谓词会把历史上所有心率样本一次性拉出来，
        // 手表上样本多时可能卡死或内存暴涨；新样本都晚于这个起点，不受影响。
        let from = Date().addingTimeInterval(-600)
        let predicate = HKQuery.predicateForSamples(withStart: from, end: nil, options: [])
        let query = HKAnchoredObjectQuery(type: type, predicate: predicate, anchor: nil,
                                          limit: HKObjectQueryNoLimit) { _, samples, _, _, _ in
            deliver(samples)
        }
        query.updateHandler = { _, samples, _, _, _ in deliver(samples) }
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

    // MARK: - 历史数据（按天查询，供回填）

    private func dayRange(_ day: Date) -> (Date, Date) {
        let cal = Calendar.current
        let start = cal.startOfDay(for: day)
        let end = cal.date(byAdding: .day, value: 1, to: start) ?? start.addingTimeInterval(86400)
        return (start, end)
    }

    /// 24 个小时桶的累计值（步数 / 能量 / 距离）。
    func hourlySum(_ id: HKQuantityTypeIdentifier, unit: HKUnit, day: Date, _ completion: @escaping ([Int]) -> Void) {
        let (start, end) = dayRange(day)
        let query = HKStatisticsCollectionQuery(quantityType: HKQuantityType(id), quantitySamplePredicate: nil,
                                                options: .cumulativeSum, anchorDate: start,
                                                intervalComponents: DateComponents(hour: 1))
        query.initialResultsHandler = { _, collection, _ in
            var out = [Int](repeating: 0, count: 24)
            collection?.enumerateStatistics(from: start, to: end) { stat, _ in
                let idx = Int(stat.startDate.timeIntervalSince(start) / 3600)
                if idx >= 0 && idx < 24, let v = stat.sumQuantity()?.doubleValue(for: unit) {
                    out[idx] = Int(v.rounded())
                }
            }
            completion(out)
        }
        store.execute(query)
    }

    /// 24 个小时桶的心率平均值 / 最小值 / 最大值。
    func hourlyHeartRate(day: Date, _ completion: @escaping ([Int], [Int], [Int]) -> Void) {
        let (start, end) = dayRange(day)
        let unit = HealthStore.bpmUnit
        let query = HKStatisticsCollectionQuery(quantityType: HKQuantityType(.heartRate), quantitySamplePredicate: nil,
                                                options: [.discreteAverage, .discreteMin, .discreteMax], anchorDate: start,
                                                intervalComponents: DateComponents(hour: 1))
        query.initialResultsHandler = { _, collection, _ in
            var avg = [Int](repeating: 0, count: 24)
            var mn = [Int](repeating: 0, count: 24)
            var mx = [Int](repeating: 0, count: 24)
            collection?.enumerateStatistics(from: start, to: end) { stat, _ in
                let idx = Int(stat.startDate.timeIntervalSince(start) / 3600)
                guard idx >= 0 && idx < 24 else { return }
                if let v = stat.averageQuantity()?.doubleValue(for: unit) { avg[idx] = Int(v.rounded()) }
                if let v = stat.minimumQuantity()?.doubleValue(for: unit) { mn[idx] = Int(v.rounded()) }
                if let v = stat.maximumQuantity()?.doubleValue(for: unit) { mx[idx] = Int(v.rounded()) }
            }
            completion(avg, mn, mx)
        }
        store.execute(query)
    }

    /// 一天内的稀疏样本（血氧 / 腕温 / 呼吸频率），返回 (当天第几分钟, 值)。
    func samples(_ id: HKQuantityTypeIdentifier, unit: HKUnit, day: Date, _ completion: @escaping ([(Int, Double)]) -> Void) {
        let (start, end) = dayRange(day)
        let predicate = HKQuery.predicateForSamples(withStart: start, end: end, options: [])
        let query = HKSampleQuery(sampleType: HKQuantityType(id), predicate: predicate, limit: 500,
                                  sortDescriptors: [NSSortDescriptor(key: HKSampleSortIdentifierStartDate, ascending: true)]) { _, samples, _ in
            var out: [(Int, Double)] = []
            for s in (samples as? [HKQuantitySample]) ?? [] {
                out.append((Int(s.startDate.timeIntervalSince(start) / 60), s.quantity.doubleValue(for: unit)))
            }
            completion(out)
        }
        store.execute(query)
    }

    /// 睡眠片段：(开始分钟, 结束分钟, 阶段)，分钟相对当天 0 点，可为负。
    /// 阶段即 HKCategoryValueSleepAnalysis 的 rawValue：0 卧床 1 未分类睡眠 2 清醒 3 核心 4 深睡 5 REM。
    func sleepSegments(day: Date, _ completion: @escaping ([(Int, Int, Int)]) -> Void) {
        let (start, end) = dayRange(day)
        let predicate = HKQuery.predicateForSamples(withStart: start, end: end, options: [])
        let query = HKSampleQuery(sampleType: HKCategoryType(.sleepAnalysis), predicate: predicate, limit: 500,
                                  sortDescriptors: [NSSortDescriptor(key: HKSampleSortIdentifierStartDate, ascending: true)]) { _, samples, _ in
            var out: [(Int, Int, Int)] = []
            for s in (samples as? [HKCategorySample]) ?? [] {
                let a = Int(s.startDate.timeIntervalSince(start) / 60)
                let b = Int(s.endDate.timeIntervalSince(start) / 60)
                if b > a { out.append((a, b, s.value)) }
            }
            completion(out)
        }
        store.execute(query)
    }

    /// 活动环：锻炼分钟数 + 站立达标小时数。
    func ring(day: Date, _ completion: @escaping (Int, Int) -> Void) {
        let (start, end) = dayRange(day)
        let predicate = HKQuery.predicateForSamples(withStart: start, end: end, options: [])
        let exQuery = HKStatisticsQuery(quantityType: HKQuantityType(.appleExerciseTime), quantitySamplePredicate: predicate,
                                        options: .cumulativeSum) { [weak self] _, result, _ in
            let ex = Int((result?.sumQuantity()?.doubleValue(for: .minute()) ?? 0).rounded())
            guard let self = self else { return }
            let standQuery = HKSampleQuery(sampleType: HKCategoryType(.appleStandHour), predicate: predicate,
                                           limit: 100, sortDescriptors: nil) { _, samples, _ in
                let stood = ((samples as? [HKCategorySample]) ?? [])
                    .filter { $0.value == HKCategoryValueAppleStandHour.stood.rawValue }.count
                completion(ex, stood)
            }
            self.store.execute(standQuery)
        }
        store.execute(exQuery)
    }
}
