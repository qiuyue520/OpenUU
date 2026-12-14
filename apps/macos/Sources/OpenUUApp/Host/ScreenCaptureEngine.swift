import CoreGraphics
import CoreMedia
import CoreVideo
import Foundation
@preconcurrency import ScreenCaptureKit
import VideoToolbox

enum StreamNetworkTier: String, Sendable {
    case lan = "lan"
    case wanDirect = "wan_direct"
    case wanRelay = "wan_relay"

    var prefersHEVC: Bool {
        self != .lan
    }

    var label: String {
        switch self {
        case .lan: return L10n.t("tier.lan")
        case .wanDirect: return L10n.t("tier.wan_direct")
        case .wanRelay: return L10n.t("tier.wan_relay")
        }
    }
}

enum StreamQualityMode: UInt32, CaseIterable, Identifiable, Sendable, Equatable {
    case auto = 0
    case high = 1
    case balanced = 2
    case smooth = 3
    case low = 4
    case ultra = 5
    case original = 6

    var id: UInt32 { rawValue }

    var shortLabel: String {
        switch self {
        case .auto: return L10n.t("quality.auto")
        case .high: return L10n.t("quality.high")
        case .balanced: return L10n.t("quality.balanced")
        case .smooth: return L10n.t("quality.smooth")
        case .low: return L10n.t("quality.low")
        case .ultra: return L10n.t("quality.ultra")
        case .original: return L10n.t("quality.original")
        }
    }

    var detailLabel: String {
        switch self {
        case .auto: return L10n.t("quality.auto.detail")
        case .high: return L10n.t("quality.high.detail")
        case .balanced: return L10n.t("quality.balanced.detail")
        case .smooth: return L10n.t("quality.smooth.detail")
        case .low: return L10n.t("quality.low.detail")
        case .ultra: return L10n.t("quality.ultra.detail")
        case .original: return L10n.t("quality.original.detail")
        }
    }
}

struct ClientStreamQualityConfig: Sendable, Equatable {
    var mode: StreamQualityMode = .auto
    var maxLongEdge: Int = 0
    var maxFPS: Int = 0
    var maxBitrateKbps: Int = 0
    var preferHEVC: Bool = false
    var hevcUnsupported: Bool = false

    static let `default` = ClientStreamQualityConfig()
}

/// Captures a single macOS window via ScreenCaptureKit and hardware-encodes frames via VideoToolbox (H.264 / HEVC Annex-B).
final class ScreenCaptureEngine: NSObject, SCStreamOutput, SCStreamDelegate, @unchecked Sendable {
    private struct SendableSampleBuffer: @unchecked Sendable {
        let value: CMSampleBuffer
    }
    private var stream: SCStream?
    private var compressionSession: VTCompressionSession?
    private var encoderCache: [String: VTCompressionSession] = [:]
    private var activeEncoderWidth: Int32 = 0
    private var activeEncoderHeight: Int32 = 0
    private let captureQueue = DispatchQueue(label: "ren.onekb.openuu.capture", qos: .userInteractive)
    private var targetWindowID: UInt32 = 0
    /// Always reports the 2x Retina logical-equivalent dimensions in packet headers so the Client window
    /// never resizes or shifts mouse coordinates when internal capture resolution scales down during video motion.
    private var encodedWidth: UInt16 = 0
    private var encodedHeight: UInt16 = 0
    private var forceNextKeyframe = true
    private var currentFilter: SCContentFilter?
    private var currentConfig: SCStreamConfiguration?
    private var currentFPS: Int = 60
    private var lastTrackedSize: CGSize = .zero
    private(set) var isFloatingPopover: Bool = false
    private var streamPaused: Bool = false
    private var isNativeMenuPopover: Bool = false
    private var hasDetectedAlphaTrim: Bool = false
    private var captureScaleFactor: CGFloat = 2.0
    var dynamicResolutionEnabled: Bool = true
    var networkTier: StreamNetworkTier = .lan
    var linkRTTMs: UInt32 = 0
    var clientQuality: ClientStreamQualityConfig = .default
    private var congestionLevel: Int = 0
    private var congestionDecayWorkItem: DispatchWorkItem?
    private var relayRampCapBps: Int?
    private var relayRampWorkItem: DispatchWorkItem?
    private var lastCongestionKeyframeTime: CFTimeInterval = 0
    private var deferredCongestionKeyframeWorkItem: DispatchWorkItem?
    private var activeEncoderUsingHEVC: Bool = false
    private var pixelCropRect: (x: Int, y: Int, w: Int, h: Int)?
    private var croppedPixelBuffer: CVPixelBuffer?
    private var lastEncodedPixelBuffer: CVPixelBuffer?
    private var lastEncodedPTS: CMTime = .invalid
    private var encodedFrameCount: UInt64 = 0
    private var resizeDropBudget: Int = 0
    private var expectedCaptureWidth: Int = 0
    private var expectedCaptureHeight: Int = 0
    private var idleRefineWorkItem: DispatchWorkItem?

    var onEncodedFrame: ((_ codec: UInt8, _ flags: UInt8, _ windowID: UInt32, _ ptsUS: UInt64, _ width: UInt16, _ height: UInt16, _ data: Data) -> Void)?
    var onContentInsetDetected: ((_ windowID: UInt32, _ insetOrigin: CGPoint, _ croppedLogicalSize: CGSize) -> Void)?
    var onStreamStopped: ((_ windowID: UInt32, _ errorDescription: String) -> Void)?

    /// Ensures small floating popovers/context menus meet hardware H.264/HEVC encoder & decoder minimum dimensions.
    private static func ensureMinimumEncodeDimensions(width: Int, height: Int, isPopover: Bool) -> (w: Int, h: Int) {
        var w = max(2, width & ~1)
        var h = max(2, height & ~1)
        if isPopover && (w < 128 || h < 128) {
            let scale = max(128.0 / CGFloat(w), 128.0 / CGFloat(h))
            w = max(128, Int(ceil(CGFloat(w) * scale)) & ~1)
            h = max(128, Int(ceil(CGFloat(h) * scale)) & ~1)
        }
        return (w, h)
    }

