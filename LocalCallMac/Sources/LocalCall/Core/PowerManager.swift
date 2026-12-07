import Foundation
import IOKit.ps
import IOKit.pwr_mgt
import os

@MainActor
public final class PowerManager {
    private let logger = Logger(subsystem: AppConstants.bundleIdentifier, category: "LocalCallPower")

    private var idleActivity: NSObjectProtocol?
    private var callActivity: NSObjectProtocol?
    private var callAssertionId: IOPMAssertionID = 0
    private var hasCallAssertion = false

    private var pluggedInAssertionId: IOPMAssertionID = 0
    private var hasPluggedInAssertion = false
    private var preventSleepWhilePluggedIn = false
    private var powerSourceRunLoopSource: CFRunLoopSource?

    public init() {}

    deinit {
        if hasCallAssertion {
            IOPMAssertionRelease(callAssertionId)
        }
        if hasPluggedInAssertion {
            IOPMAssertionRelease(pluggedInAssertionId)
        }
        if let callActivity {
            ProcessInfo.processInfo.endActivity(callActivity)
        }
        if let idleActivity {
            ProcessInfo.processInfo.endActivity(idleActivity)
        }
        if let src = powerSourceRunLoopSource {
            CFRunLoopRemoveSource(CFRunLoopGetMain(), src, .defaultMode)
        }
    }

    public func startIdleMode(preventSleepWhilePluggedIn: Bool) {
        self.preventSleepWhilePluggedIn = preventSleepWhilePluggedIn
        installPowerSourceObserverIfNeeded()
        enterIdleActivityIfNeeded()
        refreshPluggedInAssertion()
    }

    public func updatePreventSleepWhilePluggedIn(_ enabled: Bool) {
        preventSleepWhilePluggedIn = enabled
        refreshPluggedInAssertion()
    }

    public func beginCallAssertion() {
        if let idleActivity {
            ProcessInfo.processInfo.endActivity(idleActivity)
            self.idleActivity = nil
        }

        if callActivity == nil {
            callActivity = ProcessInfo.processInfo.beginActivity(
                options: [.userInitiated, .idleSystemSleepDisabled],
                reason: "Active HomeLine voice call"
            )
        }

        if !hasCallAssertion {
            var id: IOPMAssertionID = 0
            let status = IOPMAssertionCreateWithName(
                kIOPMAssertionTypePreventUserIdleSystemSleep as CFString,
                IOPMAssertionLevel(kIOPMAssertionLevelOn),
                "HomeLine Active Voice Call" as CFString,
                &id
            )
            if status == kIOReturnSuccess {
                callAssertionId = id
                hasCallAssertion = true
            }
        }
        logger.info("Power assertion: CALL_ACTIVE (IOPMAssertion=\(self.hasCallAssertion, privacy: .public), sleepDisabled=true)")
    }

    public func endCallAssertion() {
        if hasCallAssertion {
            IOPMAssertionRelease(callAssertionId)
            callAssertionId = 0
            hasCallAssertion = false
        }
        if let callActivity {
            ProcessInfo.processInfo.endActivity(callActivity)
            self.callActivity = nil
        }
        enterIdleActivityIfNeeded()
        refreshPluggedInAssertion()
        logger.info("Power assertion: IDLE (callAssertion=false, AppNapEligible=true)")
    }

    private func enterIdleActivityIfNeeded() {
        if idleActivity == nil && !hasCallAssertion {
            // .background keeps App Nap enabled while idle; NWListener & DispatchSource stay kernel-driven.
            idleActivity = ProcessInfo.processInfo.beginActivity(
                options: .background,
                reason: "HomeLine background WiFi reachability"
            )
        }
    }

    private func refreshPluggedInAssertion() {
        let onAC = !DiscoveryManager.isRunningOnBattery()
        let shouldHold = preventSleepWhilePluggedIn && onAC

        if shouldHold && !hasPluggedInAssertion {
            var id: IOPMAssertionID = 0
            let status = IOPMAssertionCreateWithName(
                kIOPMAssertionTypePreventUserIdleSystemSleep as CFString,
                IOPMAssertionLevel(kIOPMAssertionLevelOn),
                "HomeLine Prevent Sleep While Plugged In" as CFString,
                &id
            )
            if status == kIOReturnSuccess {
                pluggedInAssertionId = id
                hasPluggedInAssertion = true
                logger.info("Power assertion: AC_KEEP_AWAKE=true")
            }
        } else if !shouldHold && hasPluggedInAssertion {
            IOPMAssertionRelease(pluggedInAssertionId)
            pluggedInAssertionId = 0
            hasPluggedInAssertion = false
            logger.info("Power assertion: AC_KEEP_AWAKE=false")
        }
    }

    private func installPowerSourceObserverIfNeeded() {
        guard powerSourceRunLoopSource == nil else { return }
        let unmanaged = Unmanaged.passUnretained(self).toOpaque()
        if let src = IOPSNotificationCreateRunLoopSource({ context in
            guard let context else { return }
            let mgr = Unmanaged<PowerManager>.fromOpaque(context).takeUnretainedValue()
            Task { @MainActor in
                mgr.refreshPluggedInAssertion()
            }
        }, unmanaged)?.takeRetainedValue() {
            powerSourceRunLoopSource = src
            CFRunLoopAddSource(CFRunLoopGetMain(), src, .defaultMode)
        }
    }
}
