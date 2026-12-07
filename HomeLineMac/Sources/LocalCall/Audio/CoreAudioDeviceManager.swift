import CoreAudio
import Foundation

@MainActor
public final class CoreAudioDeviceManager: ObservableObject {
    @Published public private(set) var inputDevices: [AudioDeviceItem] = []
    @Published public private(set) var outputDevices: [AudioDeviceItem] = []
    @Published public private(set) var defaultInputDeviceUID: String = ""
    @Published public private(set) var defaultOutputDeviceUID: String = ""

    public var onAudioHardwareChanged: (() -> Void)?

    private let halQueue = DispatchQueue(label: "com.localcall.mac.coreaudio.hal", qos: .utility)
    private var listenersInstalled = false
    private var hasCompletedInitialSnapshot = false
    private var hardwareChangeDebounceWork: DispatchWorkItem?
    private var devicesListenerBlock: AudioObjectPropertyListenerBlock?
    private var defaultOutListenerBlock: AudioObjectPropertyListenerBlock?
    private var defaultInListenerBlock: AudioObjectPropertyListenerBlock?

    public init() {}

    deinit {
        let systemObject = AudioObjectID(kAudioObjectSystemObject)
        if let block = devicesListenerBlock {
            var addr = AudioObjectPropertyAddress(
                mSelector: kAudioHardwarePropertyDevices,
                mScope: kAudioObjectPropertyScopeGlobal,
                mElement: kAudioObjectPropertyElementMain
            )
            AudioObjectRemovePropertyListenerBlock(systemObject, &addr, DispatchQueue.main, block)
        }
        if let block = defaultOutListenerBlock {
            var addr = AudioObjectPropertyAddress(
                mSelector: kAudioHardwarePropertyDefaultOutputDevice,
                mScope: kAudioObjectPropertyScopeGlobal,
                mElement: kAudioObjectPropertyElementMain
            )
            AudioObjectRemovePropertyListenerBlock(systemObject, &addr, DispatchQueue.main, block)
        }
        if let block = defaultInListenerBlock {
            var addr = AudioObjectPropertyAddress(
                mSelector: kAudioHardwarePropertyDefaultInputDevice,
                mScope: kAudioObjectPropertyScopeGlobal,
                mElement: kAudioObjectPropertyElementMain
            )
            AudioObjectRemovePropertyListenerBlock(systemObject, &addr, DispatchQueue.main, block)
        }
    }

    public func initializeAsync(preferredInputUID: String?, preferredOutputUID: String?) {
        refreshDevicesAsync { [weak self] in
            guard let self else { return }
            self.installListenersIfNeeded()
            if let preferredOut = preferredOutputUID, !preferredOut.isEmpty, preferredOut != self.defaultOutputDeviceUID {
                self.setDefaultOutputDevice(uid: preferredOut, notifyEngine: false)
            }
            if let preferredIn = preferredInputUID, !preferredIn.isEmpty, preferredIn != self.defaultInputDeviceUID {
                self.setDefaultInputDevice(uid: preferredIn, notifyEngine: false)
            }
        }
    }

    public func refreshDevices() {
        refreshDevicesAsync(completion: nil)
    }

    public func refreshDevicesAsync(completion: (() -> Void)? = nil) {
        halQueue.async { [weak self] in
            let snapshot = Self.queryAllDevicesSnapshot()
            DispatchQueue.main.async { [weak self] in
                guard let self else { return }
                let oldInputUids = Set(self.inputDevices.map(\.uid))
                let oldOutputUids = Set(self.outputDevices.map(\.uid))
                let oldDefaultIn = self.defaultInputDeviceUID
                let oldDefaultOut = self.defaultOutputDeviceUID
                let wasInitialized = self.hasCompletedInitialSnapshot
                self.hasCompletedInitialSnapshot = true

                self.inputDevices = snapshot.inputs
                self.outputDevices = snapshot.outputs
                self.defaultInputDeviceUID = snapshot.defaultInUID
                self.defaultOutputDeviceUID = snapshot.defaultOutUID

                let newInputUids = Set(snapshot.inputs.map(\.uid))
                let newOutputUids = Set(snapshot.outputs.map(\.uid))
                let physicalOrDefaultChanged = wasInitialized && (
                    oldInputUids != newInputUids ||
                    oldOutputUids != newOutputUids ||
                    oldDefaultIn != snapshot.defaultInUID ||
                    oldDefaultOut != snapshot.defaultOutUID
                )

                completion?()
                if physicalOrDefaultChanged {
                    self.scheduleDebouncedHardwareChangeNotification()
                }
            }
        }
    }