    /// Computes steady, non-oscillating pixel dimensions for capture & H.264/HEVC encoding.
    /// Preserves native 2x Retina / 1x physical backing resolution up to clean tier & client-quality budgets.
    private func effectiveEncodeDimensions(for logicalSize: CGSize) -> (w: Int, h: Int) {
        let baseScale = max(1.0, captureScaleFactor)
        let nativeW = max(2.0, logicalSize.width * baseScale)
        let nativeH = max(2.0, logicalSize.height * baseScale)

        let rawW: Int
        let rawH: Int
        if isFloatingPopover {
            rawW = max(2, Int(nativeW.rounded()) & ~1)
            rawH = max(2, Int(nativeH.rounded()) & ~1)
        } else {
            var targetMaxPx: CGFloat
            if dynamicResolutionEnabled {
                switch networkTier {
                case .lan:
                    targetMaxPx = 3200.0
                case .wanDirect:
                    if linkRTTMs >= 140 || congestionLevel >= 2 {
                        targetMaxPx = 1280.0
                    } else if linkRTTMs >= 65 || congestionLevel == 1 {
                        targetMaxPx = 1600.0
                    } else {
                        targetMaxPx = 2560.0
                    }
                case .wanRelay:
                    // Crisp desktop/mobile text clarity under 10 Mbps relay cap (9.5 Mbps video budget):
                    // 1080p (1920px) normally, 1600px on mild congestion/RTT, 1280px on heavy congestion.
                    if linkRTTMs >= 260 || congestionLevel >= 2 {
                        targetMaxPx = 1280.0
                    } else if linkRTTMs >= 160 || congestionLevel >= 1 {
                        targetMaxPx = 1600.0
                    } else {
                        targetMaxPx = 1920.0
                    }
                }
            } else {
                targetMaxPx = switch networkTier {
                case .wanRelay: 2560.0
                case .lan, .wanDirect: 3840.0
                }
            }

            switch clientQuality.mode {
            case .auto:
                if congestionLevel >= 2 {
                    targetMaxPx = min(targetMaxPx, 1280.0)
                } else if congestionLevel == 1 {
                    targetMaxPx = min(targetMaxPx, 1600.0)
                }
            case .high:
                targetMaxPx = max(targetMaxPx, networkTier == .lan ? 3200.0 : 2560.0)
            case .ultra:
                targetMaxPx = max(targetMaxPx, 3840.0)
            case .original:
                targetMaxPx = max(targetMaxPx, max(nativeW, nativeH))
            case .balanced:
                targetMaxPx = min(targetMaxPx, 1920.0)
            case .smooth:
                targetMaxPx = min(targetMaxPx, 1280.0)
            case .low:
                targetMaxPx = min(targetMaxPx, 960.0)
            }

            if clientQuality.maxLongEdge > 0 {
                targetMaxPx = min(targetMaxPx, CGFloat(max(640, clientQuality.maxLongEdge)))
            }

            let maxNativeEdge = max(1.0, max(nativeW, nativeH))
            if maxNativeEdge > targetMaxPx {
                let scale = targetMaxPx / maxNativeEdge
                rawW = max(2, Int((nativeW * scale).rounded()) & ~1)
                rawH = max(2, Int((nativeH * scale).rounded()) & ~1)
            } else {
                rawW = max(2, Int(nativeW.rounded()) & ~1)
                rawH = max(2, Int(nativeH.rounded()) & ~1)
            }
        }
        return Self.ensureMinimumEncodeDimensions(width: rawW, height: rawH, isPopover: isFloatingPopover)
    }

    private func effectiveTargetFPS(baseFPS: Int) -> Int {
        let requestedFPS = max(15, min(144, clientQuality.maxFPS > 0 ? clientQuality.maxFPS : baseFPS))
        var tierCap: Int
        switch networkTier {
        case .lan:
            tierCap = requestedFPS
        case .wanDirect:
            let cap = (linkRTTMs >= 95 || congestionLevel >= 1) ? 30 : 45
            tierCap = min(cap, requestedFPS)
        case .wanRelay:
            let cap: Int
            if linkRTTMs >= 250 || congestionLevel >= 2 {
                cap = 18
            } else if linkRTTMs >= 160 || congestionLevel >= 1 {
                cap = 22
            } else if linkRTTMs >= 110 {
                cap = 26
            } else {
                cap = 30
            }
            tierCap = min(cap, requestedFPS)
        }

        // Older clients send maxFPS=0, so retain their quality-mode frame-rate caps.
        if clientQuality.maxFPS <= 0 {
            switch clientQuality.mode {
            case .auto:
                if congestionLevel >= 2 { tierCap = min(tierCap, 24) }
            case .high, .ultra, .original:
                break
            case .balanced:
                tierCap = min(tierCap, 45)
            case .smooth:
                tierCap = min(tierCap, 30)
            case .low:
                tierCap = min(tierCap, 24)
            }
        }
        return max(15, tierCap)
    }

