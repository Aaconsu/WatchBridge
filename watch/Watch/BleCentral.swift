import CoreBluetooth

protocol BleCentralDelegate: AnyObject {
    func bleDidUpdateState(_ name: String)
    func bleDidReceive(_ text: String)
    func bleSubscriberChanged()
}

/// 手表作为 BLE 中心（central）：扫描安卓手机广播的 GATT 服务，连接后订阅通知、写入数据。
/// 注意：watchOS 不支持 CBPeripheralManager 广播服务（外设角色不可用），所以必须由手表主动去连手机。
final class BleCentral: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate {
    static let serviceUUID = CBUUID(string: "7A21C000-3B6F-4C9D-9B4E-5A1E2F3A4B5C")
    /// 手表 → 手机（write without response）
    static let rxUUID = CBUUID(string: "7A21C001-3B6F-4C9D-9B4E-5A1E2F3A4B5C")
    /// 手机 → 手表（notify）
    static let txUUID = CBUUID(string: "7A21C002-3B6F-4C9D-9B4E-5A1E2F3A4B5C")

    weak var delegate: BleCentralDelegate?
    let localName = "Apple Watch"

    private var manager: CBCentralManager!
    private var peripheral: CBPeripheral?
    private var rxChar: CBCharacteristic?
    private var txChar: CBCharacteristic?
    private var wantRunning = false
    private var connecting = false
    private var subscribed = false
    private var pending: [Data] = []
    private var frameId = 0
    private var rxParts: [Int: [Int: Data]] = [:]
    private var payloadChunk = 20
    private var rescanScheduled = false

    override init() {
        super.init()
        manager = CBCentralManager(delegate: self, queue: nil)
    }

    var stateName: String {
        switch manager.state {
        case .poweredOn: return "已开启"
        case .poweredOff: return "蓝牙已关闭"
        case .unauthorized: return "未授权"
        case .unsupported: return "不支持"
        default: return "未就绪"
        }
    }

    var hasSubscriber: Bool { subscribed }

    func start() {
        wantRunning = true
        if manager.state == .poweredOn { startScan() }
    }

    func stop() {
        wantRunning = false
        pending.removeAll()
        connecting = false
        if let p = peripheral {
            if let tx = txChar { p.setNotifyValue(false, for: tx) }
            manager.cancelPeripheralConnection(p)
        }
        peripheral = nil
        rxChar = nil
        txChar = nil
        setSubscribed(false)
    }

    // MARK: - 扫描 / 连接

    private func startScan() {
        guard wantRunning, manager.state == .poweredOn, peripheral == nil, !connecting else { return }
        manager.scanForPeripherals(withServices: [BleCentral.serviceUUID],
                                   options: [CBCentralManagerScanOptionAllowDuplicatesKey: false])
    }