    private func scheduleDebouncedHardwareChangeNotification() {
        hardwareChangeDebounceWork?.cancel()
        let work = DispatchWorkItem { [weak self] in
            self?.onAudioHardwareChanged?()
        }
        hardwareChangeDebounceWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.35, execute: work)
    }

    @discardableResult
    public func setDefaultOutputDevice(uid: String, notifyEngine: Bool = true) -> Bool {
        guard let target = outputDevices.first(where: { $0.uid == uid }) else { return false }
        let ok = Self.setDefaultDevice(id: target.id, selector: kAudioHardwarePropertyDefaultOutputDevice)
        if ok {
            defaultOutputDeviceUID = uid
            if notifyEngine {
                onAudioHardwareChanged?()
            }
        }
        return ok
    }

    @discardableResult
    public func setDefaultInputDevice(uid: String, notifyEngine: Bool = true) -> Bool {
        guard let target = inputDevices.first(where: { $0.uid == uid }) else { return false }
        let ok = Self.setDefaultDevice(id: target.id, selector: kAudioHardwarePropertyDefaultInputDevice)
        if ok {
            defaultInputDeviceUID = uid
            if notifyEngine {
                onAudioHardwareChanged?()
            }
        }
        return ok
    }

    private func installListenersIfNeeded() {
        guard !listenersInstalled else { return }
        listenersInstalled = true

        let systemObject = AudioObjectID(kAudioObjectSystemObject)

        var devicesAddr = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDevices,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        let devBlock: AudioObjectPropertyListenerBlock = { [weak self] _, _ in
            Task { @MainActor [weak self] in
                self?.refreshDevicesAsync()
            }
        }
        devicesListenerBlock = devBlock
        AudioObjectAddPropertyListenerBlock(systemObject, &devicesAddr, DispatchQueue.main, devBlock)

        var outAddr = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDefaultOutputDevice,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        let outBlock: AudioObjectPropertyListenerBlock = { [weak self] _, _ in
            Task { @MainActor [weak self] in
                self?.refreshDevicesAsync()
            }
        }
        defaultOutListenerBlock = outBlock
        AudioObjectAddPropertyListenerBlock(systemObject, &outAddr, DispatchQueue.main, outBlock)

        var inAddr = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDefaultInputDevice,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        let inBlock: AudioObjectPropertyListenerBlock = { [weak self] _, _ in
            Task { @MainActor [weak self] in
                self?.refreshDevicesAsync()
            }
        }
        defaultInListenerBlock = inBlock
        AudioObjectAddPropertyListenerBlock(systemObject, &inAddr, DispatchQueue.main, inBlock)
    }

    private struct DeviceSnapshot {
        let inputs: [AudioDeviceItem]
        let outputs: [AudioDeviceItem]
        let defaultInUID: String
        let defaultOutUID: String
    }

    nonisolated private static func queryAllDevicesSnapshot() -> DeviceSnapshot {
        let allIds = fetchAllDeviceIDs()
        var inputs: [AudioDeviceItem] = []
        var outputs: [AudioDeviceItem] = []

        for devId in allIds {
            guard let name = fetchStringProperty(devId, selector: kAudioObjectPropertyName),
                  let uid = fetchStringProperty(devId, selector: kAudioDevicePropertyDeviceUID)
            else { continue }

            let transport = fetchUInt32Property(devId, selector: kAudioDevicePropertyTransportType) ?? 0
            // Ignore transient VoiceProcessingIO aggregate devices created internally by AVAudioEngine
            if Self.isTransientVoiceProcessingDevice(uid: uid, name: name, transport: transport) {
                continue
            }

            let hasInput = hasStreams(devId, scope: kAudioObjectPropertyScopeInput)
            let hasOutput = hasStreams(devId, scope: kAudioObjectPropertyScopeOutput)
            let isBt = transport == kAudioDeviceTransportTypeBluetooth ||
                transport == kAudioDeviceTransportTypeBluetoothLE

            let item = AudioDeviceItem(
                id: devId,
                uid: uid,
                name: name,
                isInput: hasInput,
                isOutput: hasOutput,
                isBluetooth: isBt
            )
            if hasInput { inputs.append(item) }
            if hasOutput { outputs.append(item) }
        }

        let defInUID = fetchDefaultDeviceID(selector: kAudioHardwarePropertyDefaultInputDevice)
            .flatMap { devId -> String? in
                guard let uid = fetchStringProperty(devId, selector: kAudioDevicePropertyDeviceUID) else { return nil }
                let name = fetchStringProperty(devId, selector: kAudioObjectPropertyName) ?? ""
                let transport = fetchUInt32Property(devId, selector: kAudioDevicePropertyTransportType) ?? 0
                return Self.isTransientVoiceProcessingDevice(uid: uid, name: name, transport: transport) ? nil : uid
            } ?? ""
        let defOutUID = fetchDefaultDeviceID(selector: kAudioHardwarePropertyDefaultOutputDevice)
            .flatMap { devId -> String? in
                guard let uid = fetchStringProperty(devId, selector: kAudioDevicePropertyDeviceUID) else { return nil }
                let name = fetchStringProperty(devId, selector: kAudioObjectPropertyName) ?? ""
                let transport = fetchUInt32Property(devId, selector: kAudioDevicePropertyTransportType) ?? 0
                return Self.isTransientVoiceProcessingDevice(uid: uid, name: name, transport: transport) ? nil : uid
            } ?? ""

        return DeviceSnapshot(inputs: inputs, outputs: outputs, defaultInUID: defInUID, defaultOutUID: defOutUID)
    }

    nonisolated public static func isTransientVoiceProcessingDevice(uid: String, name: String, transport: UInt32) -> Bool {
        if uid.hasPrefix("VPAUAggregateAudioDevice") || name.hasPrefix("VPAUAggregateAudioDevice") {
            return true
        }
        // 'grup' == kAudioDeviceTransportTypeAggregate when created as private/internal VP aggregate
        if transport == kAudioDeviceTransportTypeAggregate && uid.contains("VPAU") {
            return true
        }
        return false
    }

    nonisolated private static func fetchAllDeviceIDs() -> [AudioDeviceID] {
        var addr = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDevices,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        var size: UInt32 = 0
        guard AudioObjectGetPropertyDataSize(AudioObjectID(kAudioObjectSystemObject), &addr, 0, nil, &size) == noErr,
              size > 0
        else { return [] }
        let count = Int(size) / MemoryLayout<AudioDeviceID>.size
        var ids = [AudioDeviceID](repeating: 0, count: count)
        guard AudioObjectGetPropertyData(AudioObjectID(kAudioObjectSystemObject), &addr, 0, nil, &size, &ids) == noErr else {
            return []
        }
        return ids
    }

    nonisolated private static func fetchDefaultDeviceID(selector: AudioObjectPropertySelector) -> AudioDeviceID? {
        var addr = AudioObjectPropertyAddress(
            mSelector: selector,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        var devId: AudioDeviceID = 0
        var size = UInt32(MemoryLayout<AudioDeviceID>.size)
        guard AudioObjectGetPropertyData(AudioObjectID(kAudioObjectSystemObject), &addr, 0, nil, &size, &devId) == noErr else {
            return nil
        }
        return devId
    }

    nonisolated private static func setDefaultDevice(id: AudioDeviceID, selector: AudioObjectPropertySelector) -> Bool {
        var addr = AudioObjectPropertyAddress(
            mSelector: selector,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        var mutableId = id
        let size = UInt32(MemoryLayout<AudioDeviceID>.size)
        return AudioObjectSetPropertyData(AudioObjectID(kAudioObjectSystemObject), &addr, 0, nil, size, &mutableId) == noErr
    }

    nonisolated private static func hasStreams(_ deviceId: AudioDeviceID, scope: AudioObjectPropertyScope) -> Bool {
        var addr = AudioObjectPropertyAddress(
            mSelector: kAudioDevicePropertyStreams,
            mScope: scope,
            mElement: kAudioObjectPropertyElementMain
        )
        var size: UInt32 = 0
        guard AudioObjectGetPropertyDataSize(deviceId, &addr, 0, nil, &size) == noErr else {
            return false
        }
        return size > 0
    }

    nonisolated private static func fetchStringProperty(_ deviceId: AudioDeviceID, selector: AudioObjectPropertySelector) -> String? {
        var addr = AudioObjectPropertyAddress(
            mSelector: selector,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        var cfStr: Unmanaged<CFString>?
        var size = UInt32(MemoryLayout<Unmanaged<CFString>?>.size)
        guard AudioObjectGetPropertyData(deviceId, &addr, 0, nil, &size, &cfStr) == noErr,
              let value = cfStr?.takeRetainedValue()
        else { return nil }
        return value as String
    }

    nonisolated private static func fetchUInt32Property(_ deviceId: AudioDeviceID, selector: AudioObjectPropertySelector) -> UInt32? {
        var addr = AudioObjectPropertyAddress(
            mSelector: selector,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        var val: UInt32 = 0
        var size = UInt32(MemoryLayout<UInt32>.size)
        guard AudioObjectGetPropertyData(deviceId, &addr, 0, nil, &size, &val) == noErr else {
            return nil
        }
        return val
    }
}