    func startCapture(
        window: SCWindow,
        fps: Int = 60,
        scaleFactor: CGFloat = 2.0,
        treatAsFloatingPopover: Bool? = nil
    ) async throws {
        await stopCapture()
        // Build filter first so we can read the window's true backing `pointPixelScale` (1.0 on 1x Mac mini
        // external monitors, 2.0 on Retina displays) instead of assuming 2.0 and mismatching buffer dimensions!
        let filter = SCContentFilter(desktopIndependentWindow: window)
        let filterScale = CGFloat(max(1.0, filter.pointPixelScale))

        self.targetWindowID = window.windowID
        self.currentFPS = fps
        self.isFloatingPopover = treatAsFloatingPopover ?? (window.windowLayer > 0)
        // Native macOS context/popup menus (`NSMenu`, `kCGPopUpMenuWindowLevel` == 101) use `NSVisualEffectView`
        // (`CABackdropLayer`) without custom outer transparent shadow margins. Capturing them with
        // `shouldBeOpaque = true` ensures ScreenCaptureKit renders an opaque system menu material in both
        // Light Mode and Dark Mode instead of leaving the backdrop transparent black!
        self.isNativeMenuPopover = self.isFloatingPopover && (window.windowLayer >= 100)
        self.hasDetectedAlphaTrim = isNativeMenuPopover
        self.pixelCropRect = nil
        self.croppedPixelBuffer = nil
        self.lastEncodedPixelBuffer = nil
        self.lastEncodedPTS = .invalid
        self.encodedFrameCount = 0
        self.resizeDropBudget = 0
        self.captureScaleFactor = min(scaleFactor, max(1.0, filterScale))
        self.lastTrackedSize = window.frame.size

        // Wire headers always carry 2x Retina-equivalent logical dimensions so Clients compute `logical = header / 2`.
        let reportedW = max(2, Int(window.frame.width * 2.0) & ~1)
        let reportedH = max(2, Int(window.frame.height * 2.0) & ~1)
        self.encodedWidth = UInt16(reportedW)
        self.encodedHeight = UInt16(reportedH)
        self.forceNextKeyframe = true

        let (encW, encH) = effectiveEncodeDimensions(for: window.frame.size)
        self.expectedCaptureWidth = encW
        self.expectedCaptureHeight = encH
        beginRelaySlowStartIfNeeded()
        try activateEncoder(width: Int32(encW), height: Int32(encH), fps: fps)

        let effFPS = effectiveTargetFPS(baseFPS: fps)
        let useBGRA = isFloatingPopover && !isNativeMenuPopover
        let config = SCStreamConfiguration()
        config.width = encW
        config.height = encH
        config.minimumFrameInterval = CMTime(value: 1, timescale: CMTimeScale(effFPS))
        // For custom floating popovers (`0 < windowLayer < 100`, e.g. WeChat emoji picker), use BGRA so we can
        // auto-trim transparent custom shadow margins! For native menus (`>= 100`) and normal windows, use `420f`.
        config.pixelFormat = useBGRA
            ? kCVPixelFormatType_32BGRA
            : kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
        Self.applyCanonicalSRGBStreamConfig(config, isBGRA: useBGRA)
        config.showsCursor = false
        config.queueDepth = 6
        config.scalesToFit = true
        if #available(macOS 14.0, *) {
            // Always force `.best` so ScreenCaptureKit samples from the crisp 2x Retina backing store instead of
            // dropping to 1x nominal resolution!
            config.captureResolution = .best
            config.ignoreShadowsDisplay = true
            config.ignoreShadowsSingleWindow = true
            config.ignoreGlobalClipDisplay = true
            config.ignoreGlobalClipSingleWindow = true
            // Keep opaque backing for normal windows and native `NSMenu` context menus; keep transparent
            // only for custom app popovers (`0 < windowLayer < 100`) until shadow-trim check completes.
            config.shouldBeOpaque = !useBGRA
            config.presenterOverlayPrivacyAlertSetting = .never
        }
        if #available(macOS 14.2, *) {
            // Each child window / Mini Program / floating popover is captured as its own independent stream by
            // `MultiWindowCaptureManager`, so never composite child windows into the parent window's backing frame.
            config.includeChildWindows = false
        }

        self.currentFilter = filter
        self.currentConfig = config

        let scStream = SCStream(filter: filter, configuration: config, delegate: self)
        try scStream.addStreamOutput(self, type: .screen, sampleHandlerQueue: captureQueue)
        captureQueue.sync {
            self.stream = scStream
        }
        do {
            try await scStream.startCapture()
        } catch {
            captureQueue.sync {
                if self.stream === scStream {
                    self.stream = nil
                }
            }
            throw error
        }

        scheduleInitialScreenshotFallbacks(scStream: scStream, filter: filter, config: config)
    }

    private func scheduleInitialScreenshotFallbacks(
        scStream: SCStream,
        filter: SCContentFilter,
        config: SCStreamConfiguration
    ) {
        // Guarantee an immediate IDR keyframe even when a newly opened window is completely static
        // (e.g. WeChat Image Viewer showing a still photo) or resides on another macOS Space where
        // SCStream may not push an initial damage frame until interacted with. Retry at 450ms in case
        // the window backing store was still initializing at 140ms.
        Task { [weak self] in
            for delayMs in [140, 450, 900] {
                try? await Task.sleep(for: .milliseconds(delayMs))
                guard let self else { return }
                let needsInitialFallback: Bool = self.captureQueue.sync {
                    self.stream === scStream && self.encodedFrameCount == 0
                }
                guard needsInitialFallback else { return }
                if let shotBuffer = try? await SCScreenshotManager.captureSampleBuffer(
                    contentFilter: filter,
                    configuration: config
                ) {
                    let wrapped = SendableSampleBuffer(value: shotBuffer)
                    self.captureQueue.async { [weak self] in
                        guard let self, self.stream === scStream, self.encodedFrameCount == 0 else { return }
                        self.forceNextKeyframe = true
                        self.encodeCapturedSampleBuffer(wrapped.value, ignoreIdleStatus: true)
                    }
                }
            }
        }
    }

    /// Captures an entire macOS display (Full Remote Desktop mode) using `SCContentFilter(display:excludingWindows:)`.
    func startDesktopCapture(
        display: SCDisplay,
        windowID: UInt32,
        fps: Int = 45,
        scaleFactor: CGFloat = 2.0,
        excludeInputHUDs: Bool = true
    ) async throws {
        await stopCapture()
        var excludedWindows: [SCWindow] = []
        if excludeInputHUDs,
           let content = try? await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: true) {
            excludedWindows = content.windows.filter { win in
                let bid = (win.owningApplication?.bundleIdentifier ?? "").lowercased()
                return bid.contains("cursoruiviewservice") ||
                    bid == "com.apple.textinputswitcher" ||
                    bid == "com.apple.textinputmenuagent" ||
                    bid.contains(".inputmethod.")
            }
        }
        let filter = SCContentFilter(display: display, excludingWindows: excludedWindows)
        let filterScale = CGFloat(max(1.0, filter.pointPixelScale))

        self.targetWindowID = windowID
        self.currentFPS = fps
        self.isFloatingPopover = false
        self.isNativeMenuPopover = false
        self.hasDetectedAlphaTrim = false
        self.pixelCropRect = nil
        self.croppedPixelBuffer = nil
        self.lastEncodedPixelBuffer = nil
        self.lastEncodedPTS = .invalid
        self.encodedFrameCount = 0
        self.resizeDropBudget = 0
        self.captureScaleFactor = min(scaleFactor, filterScale)
        let logicalSize = CGSize(width: CGFloat(display.width), height: CGFloat(display.height))
        self.lastTrackedSize = logicalSize

        let reportedW = max(2, Int(logicalSize.width * 2.0) & ~1)
        let reportedH = max(2, Int(logicalSize.height * 2.0) & ~1)
        self.encodedWidth = UInt16(reportedW)
        self.encodedHeight = UInt16(reportedH)
        self.forceNextKeyframe = true

        let (encW, encH) = effectiveEncodeDimensions(for: logicalSize)
        self.expectedCaptureWidth = encW
        self.expectedCaptureHeight = encH
        beginRelaySlowStartIfNeeded()
        try activateEncoder(width: Int32(encW), height: Int32(encH), fps: fps)

        let effFPS = effectiveTargetFPS(baseFPS: fps)
        let config = SCStreamConfiguration()
        config.width = encW
        config.height = encH
        config.minimumFrameInterval = CMTime(value: 1, timescale: CMTimeScale(effFPS))
        config.pixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
        Self.applyCanonicalSRGBStreamConfig(config, isBGRA: false)
        config.showsCursor = false
        config.queueDepth = 6
        config.scalesToFit = true
        if #available(macOS 14.0, *) {
            config.captureResolution = .best
            config.shouldBeOpaque = true
            config.presenterOverlayPrivacyAlertSetting = .never
        }

        self.currentFilter = filter
        self.currentConfig = config

        let scStream = SCStream(filter: filter, configuration: config, delegate: self)
        try scStream.addStreamOutput(self, type: .screen, sampleHandlerQueue: captureQueue)
        captureQueue.sync {
            self.stream = scStream
        }
        do {
            try await scStream.startCapture()
        } catch {
            captureQueue.sync {
                if self.stream === scStream {
                    self.stream = nil
                }
            }
            throw error
        }

        scheduleInitialScreenshotFallbacks(scStream: scStream, filter: filter, config: config)
    }

    func checkWindowSizeNow() {
        captureQueue.async { [weak self] in
            guard let self, self.targetWindowID != 0, !self.isFloatingPopover else { return }
            self.checkWindowSizeOnQueue(windowID: self.targetWindowID, fps: self.currentFPS)
        }
    }

    func updateWindowLogicalSize(_ logicalSize: CGSize) {
        captureQueue.async { [weak self] in
            guard let self else { return }
            self.handleDetectedWindowLogicalSize(logicalSize, fps: self.currentFPS)
        }
    }

    private func checkWindowSizeOnQueue(windowID: UInt32, fps: Int) {
        guard let infoList = CGWindowListCopyWindowInfo([.optionIncludingWindow], windowID) as? [[String: Any]],
              let info = infoList.first,
              let boundsDict = info[kCGWindowBounds as String] as? NSDictionary,
              let rect = CGRect(dictionaryRepresentation: boundsDict),
              rect.width >= 60, rect.height >= 60 else {
            return
        }
        handleDetectedWindowLogicalSize(rect.size, fps: fps)
    }

    private func handleDetectedWindowLogicalSize(_ newLogicalSize: CGSize, fps: Int, forceReconfigure: Bool = false) {
        let minW: CGFloat = isFloatingPopover ? 40 : 60
        let minH: CGFloat = isFloatingPopover ? 22 : 60
        guard newLogicalSize.width >= minW,
              newLogicalSize.height >= minH,
              let stream = self.stream,
              let cfg = self.currentConfig else {
            return
        }
        let sizeChanged = abs(newLogicalSize.width - self.lastTrackedSize.width) > 2 ||
                          abs(newLogicalSize.height - self.lastTrackedSize.height) > 2
        guard sizeChanged || forceReconfigure else { return }
        self.lastTrackedSize = newLogicalSize
        let reportedW = max(2, Int(newLogicalSize.width * 2.0) & ~1)
        let reportedH = max(2, Int(newLogicalSize.height * 2.0) & ~1)
        self.encodedWidth = UInt16(reportedW)
        self.encodedHeight = UInt16(reportedH)

        let (encW, encH) = effectiveEncodeDimensions(for: newLogicalSize)
        guard encW != Int(self.activeEncoderWidth) || encH != Int(self.activeEncoderHeight) ||
              encW != self.expectedCaptureWidth || encH != self.expectedCaptureHeight || forceReconfigure else { return }

        if isFloatingPopover {
            self.pixelCropRect = nil
            self.croppedPixelBuffer = nil
            self.hasDetectedAlphaTrim = isNativeMenuPopover
            self.resizeDropBudget = sizeChanged ? 6 : 0
        }
        self.expectedCaptureWidth = encW
        self.expectedCaptureHeight = encH
        self.forceNextKeyframe = true
        cfg.width = encW
        cfg.height = encH
        self.invalidateAllEncoders()
        try? self.activateEncoder(width: Int32(encW), height: Int32(encH), fps: fps)
        Task {
            try? await stream.updateConfiguration(cfg)
        }
    }

    func setDynamicResolutionEnabled(_ enabled: Bool) {
        captureQueue.async { [weak self] in
            guard let self, self.dynamicResolutionEnabled != enabled else { return }
            self.dynamicResolutionEnabled = enabled
            self.handleDetectedWindowLogicalSize(self.lastTrackedSize, fps: self.currentFPS, forceReconfigure: true)
        }
    }

    func setNetworkTier(_ tier: StreamNetworkTier, rttMs: UInt32 = 0) {
        captureQueue.async { [weak self] in
            guard let self else { return }
            let tierChanged = (self.networkTier != tier)
            let prevRttBucket = self.linkRTTMs >= 140 ? 2 : (self.linkRTTMs >= 65 ? 1 : 0)
            let nextRttBucket = rttMs >= 140 ? 2 : (rttMs >= 65 ? 1 : 0)
            self.networkTier = tier
            self.linkRTTMs = rttMs
            guard tierChanged || prevRttBucket != nextRttBucket else { return }
            self.reconcileLiveStreamParameters()
        }
    }

    func setClientQuality(_ quality: ClientStreamQualityConfig) {
        captureQueue.async { [weak self] in
            guard let self, self.clientQuality != quality else { return }
            self.clientQuality = quality
            self.reconcileLiveStreamParameters()
            self.requestKeyframeOnQueue()
        }
    }

    private func beginRelaySlowStartIfNeeded() {
        relayRampWorkItem?.cancel()
        relayRampWorkItem = nil
        guard networkTier == .wanRelay && !isFloatingPopover else {
            relayRampCapBps = nil
            return
        }
        // Gentle TCP slow-start ramp-up for relay sessions so the initial IDR + first frames
        // do not blow up a freshly woken 5G/TCP congestion window.
        relayRampCapBps = 2_000_000
        let stage1 = DispatchWorkItem { [weak self] in
            guard let self, self.networkTier == .wanRelay else { return }
            if self.congestionLevel == 0 {
                self.relayRampCapBps = 5_000_000
                self.reconcileLiveStreamParameters()
            }
            let stage2 = DispatchWorkItem { [weak self] in
                guard let self else { return }
                self.relayRampCapBps = 9_500_000
                self.relayRampWorkItem = nil
                self.reconcileLiveStreamParameters()
            }
            self.relayRampWorkItem = stage2
            self.captureQueue.asyncAfter(deadline: .now() + .milliseconds(2000), execute: stage2)
        }
        relayRampWorkItem = stage1
        captureQueue.asyncAfter(deadline: .now() + .milliseconds(1500), execute: stage1)
    }

    func handleCongestion() {
        captureQueue.async { [weak self] in
            guard let self else { return }
            let maxLevel = self.networkTier == .wanRelay ? 3 : 2
            if !self.isFloatingPopover && self.congestionLevel < maxLevel {
                self.congestionLevel += 1
                self.reconcileLiveStreamParameters()
            }
            self.congestionDecayWorkItem?.cancel()
            let decayItem = DispatchWorkItem { [weak self] in
                guard let self, self.congestionLevel > 0 else { return }
                self.congestionLevel = max(0, self.congestionLevel - 1)
                self.reconcileLiveStreamParameters()
            }
            self.congestionDecayWorkItem = decayItem
            let decayDelay: DispatchTimeInterval = self.networkTier == .wanRelay ? .seconds(10) : .seconds(8)
            self.captureQueue.asyncAfter(deadline: .now() + decayDelay, execute: decayItem)

            if self.networkTier == .wanRelay {
                // Coalesce recovery IDRs on TCP relay (at most 1 per 3s) to prevent IDR storms
                // from repeatedly saturating a collapsed TCP cwnd while never stranding the decoder.
                let now = CFAbsoluteTimeGetCurrent()
                let elapsed = now - self.lastCongestionKeyframeTime
                if elapsed >= 3.0 {
                    self.deferredCongestionKeyframeWorkItem?.cancel()
                    self.deferredCongestionKeyframeWorkItem = nil
                    self.lastCongestionKeyframeTime = now
                    self.requestKeyframeOnQueue()
                } else if self.deferredCongestionKeyframeWorkItem == nil {
                    let delayMs = max(200, Int(((3.0 - elapsed) * 1000.0).rounded()))
                    let deferred = DispatchWorkItem { [weak self] in
                        guard let self else { return }
                        self.deferredCongestionKeyframeWorkItem = nil
                        self.lastCongestionKeyframeTime = CFAbsoluteTimeGetCurrent()
                        self.requestKeyframeOnQueue()
                    }
                    self.deferredCongestionKeyframeWorkItem = deferred
                    self.captureQueue.asyncAfter(deadline: .now() + .milliseconds(delayMs), execute: deferred)
                }
            } else {
                self.requestKeyframeOnQueue()
            }
        }
    }

    private func reconcileLiveStreamParameters() {
        let effFPS = effectiveTargetFPS(baseFPS: currentFPS)
        if let cfg = currentConfig {
            cfg.minimumFrameInterval = CMTime(value: 1, timescale: CMTimeScale(effFPS))
        }
        let wantHEVC = !clientQuality.hevcUnsupported && !isFloatingPopover && (
            networkTier.prefersHEVC ||
            clientQuality.preferHEVC ||
            clientQuality.mode == .smooth ||
            clientQuality.mode == .low
        )
        let (encW, encH) = effectiveEncodeDimensions(for: lastTrackedSize)
        let dimsOrCodecChanged =
            encW != Int(activeEncoderWidth) ||
            encH != Int(activeEncoderHeight) ||
            wantHEVC != activeEncoderUsingHEVC

        if dimsOrCodecChanged {
            handleDetectedWindowLogicalSize(lastTrackedSize, fps: effFPS, forceReconfigure: true)
        } else {
            if let session = compressionSession, activeEncoderWidth > 0, activeEncoderHeight > 0 {
                applyDynamicBitrateProperties(
                    session: session,
                    width: activeEncoderWidth,
                    height: activeEncoderHeight,
                    fps: effFPS
                )
            }
            if let stream, let cfg = currentConfig {
                Task {
                    try? await stream.updateConfiguration(cfg)
                }
            }
        }
    }

    func setTargetFPS(_ fps: Int) {
        let clamped = max(20, min(144, fps))
        captureQueue.async { [weak self] in
            guard let self, self.currentFPS != clamped else { return }
            self.currentFPS = clamped
            let effFPS = self.effectiveTargetFPS(baseFPS: clamped)
            guard let stream = self.stream, let cfg = self.currentConfig else { return }
            cfg.minimumFrameInterval = CMTime(value: 1, timescale: CMTimeScale(effFPS))
            if let session = self.compressionSession, self.activeEncoderWidth > 0, self.activeEncoderHeight > 0 {
                self.applyDynamicBitrateProperties(
                    session: session,
                    width: self.activeEncoderWidth,
                    height: self.activeEncoderHeight,
                    fps: effFPS
                )
            }
            Task {
                try? await stream.updateConfiguration(cfg)
            }
        }
    }

    private func applyDynamicBitrateProperties(session: VTCompressionSession, width: Int32, height: Int32, fps: Int) {
        let targetBitrate = computeTargetBitrate(width: width, height: height, fps: fps)
        let burstMultiplier: Double = if networkTier == .wanRelay {
            1.15
        } else {
            1.6
        }
        let peakBytesPerSec = max(50_000, Int(Double(targetBitrate) / 8.0 * burstMultiplier))
        let dataRateLimits = [peakBytesPerSec as CFNumber, 1 as CFNumber] as CFArray
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_ExpectedFrameRate, value: fps as CFNumber)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_MaxKeyFrameInterval, value: (fps * 60) as CFNumber)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AverageBitRate, value: targetBitrate as CFNumber)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_DataRateLimits, value: dataRateLimits)
    }

    private func computeTargetBitrate(width: Int32, height: Int32, fps: Int) -> Int {
        let pixels = Int(width) * Int(height)
        let fpsFactor = Double(max(20, min(144, fps))) / 60.0
        var bps: Int
        switch networkTier {
        case .lan:
            let base60 = min(30_000_000, max(6_000_000, Int(Double(pixels) * 4.2)))
            bps = max(4_000_000, Int(Double(base60) * fpsFactor))
        case .wanDirect:
            let base45 = min(6_500_000, max(2_400_000, Int(Double(pixels) * 2.1)))
            bps = max(1_800_000, Int(Double(base45) * fpsFactor))
        case .wanRelay:
            let base30 = min(9_500_000, max(1_500_000, Int(Double(pixels) * 2.1)))
            bps = max(1_500_000, min(9_500_000, base30))
        }

        switch clientQuality.mode {
        case .auto:
            if networkTier == .wanRelay && linkRTTMs >= 260 {
                bps = min(bps, 1_200_000)
            } else if networkTier == .wanRelay && linkRTTMs >= 180 {
                bps = min(bps, 2_500_000)
            } else if networkTier == .wanRelay && linkRTTMs >= 120 {
                bps = min(bps, 5_000_000)
            } else if linkRTTMs >= 160 {
                bps = min(bps, 1_800_000)
            } else if networkTier == .wanRelay {
                bps = min(bps, 9_500_000)
            }
        case .high, .ultra, .original:
            let hiTarget = Int(Double(pixels) * (networkTier == .lan ? 4.2 : 2.3) * fpsFactor)
            let hiCap = switch networkTier {
            case .lan: 30_000_000
            case .wanDirect: 15_000_000
            case .wanRelay: 9_500_000
            }
            bps = min(hiCap, max(bps, hiTarget))
        case .balanced:
            let bal = max(1_200_000, Int(Double(pixels) * 1.85 * fpsFactor))
            bps = min(bps, min(3_600_000, bal))
        case .smooth:
            let sm = max(750_000, Int(Double(pixels) * 1.25 * fpsFactor))
            bps = min(bps, min(1_750_000, sm))
        case .low:
            let lo = max(450_000, Int(Double(pixels) * 0.90 * fpsFactor))
            bps = min(bps, min(920_000, lo))
        }

        if congestionLevel == 1 {
            bps = Int(Double(bps) * 0.78)
        } else if congestionLevel == 2 {
            bps = Int(Double(bps) * 0.58)
        } else if congestionLevel >= 3 {
            bps = Int(Double(bps) * 0.42)
        }

        if let rampCap = relayRampCapBps, networkTier == .wanRelay {
            bps = min(bps, rampCap)
        }

        if clientQuality.maxBitrateKbps > 0 {
            bps = min(bps, max(350_000, clientQuality.maxBitrateKbps * 1_000))
        }
        return max(networkTier == .wanRelay ? 280_000 : 350_000, bps)
    }

    nonisolated func stream(_ stream: SCStream, didStopWithError error: any Error) {
        captureQueue.async { [weak self] in
            guard let self, self.stream === stream else { return }
            self.stream = nil
            let winID = self.targetWindowID
            let desc = error.localizedDescription
            OpenUULogger.shared.warn("CAPTURE", "SCStream stopped win=\(winID) error=\(desc)")
            self.onStreamStopped?(winID, desc)
        }
    }

    deinit {
        invalidateAllEncoders()
    }

    private func invalidateAllEncoders() {
        for session in encoderCache.values {
            VTCompressionSessionInvalidate(session)
        }
        encoderCache.removeAll()
        compressionSession = nil
        activeEncoderWidth = 0
        activeEncoderHeight = 0
    }

    @discardableResult
    private func encodeFrame(
        session: VTCompressionSession,
        imageBuffer: CVPixelBuffer,
        presentationTimeStamp: CMTime,
        frameProperties: CFDictionary?
    ) -> OSStatus {
        VTCompressionSessionEncodeFrame(
            session,
            imageBuffer: imageBuffer,
            presentationTimeStamp: presentationTimeStamp,
            duration: .invalid,
            frameProperties: frameProperties,
            infoFlagsOut: nil
        ) { [weak self] status, _, sampleBuffer in
            guard status == noErr, let sampleBuffer, let self else { return }
            self.handleEncodedSampleBuffer(sampleBuffer)
        }
    }

    func setStreamPaused(_ paused: Bool) {
        captureQueue.async { [weak self] in
            guard let self else { return }
            let wasPaused = self.streamPaused
            self.streamPaused = paused
            if wasPaused && !paused {
                self.requestKeyframeOnQueue()
            }
        }
    }

    func requestKeyframe() {
        captureQueue.async { [weak self] in
            self?.requestKeyframeOnQueue()
        }
    }

    private func requestKeyframeOnQueue() {
        guard !self.streamPaused else { return }
        self.forceNextKeyframe = true
        // Static windows and right-click context menus stop emitting SCStream frames once painted (.idle).
        // Immediately re-encode the latest captured buffer as an IDR keyframe so newly attached client surfaces
        // render static menus and dialogs instantaneously without waiting for screen damage!
        if let session = self.compressionSession, let buf = self.lastEncodedPixelBuffer {
            self.forceNextKeyframe = false
            let baseSec = (self.lastEncodedPTS.isValid && self.lastEncodedPTS.timescale > 0)
                ? self.lastEncodedPTS.seconds
                : CFAbsoluteTimeGetCurrent()
            let nextPTS = CMTime(seconds: baseSec + 0.002, preferredTimescale: 1_000_000)
            self.lastEncodedPTS = nextPTS
            let props = [kVTEncodeFrameOptionKey_ForceKeyFrame: true] as CFDictionary
            self.encodeFrame(
                session: session,
                imageBuffer: buf,
                presentationTimeStamp: nextPTS,
                frameProperties: props
            )
        } else if let activeStream = self.stream,
                  let filter = self.currentFilter,
                  let cfg = self.currentConfig {
            // No frame has been delivered by SCStream yet (e.g. completely static Image Viewer): capture on demand!
            Task { [weak self] in
                guard let self,
                      let shotBuffer = try? await SCScreenshotManager.captureSampleBuffer(
                          contentFilter: filter,
                          configuration: cfg
                      ) else { return }
                let wrapped = SendableSampleBuffer(value: shotBuffer)
                self.captureQueue.async { [weak self] in
                    guard let self, self.stream === activeStream, self.lastEncodedPixelBuffer == nil else { return }
                    self.forceNextKeyframe = true
                    self.encodeCapturedSampleBuffer(wrapped.value, ignoreIdleStatus: true)
                }
            }
        }
    }

    func stopCapture() async {
        currentFilter = nil
        currentConfig = nil
        let activeStream: SCStream? = captureQueue.sync {
            let cur = self.stream
            self.stream = nil
            return cur
        }
        if let activeStream {
            try? await activeStream.stopCapture()
        }
        captureQueue.sync {
            self.congestionDecayWorkItem?.cancel()
            self.congestionDecayWorkItem = nil
            self.relayRampWorkItem?.cancel()
            self.relayRampWorkItem = nil
            self.relayRampCapBps = nil
            self.deferredCongestionKeyframeWorkItem?.cancel()
            self.deferredCongestionKeyframeWorkItem = nil
            self.lastCongestionKeyframeTime = 0
            self.congestionLevel = 0
            self.idleRefineWorkItem?.cancel()
            self.idleRefineWorkItem = nil
            self.lastEncodedPixelBuffer = nil
            self.croppedPixelBuffer = nil
            self.invalidateAllEncoders()
        }
    }

    private func activateEncoder(width: Int32, height: Int32, fps: Int, forceH264: Bool = false) throws {
        let effFPS = effectiveTargetFPS(baseFPS: fps)
        // Always prefer universally-compatible H.264 for compact floating popovers/context menus so small
        // menu dimensions never hit hardware HEVC minimum-dimension quirks on Apple Silicon or mobile decoders.
        let wantHEVC = !forceH264 && !clientQuality.hevcUnsupported && !isFloatingPopover && (
            networkTier.prefersHEVC ||
            clientQuality.preferHEVC ||
            clientQuality.mode == .smooth ||
            clientQuality.mode == .low
        )
        let codecTag = wantHEVC ? "hevc" : "h264"
        let key = "\(codecTag)-\(width)x\(height)"
        if let cached = encoderCache[key] {
            self.compressionSession = cached
            self.activeEncoderWidth = width
            self.activeEncoderHeight = height
            self.activeEncoderUsingHEVC = wantHEVC
            applyDynamicBitrateProperties(session: cached, width: width, height: height, fps: effFPS)
            return
        }

        var session: VTCompressionSession?
        let encoderSpec: [CFString: Any] = [
            kVTVideoEncoderSpecification_EnableHardwareAcceleratedVideoEncoder: true
        ]
        let preferredCodec: CMVideoCodecType = wantHEVC ? kCMVideoCodecType_HEVC : kCMVideoCodecType_H264
        var usingHEVC = wantHEVC

        var status = VTCompressionSessionCreate(
            allocator: kCFAllocatorDefault,
            width: width,
            height: height,
            codecType: preferredCodec,
            encoderSpecification: encoderSpec as CFDictionary,
            imageBufferAttributes: nil,
            compressedDataAllocator: nil,
            outputCallback: nil,
            refcon: nil,
            compressionSessionOut: &session
        )
        if status != noErr || session == nil {
            // Graceful fallback to H.264 if HEVC or hardware encoder is unavailable
            usingHEVC = false
            status = VTCompressionSessionCreate(
                allocator: kCFAllocatorDefault,
                width: width,
                height: height,
                codecType: kCMVideoCodecType_H264,
                encoderSpecification: nil,
                imageBufferAttributes: nil,
                compressedDataAllocator: nil,
                outputCallback: nil,
                refcon: nil,
                compressionSessionOut: &session
            )
        }
        guard status == noErr, let session else {
            throw NSError(domain: "OpenUUEncoder", code: Int(status))
        }

        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_RealTime, value: kCFBooleanTrue)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AllowFrameReordering, value: kCFBooleanFalse)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_MaxFrameDelayCount, value: 0 as CFNumber)
        // Explicitly signal canonical sRGB / ITU-R BT.709 colorimetry in H.264/HEVC SPS VUI so client decoders
        // never guess Rec.709 1.96-gamma or BT.601 on desktop UI content.
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_ColorPrimaries, value: kCVImageBufferColorPrimaries_ITU_R_709_2)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_TransferFunction, value: kCVImageBufferTransferFunction_sRGB)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_YCbCrMatrix, value: kCVImageBufferYCbCrMatrix_ITU_R_709_2)
        if usingHEVC {
            VTSessionSetProperty(session, key: kVTCompressionPropertyKey_ProfileLevel, value: kVTProfileLevel_HEVC_Main_AutoLevel)
        } else {
            VTSessionSetProperty(session, key: kVTCompressionPropertyKey_ProfileLevel, value: kVTProfileLevel_H264_High_AutoLevel)
        }
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_MaxKeyFrameIntervalDuration, value: 60.0 as CFNumber)
        applyDynamicBitrateProperties(session: session, width: width, height: height, fps: effFPS)
        VTCompressionSessionPrepareToEncodeFrames(session)
        let actualKey = "\(usingHEVC ? "hevc" : "h264")-\(width)x\(height)"
        encoderCache[actualKey] = session
        self.compressionSession = session
        self.activeEncoderWidth = width
        self.activeEncoderHeight = height
        self.activeEncoderUsingHEVC = usingHEVC
    }

    func stream(_ stream: SCStream, didOutputSampleBuffer sampleBuffer: CMSampleBuffer, of type: SCStreamOutputType) {
        guard type == .screen else { return }
        encodeCapturedSampleBuffer(sampleBuffer, ignoreIdleStatus: false)
    }

    private func encodeCapturedSampleBuffer(_ sampleBuffer: CMSampleBuffer, ignoreIdleStatus: Bool) {
        guard !streamPaused else { return }
        guard let imageBuffer = CMSampleBufferGetImageBuffer(sampleBuffer),
              compressionSession != nil else {
            return
        }
        let attachments = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, createIfNecessary: false) as? [[SCStreamFrameInfo: Any]]

        // Skip idle/unchanged frames (unless a keyframe was explicitly requested) to save CPU & LAN bandwidth.
        if !ignoreIdleStatus,
           !forceNextKeyframe,
           let statusRaw = attachments?.first?[.status] as? Int,
           let status = SCFrameStatus(rawValue: statusRaw),
           status == .idle {
            return
        }

        // Briefly skip pre-resize frames right after a dynamic popover resize (`resizeDropBudget > 0`),
        // but NEVER drop indefinitely on 1x external monitors where SCStream delivers native 1x buffers!
        if isFloatingPopover && resizeDropBudget > 0 && expectedCaptureWidth > 0 && expectedCaptureHeight > 0 {
            let bufW = CVPixelBufferGetWidth(imageBuffer)
            let bufH = CVPixelBufferGetHeight(imageBuffer)
            if abs(bufW - expectedCaptureWidth) > 2 || abs(bufH - expectedCaptureHeight) > 2 {
                resizeDropBudget -= 1
                return
            }
            resizeDropBudget = 0
        }

        // Skip 100% transparent empty popover shells (e.g. WeChat's idle `layer = 3` placeholder overlay whose
        // `kCGWindowAlpha` is 1.0 in WindowServer metadata while every BGRA pixel has `alpha == 0`), preventing
        // a blank `50×50` floating proxy window from spawning on the Client and intercepting clicks!
        if isFloatingPopover && !isNativeMenuPopover && !Self.hasVisibleBGRAPixels(imageBuffer) {
            return
        }

        // On the first frame of a custom floating popover (e.g. WeChat emoji picker / sticker preview / search dropdown),
        // auto-detect transparent custom-shadow padding via the BGRA alpha channel and crop directly!
        if isFloatingPopover && !hasDetectedAlphaTrim {
            hasDetectedAlphaTrim = true
            detectAndTrimTransparentShadowMargin(imageBuffer)
        }

        let bufferToEncode: CVPixelBuffer
        if let crop = pixelCropRect, let cropped = cropBGRAPixelBuffer(imageBuffer, crop: crop) {
            bufferToEncode = cropped
        } else {
            bufferToEncode = imageBuffer
        }
        Self.tagBufferWithCanonicalSRGB(bufferToEncode)

        let pts = CMSampleBufferGetPresentationTimeStamp(sampleBuffer)
        self.lastEncodedPixelBuffer = bufferToEncode
        self.lastEncodedPTS = pts
        let wasFirstFrame = (self.encodedFrameCount == 0)
        self.encodedFrameCount += 1

        guard var activeSession = compressionSession else { return }
        let wasForcedKeyframe = forceNextKeyframe
        var frameProps: CFDictionary?
        if forceNextKeyframe {
            forceNextKeyframe = false
            frameProps = [kVTEncodeFrameOptionKey_ForceKeyFrame: true] as CFDictionary
        }
        let encodeStatus = encodeFrame(
            session: activeSession,
            imageBuffer: bufferToEncode,
            presentationTimeStamp: pts,
            frameProperties: frameProps
        )
        if encodeStatus != noErr {
            invalidateAllEncoders()
            let fallbackW = max(128, activeEncoderWidth > 0 ? activeEncoderWidth : Int32(CVPixelBufferGetWidth(bufferToEncode) & ~1))
            let fallbackH = max(128, activeEncoderHeight > 0 ? activeEncoderHeight : Int32(CVPixelBufferGetHeight(bufferToEncode) & ~1))
            if (try? activateEncoder(width: fallbackW, height: fallbackH, fps: currentFPS, forceH264: true)) != nil,
               let retrySession = compressionSession {
                activeSession = retrySession
                let retryProps = (wasForcedKeyframe || wasFirstFrame)
                    ? ([kVTEncodeFrameOptionKey_ForceKeyFrame: true] as CFDictionary)
                    : nil
                encodeFrame(
                    session: activeSession,
                    imageBuffer: bufferToEncode,
                    presentationTimeStamp: pts,
                    frameProperties: retryProps
                )
            }
        }

        // For static floating popovers/context menus, proactively echo a second frame shortly after Frame #1
        // so mobile decoders with 1-frame DPB latency or async Surface creation always render immediately.
        if isFloatingPopover && wasFirstFrame {
            captureQueue.asyncAfter(deadline: .now() + .milliseconds(75)) { [weak self] in
                guard let self, self.encodedFrameCount == 1 else { return }
                self.requestKeyframe()
            }
        }

        // Schedule a single post-motion low-QP refinement P-frame 180ms after screen motion stops so text
        // snaps back to full Retina sharpness once fast scrolling/animation settles.
        if !isFloatingPopover {
            idleRefineWorkItem?.cancel()
            let item = DispatchWorkItem { [weak self] in
                guard let self,
                      let session = self.compressionSession,
                      let buf = self.lastEncodedPixelBuffer else { return }
                let baseSec = (self.lastEncodedPTS.isValid && self.lastEncodedPTS.timescale > 0)
                    ? self.lastEncodedPTS.seconds
                    : CFAbsoluteTimeGetCurrent()
                let nextPTS = CMTime(seconds: baseSec + 0.016, preferredTimescale: 1_000_000)
                self.lastEncodedPTS = nextPTS
                self.encodeFrame(
                    session: session,
                    imageBuffer: buf,
                    presentationTimeStamp: nextPTS,
                    frameProperties: nil
                )
            }
            idleRefineWorkItem = item
            captureQueue.asyncAfter(deadline: .now() + .milliseconds(180), execute: item)
        }
    }

    private static func hasVisibleBGRAPixels(_ pixelBuffer: CVPixelBuffer) -> Bool {
        guard CVPixelBufferGetPixelFormatType(pixelBuffer) == kCVPixelFormatType_32BGRA else {
            return true
        }
        CVPixelBufferLockBaseAddress(pixelBuffer, .readOnly)
        defer { CVPixelBufferUnlockBaseAddress(pixelBuffer, .readOnly) }
        guard let base = CVPixelBufferGetBaseAddress(pixelBuffer) else { return true }
        let w = CVPixelBufferGetWidth(pixelBuffer)
        let h = CVPixelBufferGetHeight(pixelBuffer)
        let bpr = CVPixelBufferGetBytesPerRow(pixelBuffer)
        guard w > 0, h > 0 else { return false }

        let ptr = base.assumingMemoryBound(to: UInt8.self)
        let stepX = max(1, w / 16)
        let stepY = max(1, h / 12)
        var y = stepY / 2
        while y < h {
            let row = y * bpr
            var x = stepX / 2
            while x < w {
                if ptr[row + x * 4 + 3] >= 16 {
                    return true
                }
                x += stepX
            }
            y += stepY
        }
        return false
    }

    private func detectAndTrimTransparentShadowMargin(_ pixelBuffer: CVPixelBuffer) {
        guard CVPixelBufferGetPixelFormatType(pixelBuffer) == kCVPixelFormatType_32BGRA else {
            return
        }
        CVPixelBufferLockBaseAddress(pixelBuffer, .readOnly)
        defer { CVPixelBufferUnlockBaseAddress(pixelBuffer, .readOnly) }

        guard let base = CVPixelBufferGetBaseAddress(pixelBuffer) else { return }
        let w = CVPixelBufferGetWidth(pixelBuffer)
        let h = CVPixelBufferGetHeight(pixelBuffer)
        let bpr = CVPixelBufferGetBytesPerRow(pixelBuffer)
        guard w > 40, h > 28 else { return }

        let ptr = base.assumingMemoryBound(to: UInt8.self)
        // Use alphaThreshold = 64 so transparent/soft-shadow outer margins (`alpha == 0..60`) are cleanly trimmed,
        // while semi-transparent vibrancy menus (`alpha ~ 170..230`) are never falsely cropped!
        let alphaThreshold: UInt8 = 64
        let midY = h / 2
        let midX = w / 2

        func alphaAt(_ x: Int, _ y: Int) -> UInt8 {
            ptr[y * bpr + x * 4 + 3]
        }

        var leftPx = 0
        while leftPx < w / 3 && alphaAt(leftPx, midY) < alphaThreshold { leftPx += 1 }
        var rightPx = 0
        while rightPx < w / 3 && alphaAt(w - 1 - rightPx, midY) < alphaThreshold { rightPx += 1 }
        var topPx = 0
        while topPx < h / 3 && alphaAt(midX, topPx) < alphaThreshold { topPx += 1 }
        var bottomPx = 0
        while bottomPx < h / 3 && alphaAt(midX, h - 1 - bottomPx) < alphaThreshold { bottomPx += 1 }

        // If there is NO custom outer shadow margin (`< 4px`) AND the interior is translucent (`alpha < 245`),
        // this popover uses macOS `CABackdropLayer` / `NSVisualEffectView` vibrancy — switch `shouldBeOpaque = true`
        // so ScreenCaptureKit composites an opaque system material backdrop!
        if max(leftPx, rightPx, topPx, bottomPx) < 4 {
            if alphaAt(midX, midY) < 245, let stream = self.stream, let cfg = self.currentConfig {
                if #available(macOS 14.0, *), !cfg.shouldBeOpaque {
                    cfg.shouldBeOpaque = true
                    self.forceNextKeyframe = true
                    Task {
                        try? await stream.updateConfiguration(cfg)
                    }
                }
            }
            return
        }

        let cropW = (w - leftPx - rightPx) & ~1
        let cropH = (h - topPx - bottomPx) & ~1
        guard cropW >= 40, cropH >= 24 else { return }

        // Compute true buffer-to-logical ratio directly from `w x h` vs `lastTrackedSize` so 1x and 2x monitors both match!
        let scaleX = lastTrackedSize.width > 1 ? (CGFloat(w) / lastTrackedSize.width) : max(1.0, captureScaleFactor)
        let scaleY = lastTrackedSize.height > 1 ? (CGFloat(h) / lastTrackedSize.height) : max(1.0, captureScaleFactor)
        let croppedLogicalW = CGFloat(cropW) / max(1.0, scaleX)
        let croppedLogicalH = CGFloat(cropH) / max(1.0, scaleY)

        self.pixelCropRect = (x: leftPx, y: topPx, w: cropW, h: cropH)
        self.encodedWidth = UInt16(max(2, Int(croppedLogicalW * 2.0) & ~1))
        self.encodedHeight = UInt16(max(2, Int(croppedLogicalH * 2.0) & ~1))
        self.forceNextKeyframe = true

        onContentInsetDetected?(
            targetWindowID,
            CGPoint(x: CGFloat(leftPx) / max(1.0, scaleX), y: CGFloat(topPx) / max(1.0, scaleY)),
            CGSize(width: croppedLogicalW, height: croppedLogicalH)
        )

        let (encW, encH) = Self.ensureMinimumEncodeDimensions(width: cropW, height: cropH, isPopover: true)
        invalidateAllEncoders()
        try? activateEncoder(width: Int32(encW), height: Int32(encH), fps: currentFPS)
    }

    private func cropBGRAPixelBuffer(_ src: CVPixelBuffer, crop: (x: Int, y: Int, w: Int, h: Int)) -> CVPixelBuffer? {
        guard CVPixelBufferGetPixelFormatType(src) == kCVPixelFormatType_32BGRA else { return nil }
        let srcW = CVPixelBufferGetWidth(src)
        let srcH = CVPixelBufferGetHeight(src)
        guard crop.x + crop.w <= srcW, crop.y + crop.h <= srcH else { return nil }

        if croppedPixelBuffer == nil ||
            CVPixelBufferGetWidth(croppedPixelBuffer!) != crop.w ||
            CVPixelBufferGetHeight(croppedPixelBuffer!) != crop.h {
            var newBuf: CVPixelBuffer?
            let attrs: [CFString: Any] = [
                kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary
            ]
            CVPixelBufferCreate(
                kCFAllocatorDefault,
                crop.w,
                crop.h,
                kCVPixelFormatType_32BGRA,
                attrs as CFDictionary,
                &newBuf
            )
            croppedPixelBuffer = newBuf
        }
        guard let dst = croppedPixelBuffer else { return nil }

        CVPixelBufferLockBaseAddress(src, .readOnly)
        CVPixelBufferLockBaseAddress(dst, [])
        defer {
            CVPixelBufferUnlockBaseAddress(dst, [])
            CVPixelBufferUnlockBaseAddress(src, .readOnly)
        }
        guard let srcBase = CVPixelBufferGetBaseAddress(src),
              let dstBase = CVPixelBufferGetBaseAddress(dst) else { return nil }

        let srcBPR = CVPixelBufferGetBytesPerRow(src)
        let dstBPR = CVPixelBufferGetBytesPerRow(dst)
        let rowBytes = crop.w * 4
        for row in 0..<crop.h {
            let srcPtr = srcBase.advanced(by: (crop.y + row) * srcBPR + crop.x * 4)
            let dstPtr = dstBase.advanced(by: row * dstBPR)
            memcpy(dstPtr, srcPtr, rowBytes)
        }
        CVBufferPropagateAttachments(src, dst)
        return dst
    }

    private static let sRGBColorSpace: CGColorSpace? = CGColorSpace(name: CGColorSpace.sRGB)

    private static func applyCanonicalSRGBStreamConfig(_ config: SCStreamConfiguration, isBGRA: Bool) {
        config.colorSpaceName = CGColorSpace.sRGB
        if !isBGRA {
            config.colorMatrix = kCVImageBufferYCbCrMatrix_ITU_R_709_2
        }
    }

    private static func tagBufferWithCanonicalSRGB(_ pixelBuffer: CVPixelBuffer) {
        let isBGRA = CVPixelBufferGetPixelFormatType(pixelBuffer) == kCVPixelFormatType_32BGRA
        CVBufferSetAttachment(
            pixelBuffer,
            kCVImageBufferColorPrimariesKey,
            kCVImageBufferColorPrimaries_ITU_R_709_2,
            .shouldPropagate
        )
        CVBufferSetAttachment(
            pixelBuffer,
            kCVImageBufferTransferFunctionKey,
            kCVImageBufferTransferFunction_sRGB,
            .shouldPropagate
        )
        if isBGRA {
            if let cs = sRGBColorSpace {
                CVBufferSetAttachment(pixelBuffer, kCVImageBufferCGColorSpaceKey, cs, .shouldPropagate)
            }
        } else {
            CVBufferSetAttachment(
                pixelBuffer,
                kCVImageBufferYCbCrMatrixKey,
                kCVImageBufferYCbCrMatrix_ITU_R_709_2,
                .shouldPropagate
            )
        }
    }

    private func handleEncodedSampleBuffer(_ sampleBuffer: CMSampleBuffer) {
        guard let dataBuffer = CMSampleBufferGetDataBuffer(sampleBuffer) else { return }

        var isKeyframe = false
        if let attachments = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, createIfNecessary: false) as? [[CFString: Any]],
           let first = attachments.first {
            let notSync = (first[kCMSampleAttachmentKey_NotSync] as? Bool) ?? false
            isKeyframe = !notSync
        }

        var annexB = Data()
        let startCode: [UInt8] = [0x00, 0x00, 0x00, 0x01]
        let formatDesc = CMSampleBufferGetFormatDescription(sampleBuffer)
        let isHEVC = formatDesc.map { CMFormatDescriptionGetMediaSubType($0) == kCMVideoCodecType_HEVC } ?? false

        // Prepend VPS/SPS/PPS (HEVC) or SPS/PPS (H.264) on keyframes so any freshly connected client can decode immediately.
        if isKeyframe, let formatDesc {
            var paramCount: Int = 0
            if isHEVC {
                CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(
                    formatDesc,
                    parameterSetIndex: 0,
                    parameterSetPointerOut: nil,
                    parameterSetSizeOut: nil,
                    parameterSetCountOut: &paramCount,
                    nalUnitHeaderLengthOut: nil
                )
                for idx in 0..<paramCount {
                    var ptr: UnsafePointer<UInt8>?
                    var size: Int = 0
                    if CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(
                        formatDesc,
                        parameterSetIndex: idx,
                        parameterSetPointerOut: &ptr,
                        parameterSetSizeOut: &size,
                        parameterSetCountOut: nil,
                        nalUnitHeaderLengthOut: nil
                    ) == noErr, let ptr {
                        annexB.append(contentsOf: startCode)
                        annexB.append(ptr, count: size)
                    }
                }
            } else {
                CMVideoFormatDescriptionGetH264ParameterSetAtIndex(
                    formatDesc,
                    parameterSetIndex: 0,
                    parameterSetPointerOut: nil,
                    parameterSetSizeOut: nil,
                    parameterSetCountOut: &paramCount,
                    nalUnitHeaderLengthOut: nil
                )
                for idx in 0..<paramCount {
                    var ptr: UnsafePointer<UInt8>?
                    var size: Int = 0
                    if CMVideoFormatDescriptionGetH264ParameterSetAtIndex(
                        formatDesc,
                        parameterSetIndex: idx,
                        parameterSetPointerOut: &ptr,
                        parameterSetSizeOut: &size,
                        parameterSetCountOut: nil,
                        nalUnitHeaderLengthOut: nil
                    ) == noErr, let ptr {
                        annexB.append(contentsOf: startCode)
                        annexB.append(ptr, count: size)
                    }
                }
            }
        }

        // Convert AVCC/HVCC length-prefixed NALUs into Annex-B stream.
        var totalLength: Int = 0
        var dataPointer: UnsafeMutablePointer<Int8>?
        guard CMBlockBufferGetDataPointer(
            dataBuffer,
            atOffset: 0,
            lengthAtOffsetOut: nil,
            totalLengthOut: &totalLength,
            dataPointerOut: &dataPointer
        ) == kCMBlockBufferNoErr, let dataPointer else { return }

        annexB.reserveCapacity(annexB.count + totalLength + 32)
        var offset = 0
        while offset + 4 <= totalLength {
            var naluLenBE: UInt32 = 0
            memcpy(&naluLenBE, dataPointer.advanced(by: offset), 4)
            let naluLen = Int(UInt32(bigEndian: naluLenBE))
            offset += 4
            guard naluLen > 0, offset + naluLen <= totalLength else { break }
            annexB.append(contentsOf: startCode)
            dataPointer.advanced(by: offset).withMemoryRebound(to: UInt8.self, capacity: naluLen) { u8Ptr in
                annexB.append(u8Ptr, count: naluLen)
            }
            offset += naluLen
        }

        let pts = CMSampleBufferGetPresentationTimeStamp(sampleBuffer)
        let ptsUS = pts.isValid && pts.timescale > 0 ? UInt64(max(0, pts.seconds * 1_000_000)) : 0
        let flags: UInt8 = isKeyframe ? 0x01 : 0x00
        let wireCodec: UInt8 = isHEVC ? 2 : 1
        onEncodedFrame?(wireCodec, flags, targetWindowID, ptsUS, encodedWidth, encodedHeight, annexB)
    }
}