    private func scheduleRescan() {
        guard wantRunning, !rescanScheduled else { return }
        rescanScheduled = true
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.0) { [weak self] in
            guard let self = self else { return }
            self.rescanScheduled = false
            if self.wantRunning && self.peripheral == nil { self.startScan() }
        }
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        delegate?.bleDidUpdateState(stateName)
        if central.state == .poweredOn {
            if wantRunning { startScan() }
        } else {
            connecting = false
            if let p = peripheral {
                peripheral = nil
                rxChar = nil
                txChar = nil
                central.cancelPeripheralConnection(p)
            }
            setSubscribed(false)
        }
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
                        advertisementData: [String: Any], rssi RSSI: NSNumber) {
        guard wantRunning, self.peripheral == nil, !connecting else { return }
        connecting = true
        self.peripheral = peripheral
        peripheral.delegate = self
        central.stopScan()
        central.connect(peripheral, options: nil)
        // 连接超时保护：10 秒没连上就放弃，重新扫描
        DispatchQueue.main.asyncAfter(deadline: .now() + 10) { [weak self] in
            guard let self = self else { return }
            if self.connecting && self.peripheral === peripheral {
                self.connecting = false
                self.peripheral = nil
                central.cancelPeripheralConnection(peripheral)
                self.scheduleRescan()
            }
        }
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        connecting = false
        pending.removeAll()
        rxParts.removeAll()
        peripheral.discoverServices([BleCentral.serviceUUID])
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        // 超时保护已经清了状态、且新一轮扫描可能已经选中了别的 peripheral，旧回调不能把新状态抹掉
        guard self.peripheral === peripheral else { return }
        connecting = false
        self.peripheral = nil
        rxChar = nil
        txChar = nil
        scheduleRescan()
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        if self.peripheral === peripheral {
            connecting = false
            self.peripheral = nil
            rxChar = nil
            txChar = nil
            pending.removeAll()
            rxParts.removeAll()
            setSubscribed(false)
            scheduleRescan()
        }
    }

    // MARK: - 服务 / 特征发现

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard let svc = peripheral.services?.first(where: { $0.uuid == BleCentral.serviceUUID }) else {
            manager.cancelPeripheralConnection(peripheral)
            return
        }
        peripheral.discoverCharacteristics([BleCentral.rxUUID, BleCentral.txUUID], for: svc)
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        for c in service.characteristics ?? [] {
            if c.uuid == BleCentral.rxUUID { rxChar = c }
            else if c.uuid == BleCentral.txUUID { txChar = c }
        }
        guard rxChar != nil, let tx = txChar else {
            delegate?.bleDidUpdateState("服务特征缺失")
            manager.cancelPeripheralConnection(peripheral)
            return
        }
        // 协商后的单次写入上限；通知与写入共用 ATT MTU，告诉手机按同样尺寸分片
        let maxLen = peripheral.maximumWriteValueLength(for: .withoutResponse)
        payloadChunk = max(8, min(160, maxLen - 14))
        send("{\"cmd\":\"mtu\",\"m\":\(maxLen)}")
        peripheral.setNotifyValue(true, for: tx)
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        guard characteristic.uuid == BleCentral.txUUID else { return }
        if let err = error {
            delegate?.bleDidUpdateState("订阅失败: \(err.localizedDescription)")
            manager.cancelPeripheralConnection(peripheral)
            return
        }
        setSubscribed(characteristic.isNotifying)
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard characteristic.uuid == BleCentral.txUUID, let value = characteristic.value else { return }
        handleIncoming(value)
    }

    func peripheralIsReady(toSendWriteWithoutResponse peripheral: CBPeripheral) {
        flush()
    }

    private func setSubscribed(_ v: Bool) {
        if subscribed != v {
            subscribed = v
            delegate?.bleSubscriberChanged()
        }
    }

    // MARK: - 发送（自动分片）

    /// 协议 v2：短消息直接发；超过单帧上限按 payloadChunk 分片，帧格式 `~<id>:<序号>/<总数>:<数据>`。
    /// 未连接时直接丢弃：断开期间积压的历史消息在重连后补发没有意义，也避免队列无限增长。
    func send(_ text: String) {
        guard peripheral != nil, rxChar != nil else { return }
        let bytes = Data(text.utf8)
        let chunk = max(8, payloadChunk)
        if bytes.count <= chunk {
            pending.append(bytes)
            flush()
            return
        }
        let total = (bytes.count + chunk - 1) / chunk
        frameId = frameId % 200 + 1
        let id = frameId
        for i in 0..<total {
            let from = bytes.startIndex + i * chunk
            let to = min(bytes.endIndex, from + chunk)
            var frame = Data("~\(id):\(i)/\(total):".utf8)
            frame.append(bytes[from..<to])
            pending.append(frame)
        }
        flush()
    }

    private func flush() {
        guard let p = peripheral, let rx = rxChar else { return }
        while !pending.isEmpty {
            // 系统发送缓冲满时返回 false，等 peripheralIsReady 回调后再发
            if !p.canSendWriteWithoutResponse { return }
            let frame = pending[0]
            p.writeValue(frame, for: rx, type: .withoutResponse)
            pending.removeFirst()
        }
    }

    // MARK: - 接收（分片重组）

    private func handleIncoming(_ data: Data) {
        guard !data.isEmpty else { return }
        if data[data.startIndex] != UInt8(ascii: "~") {
            if let text = String(data: data, encoding: .utf8) {
                delegate?.bleDidReceive(text)
            }
            return
        }
        let bytes = [UInt8](data)
        guard let c1 = bytes.firstIndex(of: UInt8(ascii: ":")) else { return }
        guard let c2 = bytes[(c1 + 1)...].firstIndex(of: UInt8(ascii: ":")), c2 + 1 < bytes.count else { return }
        let idText = String(bytes: bytes[1..<c1], encoding: .utf8) ?? ""
        let meta = String(bytes: bytes[(c1 + 1)..<c2], encoding: .utf8) ?? ""
        guard let id = Int(idText) else { return }
        let parts = meta.split(separator: "/")
        guard parts.count == 2, let index = Int(parts[0]), let total = Int(parts[1]), total > 0, total <= 200 else { return }
        var store = rxParts[id] ?? [:]
        store[index] = Data(bytes[(c2 + 1)...])
        if store.count == total {
            var whole = Data()
            for i in 0..<total { if let piece = store[i] { whole.append(piece) } }
            rxParts.removeValue(forKey: id)
            if let text = String(data: whole, encoding: .utf8) {
                delegate?.bleDidReceive(text)
            }
        } else {
            rxParts[id] = store
        }
    }
}
