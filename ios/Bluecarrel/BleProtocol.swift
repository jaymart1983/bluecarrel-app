import Combine
import CoreBluetooth
import CryptoKit
import Foundation

/// Bluecarrel Security v2 BLE GATT UUIDs — matches `bluecarrel-firmware` (`BleLink.cpp`)
/// and Android `BleClient.kt`.
enum BluecarrelBleUUID {
    static let service = CBUUID(string: "6f9f0a00-9b1d-4d1f-9f53-5b6b8b3d0f10")
    static let control = CBUUID(string: "6f9f0a01-9b1d-4d1f-9f53-5b6b8b3d0f10")
    static let dataIn = CBUUID(string: "6f9f0a02-9b1d-4d1f-9f53-5b6b8b3d0f10")
    static let status = CBUUID(string: "6f9f0a03-9b1d-4d1f-9f53-5b6b8b3d0f10")
    static let dataOut = CBUUID(string: "6f9f0a04-9b1d-4d1f-9f53-5b6b8b3d0f10")
}

/// Security v2 HMAC-SHA256 helper for `hello` session authentication.
enum BleSecurityV2 {
    static func computeHelloTag(secretKey: Data, nonceHex: String) -> String {
        let key = SymmetricKey(data: secretKey)
        let mac = HMAC<SHA256>.authenticationCode(for: Data(nonceHex.utf8), using: key)
        return mac.map { String(format: "%02x", $0) }.joined()
    }
}

@MainActor
final class ReaderBleManager: NSObject, ObservableObject {
    enum ConnectionState: String {
        case poweredOff = "Bluetooth Off"
        case idle = "Disconnected"
        case scanning = "Scanning for X4 Pro…"
        case connecting = "Connecting…"
        case connected = "Connected"
    }

    @Published var state: ConnectionState = .idle
    @Published var discoveredName: String?
    @Published var lastStatusJson: String = ""
    @Published var lastError: String?

    private var central: CBCentralManager?
    private var peripheral: CBPeripheral?
    private var controlChar: CBCharacteristic?
    private var statusChar: CBCharacteristic?

    override init() {
        super.init()
        central = CBCentralManager(delegate: self, queue: .main)
    }

    func startScan() {
        guard let central, central.state == .poweredOn else {
            state = .poweredOff
            lastError = "Turn on Bluetooth to connect to your X4 Pro."
            return
        }
        lastError = nil
        state = .scanning
        central.scanForPeripherals(withServices: [BluecarrelBleUUID.service], options: [
            CBCentralManagerScanOptionAllowDuplicatesKey: false
        ])
    }

    func disconnect() {
        central?.stopScan()
        if let peripheral {
            central?.cancelPeripheralConnection(peripheral)
        }
        self.peripheral = nil
        self.controlChar = nil
        self.statusChar = nil
        state = .idle
    }

    func sendControlJSON(_ payload: [String: Any]) {
        guard let peripheral, let controlChar,
              let data = try? JSONSerialization.data(withJSONObject: payload) else { return }
        peripheral.writeValue(data, for: controlChar, type: .withResponse)
    }
}

extension ReaderBleManager: CBCentralManagerDelegate {
    nonisolated func centralManagerDidUpdateState(_ central: CBCentralManager) {
        Task { @MainActor in
            if central.state != .poweredOn {
                self.state = .poweredOff
            } else if self.state == .poweredOff {
                self.state = .idle
            }
        }
    }

    nonisolated func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        Task { @MainActor in
            self.central?.stopScan()
            self.peripheral = peripheral
            self.discoveredName = peripheral.name ?? "Xteink X4 Pro"
            self.state = .connecting
            peripheral.delegate = self
            self.central?.connect(peripheral, options: nil)
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        Task { @MainActor in
            self.state = .connected
            peripheral.discoverServices([BluecarrelBleUUID.service])
        }
    }

    nonisolated func centralManager(
        _ central: CBCentralManager,
        didFailToConnect peripheral: CBPeripheral,
        error: Error?
    ) {
        Task { @MainActor in
            self.state = .idle
            self.lastError = error?.localizedDescription ?? "Connection failed"
        }
    }

    nonisolated func centralManager(
        _ central: CBCentralManager,
        didDisconnectPeripheral peripheral: CBPeripheral,
        error: Error?
    ) {
        Task { @MainActor in
            self.state = .idle
            if let error { self.lastError = error.localizedDescription }
        }
    }
}

extension ReaderBleManager: CBPeripheralDelegate {
    nonisolated func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard let services = peripheral.services else { return }
        for svc in services where svc.uuid == BluecarrelBleUUID.service {
            peripheral.discoverCharacteristics([
                BluecarrelBleUUID.control,
                BluecarrelBleUUID.dataIn,
                BluecarrelBleUUID.status,
                BluecarrelBleUUID.dataOut,
            ], for: svc)
        }
    }

    nonisolated func peripheral(
        _ peripheral: CBPeripheral,
        didDiscoverCharacteristicsFor service: CBService,
        error: Error?
    ) {
        Task { @MainActor in
            for ch in service.characteristics ?? [] {
                switch ch.uuid {
                case BluecarrelBleUUID.control:
                    self.controlChar = ch
                case BluecarrelBleUUID.status:
                    self.statusChar = ch
                    peripheral.setNotifyValue(true, for: ch)
                    peripheral.readValue(for: ch)
                default:
                    break
                }
            }
        }
    }

    nonisolated func peripheral(
        _ peripheral: CBPeripheral,
        didUpdateValueFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        guard characteristic.uuid == BluecarrelBleUUID.status,
              let data = characteristic.value,
              let text = String(data: data, encoding: .utf8) else { return }
        Task { @MainActor in
            self.lastStatusJson = text
        }
    }
}
