import CoreBluetooth

protocol BlePeripheralDelegate: AnyObject {
    func bleDidUpdateState(_ name: String)
    func bleDidReceive(_ text: String)
    func bleSubscriberChanged()
}

/// 手表作为 BLE 外设：广播一个服务，手机写入 RX，订阅 TX 收数据。
final class BlePeripheral: NSObject, CBPeripheralManagerDelegate {
    static let serviceUUID = CBUUID(string: "7A21C000-3B6F-4C9D-9B4E-5A1E2F3A4B5C")
    static let rxUUID = CBUUID(string: "7A21C001-3B6F-4C9D-9B4E-5A1E2F3A4B5C")
    static let txUUID = CBUUID(string: "7A21C002-3B6F-4C9D-9B4E-5A1E2F3A4B5C")

    weak var delegate: BlePeripheralDelegate?
    let localName: String

    private let manager: CBPeripheralManager
    private var tx: CBMutableCharacteristic?
    private var pending: [Data] = []
    private var advertising = false
    private var hadSubscriber = false

    override init() {
        let defaults = UserDefaults.standard
        var suffix = defaults.string(forKey: "nameSuffix") ?? ""
        if suffix.isEmpty {
            suffix = String(format: "%04X", UInt32.random(in: 0...0xFFFF))
            defaults.set(suffix, forKey: "nameSuffix")
        }
        localName = "WB-" + suffix
        manager = CBPeripheralManager(delegate: nil, queue: nil,
                                      options: [CBPeripheralManagerOptionRestoreIdentifierKey: "com.tom.watchbridge.peripheral"])
        super.init()
        manager.delegate = self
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

    var hasSubscriber: Bool { !(tx?.subscribedCentrals?.isEmpty ?? true) }

    func start() {
        if tx == nil {
            let rx = CBMutableCharacteristic(type: BlePeripheral.rxUUID, properties: [.write],
                                             value: nil, permissions: [.writeable])
            let txChar = CBMutableCharacteristic(type: BlePeripheral.txUUID, properties: [.notify],
                                                 value: nil, permissions: [.readable])
            tx = txChar
            let service = CBMutableService(type: BlePeripheral.serviceUUID, primary: true)
            service.characteristics = [rx, txChar]
            manager.add(service)
        }
        startAdvertising()
    }

    private func startAdvertising() {
        guard manager.state == .poweredOn, !advertising else { return }
        manager.startAdvertising([
            CBAdvertisementDataServiceUUIDsKey: [BlePeripheral.serviceUUID],
            CBAdvertisementDataLocalNameKey: localName
        ])
    }

    func stop() {
        manager.stopAdvertising()
        advertising = false
        if tx != nil {
            manager.removeAllServices()
            tx = nil
        }
        pending.removeAll()
    }

    /// 协议 v2：短消息直接发；超过 170 字节按 160 字节分片，帧格式 `~<id>:<序号>/<总数>:<数据>`。
    func send(_ text: String) {
        let bytes = Data(text.utf8)
        if bytes.count <= 170 {
            pending.append(bytes)
            flush()
            return
        }
        let chunk = 160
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

    private var frameId = 0
    private var rxParts: [Int: [Int: Data]] = [:]

    /// 收到手机写入的数据：可能是完整消息，也可能是分片。
    private func handleIncoming(_ data: Data) {
        guard !data.isEmpty else { return }
        if data[data.startIndex] != UInt8(ascii: "~") {
            if let text = String(data: data, encoding: .utf8) {
                delegate?.bleDidReceive(text)
            }
            return
        }
        // 解析 `~id:i/total:` 头
        let bytes = [UInt8](data)
        guard let c1 = bytes.firstIndex(of: UInt8(ascii: ":")) else { return }
        guard let c2 = bytes[(c1 + 1)...].firstIndex(of: UInt8(ascii: ":")) else { return }
        let idText = String(bytes: bytes[1..<c1], encoding: .utf8) ?? ""
        let meta = String(bytes: bytes[(c1 + 1)..<c2], encoding: .utf8) ?? ""
        guard let id = Int(idText) else { return }
        let parts = meta.split(separator: "/")
        guard parts.count == 2, let index = Int(parts[0]), let total = Int(parts[1]), total > 0 else { return }
        guard c2 + 1 < bytes.count else { return }   // 空数据帧直接丢弃，避免越界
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

    private func flush() {
        guard let tx = tx else { return }
        while !pending.isEmpty {
            // 返回 false 表示系统缓冲已满，等 peripheralManagerIsReady 回调后再发
            if !manager.updateValue(pending[0], on: tx, to: nil) { return }
            pending.removeFirst()
        }
    }

    // MARK: - CBPeripheralManagerDelegate

    func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        delegate?.bleDidUpdateState(stateName)
        if peripheral.state == .poweredOn {
            if tx != nil { startAdvertising() }
        } else {
            advertising = false
        }
    }

    func peripheralManagerDidStartAdvertising(_ peripheral: CBPeripheralManager, error: Error?) {
        advertising = (error == nil)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral,
                           didSubscribeTo characteristic: CBCharacteristic) {
        checkSubscribers()
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral,
                           didUnsubscribeFrom characteristic: CBCharacteristic) {
        checkSubscribers()
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
        for request in requests {
            if let value = request.value {
                handleIncoming(value)
            }
            peripheral.respond(to: request, withResult: .success)
        }
    }

    func peripheralManagerIsReady(toUpdateSubscribers peripheral: CBPeripheralManager) {
        flush()
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, willRestoreState dict: [String: Any]) {
        if let services = dict[CBPeripheralManagerRestoredStateServicesKey] as? [CBMutableService] {
            for service in services where service.uuid == BlePeripheral.serviceUUID {
                tx = service.characteristics?.first(where: { $0.uuid == BlePeripheral.txUUID }) as? CBMutableCharacteristic
            }
        }
        hadSubscriber = hasSubscriber
    }

    private func checkSubscribers() {
        let now = hasSubscriber
        if now != hadSubscriber {
            hadSubscriber = now
            delegate?.bleSubscriberChanged()
        }
    }
}
