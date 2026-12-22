import AVFoundation
import CallKit
import ObjectiveC
import PushKit
import Tauri
import UIKit
import UserNotifications
import WebKit

/**
 * APNs push-token acquisition.
 *
 * The webview invokes `plugin:voip-push|register_for_push`, which lands here
 * as `registerForPush`. Flow:
 *
 *   1. Request notification permission (`UNUserNotificationCenter`).
 *   2. Inject `application:didRegisterForRemoteNotificationsWithDeviceToken:`
 *      into Tauri's app delegate class at runtime — Tauri owns the
 *      `UIApplicationDelegate` and (as of Tauri 2) does not implement or
 *      forward that callback, so `class_addMethod` is the supported-adjacent
 *      escape hatch (the same approach every Tauri push plugin uses). If a
 *      future Tauri version implements it, we chain in front of the original.
 *   3. `registerForRemoteNotifications`, then resolve the pending invoke with
 *      the hex token + `identifierForVendor` + app version.
 *
 * VoIP + CallKit ringing:
 *
 *   - `init` registers a `PKPushRegistry` for `.voIP`, so the VoIP token is
 *     acquired on every launch (including a background launch triggered by a
 *     VoIP push). The token reaches the webview via the `registerForPush`
 *     response (`voipToken`) and, on rotation, the `voip_token` plugin event.
 *   - An incoming VoIP push (see README for the expected payload shape) is
 *     reported to CallKit **synchronously** — Apple terminates (and
 *     eventually blocklists) apps that receive a VoIP push without reporting
 *     a call, so even malformed/expired pushes report a call and immediately
 *     end it.
 *   - Accept / Decline taps on the native call screen are queued as
 *     `PendingCallAction`s and announced with a `call_action` plugin event.
 *     The webview drains the queue (`drainPendingCallActions`) — on the live
 *     event when it's running, or after its own startup on a cold start —
 *     and joins the call using the `joinToken` carried in the payload.
 *   - The webview calls `endCall` when a call ends (hangup, answered
 *     in-app, server cancel) so the green system call UI goes away.
 *   - Audio: the shared `AVAudioSession` is configured for a voice call
 *     (`.playAndRecord` / `.voiceChat`) before every `reportNewIncomingCall`
 *     and again on Answer, as Apple requires — CallKit then activates it and
 *     calls `provider(_:didActivate:)`, which is forwarded to the webview as
 *     the `audio_session` event so it can (re)start its WebRTC audio graph
 *     the moment the session is actually live.
 *   - Hand-off ordering: an answered CallKit call gives THIS process the
 *     audio session, but a webview's audio runs in WebKit's own process, so
 *     the webview ends the system call (`endCall`) before it captures.
 *     CallKit activates the session asynchronously after Answer; ending the
 *     call before that activation lands leaves the late `didActivate` with
 *     no call to deactivate for, and the session stays held — the webview
 *     then captures and plays into silence. So `endCall` on an answered
 *     call waits (bounded) for `didActivate` before reporting the end, and
 *     resolves only once the end is reported, which is when CallKit starts
 *     deactivating. A `didActivate` that still lands with no call left is
 *     released here, since nothing else will.
 *   - Native media: when the app ships a media engine (`MediaEngine`) and the
 *     webview stored a media credential (`configureNativeMedia`), Answer asks
 *     the backend for a voice token and the engine carries the call's audio
 *     in this process. The system call then stays up for the whole
 *     conversation, audio runs while the phone is locked, and the webview
 *     only adopts the call (`nativeMedia` answer action, `native_call`
 *     events, `getActiveCall`). Without a native leg it falls back to the
 *     ring-only hand-off above.
 *
 * Alert-notification taps:
 *
 *   - The plugin becomes the `UNUserNotificationCenter` delegate (chaining to
 *     whichever delegate was installed before it, e.g. the Tauri
 *     notification plugin, for local notifications). Remote (APNs) alert
 *     notifications are shown as banners while the app is in the
 *     foreground, and a tap on one — foreground, background, or the tap that
 *     cold-launches the app — is queued as a `NotificationTap` and announced
 *     with a `notification_tap` event. The webview drains the queue with
 *     `drainPendingNotificationTaps`, exactly like call actions. VoIP ring
 *     pushes never reach this path (PushKit + CallKit handle them).
 *
 * Everything CallKit-related runs on the main queue (PushKit is created with
 * `.main`, the CXProvider delegate queue is nil = main), so the call-state
 * dictionaries need no locking.
 */
/// One Accept / Decline / End tap on the native call screen, queued until
/// the webview drains it. Field names are what the webview consumes
/// (camelCase over the Tauri channel). `joinToken`/`from`/`personName`/
/// `lineName` are only present on "answer" actions.
struct PendingCallAction: Encodable {
  static let kindAnswer = "answer"
  static let kindDecline = "decline"
  static let kindEnd = "end"

  /// `kindAnswer` | `kindDecline` (un-answered End tap) | `kindEnd` (answered End tap)
  var kind: String
  var callId: String
  /// Signed token the app uses to join the call — present on "answer".
  var joinToken: String?
  var from: String?
  var personName: String?
  var lineName: String?
  /// The media engine carries this call's audio; the webview only shows it.
  var nativeMedia: Bool? = nil
  /// Backend-supplied call identifiers for a native-media answer.
  var context: [String: String]? = nil
}

/// A call whose audio the app's media engine carries. Main-queue only.
struct NativeMediaCall {
  /// The queued answer for this call (caller names, join token, context).
  let answer: PendingCallAction
  var state = "connecting"
  var muted = false
  var speaker = false

  var snapshot: NativeCallSnapshot {
    NativeCallSnapshot(
      callId: answer.callId, state: state, muted: muted, speaker: speaker, from: answer.from,
      personName: answer.personName, lineName: answer.lineName, joinToken: answer.joinToken,
      context: answer.context)
  }
}

/// A native-media call as the webview sees it (`native_call` event payload
/// and `getActiveCall` result).
struct NativeCallSnapshot: Encodable {
  let callId: String
  /// Engine state, or `ended` once the call is over.
  let state: String
  let muted: Bool
  let speaker: Bool
  let from: String?
  let personName: String?
  let lineName: String?
  let joinToken: String?
  let context: [String: String]?
}

struct ActiveCallResponse: Encodable {
  let call: NativeCallSnapshot?
}

struct ConfigureNativeMediaArgs: Decodable {
  let credential: String?
}

struct SetCallMutedArgs: Decodable {
  let callId: String
  let muted: Bool
}

struct SendCallDigitsArgs: Decodable {
  let callId: String
  let digits: String
}

struct SetCallSpeakerArgs: Decodable {
  let callId: String
  let on: Bool
}

/// A queued action plus when it was queued, so stale entries (and the
/// tokens they carry) can be dropped instead of lingering forever.
private struct QueuedCallAction {
  let action: PendingCallAction
  let enqueuedAt: Date
}

struct EndCallArgs: Decodable {
  let callId: String
}

/// An `endCall` waiting for CallKit's audio-session activation before the
/// end is reported; `timeout` ends the call anyway if activation never lands.
struct DeferredEnd {
  let reason: CXCallEndedReason
  let timeout: DispatchWorkItem
  var completions: [() -> Void]
}

struct DrainCallActionsResponse: Encodable {
  let actions: [PendingCallAction]
}

/// A tap on a remote alert notification, queued until the webview drains it.
struct NotificationTap: Encodable {
  /// Unique per delivered notification: the request identifier plus its
  /// delivery time. (The request identifier alone equals `apns-collapse-id`
  /// when one is set, so every push that replaces an earlier banner would
  /// otherwise share an id.)
  let id: String
  /// The push's custom top-level keys (everything but `aps`), as strings.
  let data: [String: String]
  /// Milliseconds since the Unix epoch.
  let tappedAt: Double

  static func id(for notification: UNNotification) -> String {
    let deliveredMs = Int64((notification.date.timeIntervalSince1970 * 1000).rounded())
    return "\(notification.request.identifier)@\(deliveredMs)"
  }

  /// Custom payload keys of a push, as strings. `aps` is APNs' own and is
  /// dropped. Strings pass through, numbers and booleans are stringified,
  /// and objects, arrays and null are JSON-encoded (never silently dropped).
  static func data(from userInfo: [AnyHashable: Any]) -> [String: String] {
    var out: [String: String] = [:]
    for (key, value) in userInfo {
      guard let key = key as? String, key != "aps" else { continue }
      switch value {
      case let string as String: out[key] = string
      case let number as NSNumber: out[key] = number.stringValue
      case is NSNull: out[key] = "null"
      default:
        if JSONSerialization.isValidJSONObject(value),
          let json = try? JSONSerialization.data(withJSONObject: value, options: [.sortedKeys]),
          let string = String(data: json, encoding: .utf8)
        {
          out[key] = string
        } else {
          out[key] = String(describing: value)
        }
      }
    }
    return out
  }
}

struct DrainNotificationTapsResponse: Encodable {
  let taps: [NotificationTap]
}

class VoipPushPlugin: Plugin {
  /// The live plugin instance, for the injected delegate blocks. Set on load.
  private static var instance: VoipPushPlugin?

  /// Invokes waiting for the APNs token. Guarded by `pendingLock`.
  private var pendingInvokes: [Invoke] = []
  private let pendingLock = NSLock()
  private var delegateHooksInstalled = false

  /// APNs token-acquisition timeout. Generous enough for slow cellular
  /// networks; cancelled the moment the token (or a failure) arrives so a
  /// stale timer can never reject a later registration. Main-queue only.
  private static let tokenTimeoutSeconds: TimeInterval = 30
  private var tokenTimeoutWork: DispatchWorkItem?

  /// Un-drained call actions are dropped past this cap / age — a stuck
  /// webview must not let taps (and their join tokens) pile up forever.
  private static let maxPendingCallActions = 50
  private static let maxPendingActionAge: TimeInterval = 24 * 60 * 60

  /// How long a cancel that beat its ring push suppresses that ring.
  private static let cancelTombstoneTTL: TimeInterval = 60
  private static let answerCallbackTimeoutSeconds: TimeInterval = 10
  /// How long an `endCall` on an answered call waits for CallKit to activate
  /// the audio session before ending anyway (activation normally lands well
  /// under a second after Answer; this only bounds a CallKit that never does).
  private static let audioActivationWaitSeconds: TimeInterval = 2

  /// The host app's user-visible name, for CallKit surfaces.
  fileprivate static var appDisplayName: String {
    (Bundle.main.object(forInfoDictionaryKey: "CFBundleDisplayName") as? String)
      ?? (Bundle.main.object(forInfoDictionaryKey: "CFBundleName") as? String)
      ?? "App"
  }

  // MARK: - VoIP + CallKit state (main-queue only)

  /// Hex PushKit VoIP token, once Apple delivers it. Sent to the webview in
  /// the `registerForPush` response and via the `voip_token` event on
  /// rotation.
  fileprivate var voipToken: String?
  private var pushRegistry: PKPushRegistry?
  fileprivate var callProvider: CXProvider?
  /// CallKit wants UUIDs; the payload keys everything by `callId` strings.
  fileprivate var uuidByCallId: [String: UUID] = [:]
  fileprivate var callIdByUuid: [UUID: String] = [:]
  /// The ring-push payload fields the webview needs to join the call, kept
  /// until the user answers or the ring dies.
  fileprivate var ringInfoByCallId: [String: PendingCallAction] = [:]
  /// Calls the user answered — an End tap on these is a hangup request,
  /// not a decline.
  fileprivate var answeredCallIds: Set<String> = []
  /// Optional `answer_url` from the ring push, POSTed on a native Answer.
  /// Kept out of `PendingCallAction` so the JS contract is unchanged.
  fileprivate var answerUrlByCallId: [String: URL] = [:]
  /// Cancels that arrived before their ring (APNs doesn't guarantee
  /// ordering), so the late ring doesn't ring for its full lifetime.
  private var cancelledBeforeRing: [String: Date] = [:]
  /// CallKit has activated our audio session and not yet deactivated it.
  fileprivate var audioSessionActive = false
  /// Answered calls whose audio-session activation hasn't landed yet.
  fileprivate var awaitingAudioActivation: Set<String> = []
  /// `endCall`s for answered calls, parked until activation (or its timeout).
  fileprivate var deferredEnds: [String: DeferredEnd] = [:]
  /// Accept/Decline/End taps not yet drained by the webview. A cold-started
  /// webview asks for these after it boots; a live webview drains on the
  /// `call_action` event. Deduped, capped, and age-expired — see
  /// `enqueueCallAction` / `prunePendingCallActions`.
  private var pendingCallActions: [QueuedCallAction] = []

  /// The app's native media engine, when it ships one.
  fileprivate var mediaEngine: MediaEngine?
  /// The device credential for native media, mirrored from the Keychain.
  fileprivate var mediaCredential: String?
  /// Answered calls whose audio the media engine carries, by call id.
  fileprivate var mediaCalls: [String: NativeMediaCall] = [:]
  fileprivate let callController = CXCallController()

  /// Alert-notification taps not yet drained by the webview (main-queue
  /// only). Deduped by id, capped and age-expired like call actions.
  private var pendingNotificationTaps: [NotificationTap] = []
  private static let maxPendingNotificationTaps = 20
  /// The `UNUserNotificationCenter` delegate installed before ours; local
  /// notifications are forwarded to it. Weak, like the center's own ref.
  private weak var previousNotificationDelegate: UNUserNotificationCenterDelegate?

  override init() {
    super.init()
    VoipPushPlugin.instance = self
    // Must be in place before the app finishes launching, or the tap that
    // cold-launched the app is never delivered.
    installNotificationDelegate()
    DispatchQueue.main.async {
      self.mediaEngine = MediaEngine.load()
      self.mediaCredential = MediaCredentialStore.read()
      NotificationCenter.default.addObserver(
        forName: MediaEngine.eventNotification, object: nil, queue: .main
      ) { [weak self] note in
        self?.handleMediaEvent(note.userInfo)
      }
      self.setUpCallKit()
      self.setUpPushKit()
    }
  }

  override public func load(webview: WKWebView) {
    VoipPushPlugin.instance = self
    // A plugin loaded after us may have replaced the delegate; take it back
    // (chaining to it) so remote-notification taps still reach us.
    installNotificationDelegate()
  }

  @objc public func registerForPush(_ invoke: Invoke) {
    let center = UNUserNotificationCenter.current()
    let options: UNAuthorizationOptions = [.alert, .badge, .sound]
    center.requestAuthorization(options: options) { granted, error in
      if let error = error {
        invoke.reject("notification permission error: \(error.localizedDescription)")
        return
      }
      guard granted else {
        invoke.reject("notification permission denied")
        return
      }
      DispatchQueue.main.async {
        self.installDelegateHooks()
        self.enqueue(invoke)
        UIApplication.shared.registerForRemoteNotifications()
        // (Re)arm the timeout as a cancellable work item: success or failure
        // cancels it, so it can never fire into a later registration.
        self.tokenTimeoutWork?.cancel()
        let work = DispatchWorkItem { [weak self] in
          self?.tokenTimeoutWork = nil
          self?.rejectPending("timed out waiting for APNs device token")
        }
        self.tokenTimeoutWork = work
        DispatchQueue.main.asyncAfter(
          deadline: .now() + VoipPushPlugin.tokenTimeoutSeconds, execute: work)
      }
    }
  }

  // MARK: - Pending invoke bookkeeping

  private func enqueue(_ invoke: Invoke) {
    pendingLock.lock()
    pendingInvokes.append(invoke)
    pendingLock.unlock()
  }

  private func drainPending() -> [Invoke] {
    pendingLock.lock()
    let invokes = pendingInvokes
    pendingInvokes = []
    pendingLock.unlock()
    return invokes
  }

  fileprivate func resolvePending(token: String) {
    cancelTokenTimeout()
    let deviceId = UIDevice.current.identifierForVendor?.uuidString ?? "unknown"
    let appVersion =
      Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? ""
    let voip = voipToken ?? ""
    for invoke in drainPending() {
      invoke.resolve([
        "token": token,
        "voipToken": voip,
        "deviceId": deviceId,
        "appVersion": appVersion,
        "platform": "ios",
      ])
    }
  }

  fileprivate func rejectPending(_ message: String) {
    cancelTokenTimeout()
    for invoke in drainPending() {
      invoke.reject(message)
    }
  }

  /// Main-queue only (APNs delegate callbacks and the timeout both land
  /// on the main queue).
  private func cancelTokenTimeout() {
    tokenTimeoutWork?.cancel()
    tokenTimeoutWork = nil
  }

  // MARK: - App-delegate hook injection

  /// Add the remote-notification callbacks to Tauri's app delegate class.
  /// Must run on the main thread, after launch (the delegate exists by the
  /// time the webview — and therefore any invoke — is alive).
  private func installDelegateHooks() {
    guard !delegateHooksInstalled else { return }
    guard let delegate = UIApplication.shared.delegate else {
      NSLog("[voip-push] no app delegate; cannot install APNs callbacks")
      return
    }
    delegateHooksInstalled = true
    let cls: AnyClass = object_getClass(delegate)!

    // application:didRegisterForRemoteNotificationsWithDeviceToken:
    let okSel = sel_registerName("application:didRegisterForRemoteNotificationsWithDeviceToken:")
    let okBlock: @convention(block) (AnyObject, UIApplication, NSData) -> Void = { _, _, data in
      let token = (data as Data).map { String(format: "%02x", $0) }.joined()
      NSLog("[voip-push] APNs token acquired (%lu bytes)", UInt(data.length))
      VoipPushPlugin.instance?.resolvePending(token: token)
    }
    let okImp = imp_implementationWithBlock(okBlock as Any)
    if !class_addMethod(cls, okSel, okImp, "v@:@@") {
      // Delegate already implements it (e.g. a future Tauri version) — chain
      // in front of the original implementation instead of replacing it.
      let original = class_getInstanceMethod(cls, okSel)!
      let originalImp = method_getImplementation(original)
      typealias TokenFn = @convention(c) (AnyObject, Selector, UIApplication, NSData) -> Void
      let originalFn = unsafeBitCast(originalImp, to: TokenFn.self)
      let chained: @convention(block) (AnyObject, UIApplication, NSData) -> Void = {
        target, app, data in
        let token = (data as Data).map { String(format: "%02x", $0) }.joined()
        VoipPushPlugin.instance?.resolvePending(token: token)
        originalFn(target, okSel, app, data)
      }
      method_setImplementation(original, imp_implementationWithBlock(chained as Any))
    }

    // application:didFailToRegisterForRemoteNotificationsWithError:
    let failSel = sel_registerName("application:didFailToRegisterForRemoteNotificationsWithError:")
    let failBlock: @convention(block) (AnyObject, UIApplication, NSError) -> Void = { _, _, error in
      NSLog("[voip-push] APNs registration failed: %@", error.localizedDescription)
      VoipPushPlugin.instance?.rejectPending(
        "APNs registration failed: \(error.localizedDescription)")
    }
    class_addMethod(cls, failSel, imp_implementationWithBlock(failBlock as Any), "v@:@@")
  }
}

@_cdecl("init_plugin_voip_push")
func initPlugin() -> Plugin {
  return VoipPushPlugin()
}

// MARK: - VoIP push (PushKit) + native call UI (CallKit)

extension VoipPushPlugin: PKPushRegistryDelegate, CXProviderDelegate {

  fileprivate func setUpPushKit() {
    let registry = PKPushRegistry(queue: .main)
    registry.delegate = self
    registry.desiredPushTypes = [.voIP]
    pushRegistry = registry
  }

  fileprivate func setUpCallKit() {
    let config: CXProviderConfiguration
    if #available(iOS 14.0, *) {
      config = CXProviderConfiguration()
    } else {
      config = CXProviderConfiguration(localizedName: VoipPushPlugin.appDisplayName)
    }
    config.supportsVideo = false
    config.maximumCallGroups = 1
    config.maximumCallsPerCallGroup = 1
    config.supportedHandleTypes = [.phoneNumber, .generic]
    let provider = CXProvider(configuration: config)
    provider.setDelegate(self, queue: nil)  // nil = main queue
    callProvider = provider
  }

  // MARK: JS-facing commands

  /// Return (and clear) the queued call actions. The webview calls this
  /// after it boots on a cold start, and again whenever a `call_action`
  /// event fires while it's alive — draining is what dedupes the two paths.
  @objc func drainPendingCallActions(_ invoke: Invoke) {
    DispatchQueue.main.async {
      self.prunePendingCallActions()
      let actions = self.pendingCallActions.map { $0.action }
      self.pendingCallActions = []
      invoke.resolve(DrainCallActionsResponse(actions: actions))
    }
  }

  /// The webview reports the call is over (hangup, answered in-app, server
  /// cancel) — dismiss the system call UI if it's still up. Resolves once the
  /// end has been reported to CallKit: for an answered call that can wait
  /// for the audio session to activate first (see `endSystemCall`), so the
  /// webview's own wait for the session release starts at the right moment.
  @objc func endCall(_ invoke: Invoke) throws {
    let args = try invoke.parseArgs(EndCallArgs.self)
    DispatchQueue.main.async {
      self.endSystemCall(callId: args.callId, reason: .remoteEnded) {
        invoke.resolve()
      }
    }
  }

  /// Store (or clear, with a null credential) the backend's native-media
  /// credential and report whether the app ships a media engine — the
  /// webview registers the device for native media only when it does.
  @objc func configureNativeMedia(_ invoke: Invoke) throws {
    let args = try invoke.parseArgs(ConfigureNativeMediaArgs.self)
    DispatchQueue.main.async {
      MediaCredentialStore.write(args.credential)
      self.mediaCredential = args.credential?.isEmpty == false ? args.credential : nil
      invoke.resolve(["available": self.mediaEngine != nil])
    }
  }

  /// The call the media engine is carrying, if any — the webview adopts it
  /// after a (re)load instead of joining the audio itself.
  @objc func getActiveCall(_ invoke: Invoke) {
    DispatchQueue.main.async {
      invoke.resolve(ActiveCallResponse(call: self.mediaCalls.values.first?.snapshot))
    }
  }

  /// Mute through CallKit, so the system call screen stays in sync; the
  /// `CXSetMutedCallAction` handler reaches the engine.
  @objc func setCallMuted(_ invoke: Invoke) throws {
    let args = try invoke.parseArgs(SetCallMutedArgs.self)
    DispatchQueue.main.async {
      guard self.mediaCalls[args.callId] != nil, let uuid = self.uuidByCallId[args.callId] else {
        invoke.reject("no native call \(args.callId)")
        return
      }
      let action = CXSetMutedCallAction(call: uuid, muted: args.muted)
      self.callController.request(CXTransaction(action: action)) { error in
        if let error = error {
          invoke.reject("mute failed: \(error.localizedDescription)")
        } else {
          invoke.resolve()
        }
      }
    }
  }

  @objc func sendCallDigits(_ invoke: Invoke) throws {
    let args = try invoke.parseArgs(SendCallDigitsArgs.self)
    DispatchQueue.main.async {
      guard self.mediaCalls[args.callId] != nil else {
        invoke.reject("no native call \(args.callId)")
        return
      }
      self.mediaEngine?.sendDigits(callId: args.callId, digits: args.digits)
      invoke.resolve()
    }
  }

  @objc func setCallSpeaker(_ invoke: Invoke) throws {
    let args = try invoke.parseArgs(SetCallSpeakerArgs.self)
    DispatchQueue.main.async {
      guard var call = self.mediaCalls[args.callId] else {
        invoke.reject("no native call \(args.callId)")
        return
      }
      do {
        try AVAudioSession.sharedInstance().overrideOutputAudioPort(args.on ? .speaker : .none)
      } catch {
        invoke.reject("speaker change failed: \(error.localizedDescription)")
        return
      }
      call.speaker = args.on
      self.mediaCalls[args.callId] = call
      self.emitNativeCall(call.snapshot)
      invoke.resolve()
    }
  }

  // MARK: PKPushRegistryDelegate

  public func pushRegistry(
    _ registry: PKPushRegistry, didUpdate credentials: PKPushCredentials, for type: PKPushType
  ) {
    guard type == .voIP else { return }
    let token = credentials.token.map { String(format: "%02x", $0) }.joined()
    NSLog("[voip-push] VoIP token acquired (%lu bytes)", UInt(credentials.token.count))
    voipToken = token
    // Rotation while the app runs: tell the webview so it re-registers. On
    // a fresh launch the token is usually here before `registerForPush`
    // resolves and rides along in that response instead.
    trigger("voip_token", data: ["token": token])
  }

  public func pushRegistry(_ registry: PKPushRegistry, didInvalidatePushTokenFor type: PKPushType) {
    guard type == .voIP else { return }
    NSLog("[voip-push] VoIP token invalidated")
    voipToken = nil
  }

  public func pushRegistry(
    _ registry: PKPushRegistry, didReceiveIncomingPushWith payload: PKPushPayload,
    for type: PKPushType, completion: @escaping () -> Void
  ) {
    guard type == .voIP else {
      completion()
      return
    }
    handleVoipPush(payload.dictionaryPayload)
    completion()
  }

  /// Expected payload shape (see README): flat keys `action`, `call_id`,
  /// `join_token`, `from`, `person_name`, `line_name`, `reason`,
  /// `expires_at` (ms epoch), `answer_url` (optional).
  private func handleVoipPush(_ dict: [AnyHashable: Any]) {
    let action = dict["action"] as? String ?? ""
    let callId = dict["call_id"] as? String ?? ""
    pruneCancelTombstones()

    if action == "cancel" {
      // Answered elsewhere / caller hung up / ring timed out. iOS demands
      // that EVERY VoIP push reports a call, so if we never rang for this
      // callId (push arrived out of order) flash-report one and end it.
      let reason = dict["reason"] as? String ?? ""
      let isAnsweredReason = reason.contains("answer")
      let cxReason: CXCallEndedReason = isAnsweredReason ? .answeredElsewhere : .remoteEnded
      if !callId.isEmpty, answeredCallIds.contains(callId) {
        if isAnsweredReason {
          // Answered on THIS device — the server's answered-elsewhere fan-out
          // is for the user's other surfaces; ending here would kill the live
          // system call (and its audio session) mid-conversation. The webview
          // ends it via `endCall` when the call is actually over.
          if let uuid = uuidByCallId[callId] {
            callProvider?.reportCall(with: uuid, updated: CXCallUpdate())
          }
          return
        }
        // Caller hung up / ring timed out before the webview joined.
        enqueueCallAction(PendingCallAction(kind: PendingCallAction.kindEnd, callId: callId))
        endSystemCall(callId: callId, reason: .remoteEnded)
        return
      }
      if !callId.isEmpty, uuidByCallId[callId] != nil {
        endSystemCall(callId: callId, reason: cxReason)
      } else {
        if !callId.isEmpty {
          cancelledBeforeRing[callId] = Date()
        }
        reportAndImmediatelyEnd(reason: cxReason)
      }
      return
    }

    guard action == "ring", !callId.isEmpty, let joinToken = dict["join_token"] as? String,
      !joinToken.isEmpty
    else {
      NSLog("[voip-push] malformed VoIP push (action=%@) — reporting throwaway call", action)
      reportAndImmediatelyEnd(reason: .failed)
      return
    }

    if let existingUuid = uuidByCallId[callId] {
      // Duplicate ring (redelivery, or the same token registered twice).
      // Re-reporting the live UUID fails with `callUUIDAlreadyExists`, which
      // still satisfies PushKit's report-every-push rule without a 2nd call.
      NSLog("[voip-push] duplicate ring for %@ — already ringing", callId)
      callProvider?.reportNewIncomingCall(with: existingUuid, update: CXCallUpdate()) { _ in }
      return
    }

    if cancelledBeforeRing[callId] != nil {
      NSLog("[voip-push] ring for %@ was already cancelled — not ringing", callId)
      reportAndImmediatelyEnd(reason: .answeredElsewhere)
      return
    }

    let from = dict["from"] as? String ?? ""
    let personName = dict["person_name"] as? String ?? ""
    let lineName = dict["line_name"] as? String ?? ""
    let expiresAt = (dict["expires_at"] as? NSNumber)?.doubleValue ?? 0
    let nowMs = Date().timeIntervalSince1970 * 1000

    let uuid = UUID()
    uuidByCallId[callId] = uuid
    callIdByUuid[uuid] = callId
    ringInfoByCallId[callId] = PendingCallAction(
      kind: PendingCallAction.kindAnswer, callId: callId, joinToken: joinToken,
      from: from.isEmpty ? nil : from,
      personName: personName.isEmpty ? nil : personName,
      lineName: lineName.isEmpty ? nil : lineName)
    if let answerUrlString = dict["answer_url"] as? String,
      let answerUrl = URL(string: answerUrlString),
      let scheme = answerUrl.scheme?.lowercased(), scheme == "https" || scheme == "http"
    {
      answerUrlByCallId[callId] = answerUrl
    }

    configureCallAudioSession()

    let update = CXCallUpdate()
    update.hasVideo = false
    if !from.isEmpty {
      update.remoteHandle = CXHandle(type: .phoneNumber, value: from)
    }
    // The caller's name when known, else "Line · number".
    if !personName.isEmpty {
      update.localizedCallerName = personName
    } else if !lineName.isEmpty {
      update.localizedCallerName = from.isEmpty ? lineName : "\(lineName) · \(from)"
    }

    callProvider?.reportNewIncomingCall(with: uuid, update: update) { error in
      if let error = error {
        // e.g. Do Not Disturb with no exception — clean up so a stale ring
        // can't be answered later.
        NSLog("[voip-push] reportNewIncomingCall failed: %@", error.localizedDescription)
        self.cleanUpCall(callId)
        return
      }
      // Already expired (APNs store-and-forward edge) — ring is a dud.
      if expiresAt > 0, expiresAt <= nowMs {
        self.endSystemCall(callId: callId, reason: .unanswered)
        return
      }
      // Belt-and-braces local expiry: the server should also push a cancel
      // when the ring deadline lapses, but if that push is lost the ring
      // must not stay up forever.
      if expiresAt > nowMs {
        let delay = (expiresAt - nowMs) / 1000
        DispatchQueue.main.asyncAfter(deadline: .now() + delay) {
          if self.uuidByCallId[callId] != nil, !self.answeredCallIds.contains(callId) {
            self.endSystemCall(callId: callId, reason: .unanswered)
          }
        }
      }
    }
  }

  /// Apple's rule: a VoIP push we can't turn into a real ring still must
  /// report a call before the completion handler — report one and kill it.
  private func reportAndImmediatelyEnd(reason: CXCallEndedReason) {
    guard let provider = callProvider else { return }
    let uuid = UUID()
    let update = CXCallUpdate()
    update.localizedCallerName = VoipPushPlugin.appDisplayName
    provider.reportNewIncomingCall(with: uuid, update: update) { _ in
      provider.reportCall(with: uuid, endedAt: nil, reason: reason)
    }
  }

  /// Dismiss the system call UI (if up) and forget the call. `completion`
  /// runs once the end has been reported to CallKit.
  ///
  /// An answered call whose audio session CallKit hasn't activated yet is
  /// ended only once `didActivate` lands (bounded by
  /// `audioActivationWaitSeconds`): ending it mid-activation leaves the
  /// session activated for a call CallKit has already forgotten, with no
  /// `didDeactivate` to release it — and the webview's audio, which needs
  /// the session, then runs silently. Ending after activation makes CallKit
  /// deactivate and report it, which is what the webview waits for.
  fileprivate func endSystemCall(
    callId: String, reason: CXCallEndedReason, completion: @escaping () -> Void = {}
  ) {
    guard let uuid = uuidByCallId[callId] else {
      cleanUpCall(callId)
      completion()
      return
    }
    if awaitingAudioActivation.contains(callId), !audioSessionActive {
      if var deferred = deferredEnds[callId] {
        deferred.completions.append(completion)
        deferredEnds[callId] = deferred
        return
      }
      NSLog("[voip-push] end of %@ waits for audio session activation", callId)
      let timeout = DispatchWorkItem { [weak self] in
        NSLog("[voip-push] audio session never activated for %@ — ending anyway", callId)
        self?.performDeferredEnd(callId: callId)
      }
      deferredEnds[callId] = DeferredEnd(reason: reason, timeout: timeout, completions: [completion])
      DispatchQueue.main.asyncAfter(
        deadline: .now() + VoipPushPlugin.audioActivationWaitSeconds, execute: timeout)
      return
    }
    callProvider?.reportCall(with: uuid, endedAt: nil, reason: reason)
    cleanUpCall(callId)
    completion()
  }

  /// Report a parked end now (activation landed, or the wait timed out).
  private func performDeferredEnd(callId: String) {
    guard let deferred = deferredEnds.removeValue(forKey: callId) else { return }
    deferred.timeout.cancel()
    awaitingAudioActivation.remove(callId)
    if let uuid = uuidByCallId[callId] {
      callProvider?.reportCall(with: uuid, endedAt: nil, reason: deferred.reason)
    }
    cleanUpCall(callId)
    deferred.completions.forEach { $0() }
  }

  /// Put the shared audio session in voice-call shape. CallKit owns
  /// activation (never call `setActive` here — it races the system and
  /// breaks the in-call audio route); this only sets the category/mode so
  /// that when CallKit activates it, the webview's WebRTC capture and
  /// playback come up on a call-grade route (receiver/Bluetooth, not the
  /// media speaker) instead of failing silently.
  private func configureCallAudioSession() {
    let session = AVAudioSession.sharedInstance()
    do {
      try session.setCategory(
        .playAndRecord, mode: .voiceChat, options: [.allowBluetooth, .allowBluetoothA2DP])
    } catch {
      NSLog("[voip-push] audio session configure failed: %@", error.localizedDescription)
    }
  }

  private func cleanUpCall(_ callId: String) {
    if let uuid = uuidByCallId.removeValue(forKey: callId) {
      callIdByUuid.removeValue(forKey: uuid)
    }
    ringInfoByCallId.removeValue(forKey: callId)
    answerUrlByCallId.removeValue(forKey: callId)
    answeredCallIds.remove(callId)
    awaitingAudioActivation.remove(callId)
    if var call = mediaCalls.removeValue(forKey: callId) {
      mediaEngine?.disconnect(callId: callId)
      call.state = "ended"
      emitNativeCall(call.snapshot)
    }
    if let deferred = deferredEnds.removeValue(forKey: callId) {
      // Ended by another path (system End tap, server cancel) while parked.
      deferred.timeout.cancel()
      deferred.completions.forEach { $0() }
    }
  }

  /// Main-queue only.
  private func pruneCancelTombstones() {
    let cutoff = Date().addingTimeInterval(-VoipPushPlugin.cancelTombstoneTTL)
    cancelledBeforeRing = cancelledBeforeRing.filter { $0.value >= cutoff }
  }

  /// Tell the server this device answered, without waiting for the webview
  /// (which can't run JS until the user opens the app after a lock-screen
  /// answer). Fire-and-forget; a background task lets it finish while
  /// suspended. Never logs the URL or the join token.
  private func postAnswerCallback(url: URL, callId: String, joinToken: String) {
    sendAnswerCallback(url: url, callId: callId, body: answerCallbackBody(callId, joinToken))
  }

  private func answerCallbackBody(_ callId: String, _ joinToken: String) -> [String: String] {
    [
      "call_id": callId,
      "join_token": joinToken,
      "device_id": UIDevice.current.identifierForVendor?.uuidString ?? "unknown",
    ]
  }

  /// POST an answer callback inside a background task. `completion` runs on
  /// the main queue with the HTTP status (0 when the request failed) and the
  /// JSON response body.
  private func sendAnswerCallback(
    url: URL, callId: String, body: [String: String],
    completion: ((Int, [String: Any]?) -> Void)? = nil
  ) {
    guard let data = try? JSONSerialization.data(withJSONObject: body) else {
      completion?(0, nil)
      return
    }
    var request = URLRequest(url: url, timeoutInterval: VoipPushPlugin.answerCallbackTimeoutSeconds)
    request.httpMethod = "POST"
    request.setValue("application/json", forHTTPHeaderField: "Content-Type")
    request.httpBody = data

    let app = UIApplication.shared
    // Only touched on the main queue (expiration handler + hop below).
    var backgroundTask = UIBackgroundTaskIdentifier.invalid
    let endBackgroundTask: () -> Void = {
      guard backgroundTask != .invalid else { return }
      app.endBackgroundTask(backgroundTask)
      backgroundTask = .invalid
    }
    backgroundTask = app.beginBackgroundTask(withName: "voip-push.answer-callback") {
      NSLog("[voip-push] answer callback for %@ ran out of background time", callId)
      endBackgroundTask()
    }
    let task = URLSession.shared.dataTask(with: request) { responseData, response, error in
      let statusCode = error == nil ? (response as? HTTPURLResponse)?.statusCode ?? 0 : 0
      if let error = error {
        NSLog(
          "[voip-push] answer callback for %@ failed: error %ld", callId, (error as NSError).code)
      } else {
        NSLog("[voip-push] answer callback for %@: HTTP %ld", callId, statusCode)
      }
      let json = responseData.flatMap {
        (try? JSONSerialization.jsonObject(with: $0)) as? [String: Any]
      }
      DispatchQueue.main.async {
        completion?(statusCode, json)
        endBackgroundTask()
      }
    }
    task.resume()
  }

  /// Queue an action for the webview and announce it. A live webview drains
  /// on the event; a cold-started one drains after it boots. Identical
  /// kind+callId actions are deduped, and the queue is capped so a webview
  /// that never drains cannot accumulate tokens indefinitely.
  private func enqueueCallAction(_ action: PendingCallAction) {
    prunePendingCallActions()
    let isDuplicate = pendingCallActions.contains {
      $0.action.kind == action.kind && $0.action.callId == action.callId
    }
    if !isDuplicate {
      pendingCallActions.append(QueuedCallAction(action: action, enqueuedAt: Date()))
      if pendingCallActions.count > VoipPushPlugin.maxPendingCallActions {
        pendingCallActions.removeFirst(
          pendingCallActions.count - VoipPushPlugin.maxPendingCallActions)
      }
    }
    do {
      try trigger("call_action", data: action)
    } catch {
      NSLog("[voip-push] call_action trigger failed: %@", error.localizedDescription)
    }
  }

  /// Drop un-drained actions past their shelf life — the calls they belong
  /// to are long over. Main-queue only.
  private func prunePendingCallActions() {
    let cutoff = Date().addingTimeInterval(-VoipPushPlugin.maxPendingActionAge)
    pendingCallActions.removeAll { $0.enqueuedAt < cutoff }
  }

  // MARK: CXProviderDelegate

  public func providerDidReset(_ provider: CXProvider) {
    for callId in Array(deferredEnds.keys) {
      // The calls are gone; let the waiting webview proceed.
      cleanUpCall(callId)
    }
    for callId in Array(mediaCalls.keys) {
      cleanUpCall(callId)
    }
    uuidByCallId.removeAll()
    callIdByUuid.removeAll()
    ringInfoByCallId.removeAll()
    answerUrlByCallId.removeAll()
    answeredCallIds.removeAll()
    awaitingAudioActivation.removeAll()
    audioSessionActive = false
  }

  public func provider(_ provider: CXProvider, perform action: CXAnswerCallAction) {
    guard let callId = callIdByUuid[action.callUUID], let ring = ringInfoByCallId[callId] else {
      action.fail()
      return
    }
    answeredCallIds.insert(callId)
    configureCallAudioSession()
    let answerUrl = answerUrlByCallId.removeValue(forKey: callId)
    if let answerUrl = answerUrl, let joinToken = ring.joinToken, mediaEngine != nil,
      let credential = mediaCredential
    {
      answerNatively(
        callId: callId, ring: ring, url: answerUrl, joinToken: joinToken, credential: credential)
    } else {
      handOffAnswerToWebview(callId: callId, ring: ring)
      if let answerUrl = answerUrl, let joinToken = ring.joinToken {
        postAnswerCallback(url: answerUrl, callId: callId, joinToken: joinToken)
      }
    }
    // Note: iOS does NOT foreground the app on a lock-screen answer. With a
    // media engine the call's audio starts here; otherwise the webview joins
    // the audio leg when the user opens the app (CallKit shows our icon on
    // the in-call screen). Foreground answers join immediately via the
    // call_action event.
    action.fulfill()
  }

  /// The webview joins this answered call's audio itself, so the system call
  /// is ring-only: queue the answer for it to drain.
  private func handOffAnswerToWebview(callId: String, ring: PendingCallAction) {
    if !audioSessionActive {
      awaitingAudioActivation.insert(callId)
    }
    enqueueCallAction(ring)  // kind == kindAnswer, carries joinToken/from/names
  }

  /// Answer with the app's media engine: report the answer, receive a voice
  /// token for this device's leg and place it, keeping the system call up for
  /// the whole conversation. When the backend offers no native leg (or can't
  /// be reached) the answer goes to the webview as before.
  private func answerNatively(
    callId: String, ring: PendingCallAction, url: URL, joinToken: String, credential: String
  ) {
    var body = answerCallbackBody(callId, joinToken)
    body["media"] = "native"
    body["media_token"] = credential
    sendAnswerCallback(url: url, callId: callId, body: body) { status, json in
      // Ended (hangup, cancel) while the request was in flight.
      guard self.answeredCallIds.contains(callId), let uuid = self.uuidByCallId[callId] else {
        return
      }
      let media = json?["media"] as? [String: Any]
      if status == 200, let engine = self.mediaEngine, let token = media?["token"] as? String,
        let params = media?["params"] as? [String: String]
      {
        var answer = ring
        answer.nativeMedia = true
        answer.context = media?["context"] as? [String: String]
        let call = NativeMediaCall(answer: answer)
        self.mediaCalls[callId] = call
        let update = CXCallUpdate()
        update.supportsDTMF = true
        update.supportsHolding = false
        update.supportsGrouping = false
        update.supportsUngrouping = false
        self.callProvider?.reportCall(with: uuid, updated: update)
        NSLog("[voip-push] native media leg for %@", callId)
        engine.connect(callId: callId, uuid: uuid, token: token, params: params)
        if self.audioSessionActive {
          engine.setAudioEnabled(true)
        }
        self.enqueueCallAction(answer)
        self.emitNativeCall(call.snapshot)
      } else if (400..<500).contains(status) {
        // The offer is gone (answered elsewhere, expired, revoked) — the
        // webview could not join it either.
        NSLog("[voip-push] native answer for %@ refused: HTTP %ld", callId, status)
        self.endSystemCall(callId: callId, reason: .failed)
      } else {
        self.handOffAnswerToWebview(callId: callId, ring: ring)
      }
    }
  }

  /// CallKit activated our audio session (after Answer, or when the system
  /// hands audio back after an interruption). Tell the webview so it can
  /// resume its audio graph now rather than on a timer, and report any end
  /// that was waiting for this so CallKit deactivates the session again.
  public func provider(_ provider: CXProvider, didActivate audioSession: AVAudioSession) {
    NSLog("[voip-push] audio session activated")
    audioSessionActive = true
    awaitingAudioActivation.removeAll()
    if !mediaCalls.isEmpty {
      mediaEngine?.setAudioEnabled(true)
    }
    trigger("audio_session", data: ["active": true])
    if !deferredEnds.isEmpty {
      // Reporting the end now makes CallKit deactivate the session itself.
      for callId in Array(deferredEnds.keys) {
        performDeferredEnd(callId: callId)
      }
    } else if uuidByCallId.isEmpty {
      // Activated for a call that is already over (ended past the wait in
      // `endSystemCall`, or from the system UI). CallKit won't deactivate a
      // session for a call it no longer tracks, so release it here or the
      // webview's audio never gets it.
      releaseOrphanedAudioSession(audioSession)
    }
  }

  public func provider(_ provider: CXProvider, didDeactivate audioSession: AVAudioSession) {
    NSLog("[voip-push] audio session deactivated")
    audioSessionActive = false
    mediaEngine?.setAudioEnabled(false)
    trigger("audio_session", data: ["active": false])
  }

  /// Deactivate a session CallKit activated with no live call to own it, and
  /// tell the webview, which waits on the release before it captures.
  private func releaseOrphanedAudioSession(_ audioSession: AVAudioSession) {
    NSLog("[voip-push] audio session activated with no live call — releasing")
    do {
      try audioSession.setActive(false, options: [.notifyOthersOnDeactivation])
    } catch {
      NSLog("[voip-push] orphaned audio session release failed: %@", error.localizedDescription)
    }
    audioSessionActive = false
    trigger("audio_session", data: ["active": false])
  }

  public func provider(_ provider: CXProvider, perform action: CXEndCallAction) {
    guard let callId = callIdByUuid[action.callUUID] else {
      // Nothing we know about (throwaway report) — just satisfy CallKit.
      action.fulfill()
      return
    }
    let kind =
      answeredCallIds.contains(callId)
      ? PendingCallAction.kindEnd : PendingCallAction.kindDecline
    enqueueCallAction(PendingCallAction(kind: kind, callId: callId))
    cleanUpCall(callId)
    action.fulfill()
  }

  public func provider(_ provider: CXProvider, perform action: CXSetMutedCallAction) {
    guard let callId = callIdByUuid[action.callUUID], var call = mediaCalls[callId] else {
      action.fail()
      return
    }
    mediaEngine?.setMuted(callId: callId, muted: action.isMuted)
    call.muted = action.isMuted
    mediaCalls[callId] = call
    emitNativeCall(call.snapshot)
    action.fulfill()
  }

  /// The CallKit keypad. Only a native-media call has a leg to send on.
  public func provider(_ provider: CXProvider, perform action: CXPlayDTMFCallAction) {
    guard let callId = callIdByUuid[action.callUUID], mediaCalls[callId] != nil else {
      action.fail()
      return
    }
    mediaEngine?.sendDigits(callId: callId, digits: action.digits)
    action.fulfill()
  }

  // MARK: Native media engine

  /// State reported by the media engine (main queue). A leg that ends on
  /// its own — remote hangup, network loss — ends the system call and
  /// queues an `end` so the webview tears its UI down.
  fileprivate func handleMediaEvent(_ info: [AnyHashable: Any]?) {
    guard let callId = info?["callId"] as? String, let state = info?["state"] as? String,
      var call = mediaCalls[callId]
    else { return }
    if state == "disconnected" || state == "failed" {
      NSLog("[voip-push] native media leg for %@ %@", callId, state)
      mediaCalls.removeValue(forKey: callId)
      call.state = "ended"
      emitNativeCall(call.snapshot)
      enqueueCallAction(PendingCallAction(kind: PendingCallAction.kindEnd, callId: callId))
      if let uuid = uuidByCallId[callId] {
        callProvider?.reportCall(
          with: uuid, endedAt: nil, reason: state == "failed" ? .failed : .remoteEnded)
      }
      cleanUpCall(callId)
      return
    }
    call.state = state
    mediaCalls[callId] = call
    emitNativeCall(call.snapshot)
  }

  fileprivate func emitNativeCall(_ snapshot: NativeCallSnapshot) {
    do {
      try trigger("native_call", data: snapshot)
    } catch {
      NSLog("[voip-push] native_call trigger failed: %@", error.localizedDescription)
    }
  }
}

// MARK: - Alert-notification taps (UNUserNotificationCenter)

extension VoipPushPlugin: UNUserNotificationCenterDelegate {

  fileprivate func installNotificationDelegate() {
    let center = UNUserNotificationCenter.current()
    if let current = center.delegate, current === self { return }
    previousNotificationDelegate = center.delegate
    center.delegate = self
  }

  private static func isRemote(_ notification: UNNotification) -> Bool {
    notification.request.trigger is UNPushNotificationTrigger
  }

  /// Return (and clear) the queued notification taps. The webview calls this
  /// after it boots (the tap that cold-launched the app waits here) and on
  /// every `notification_tap` event.
  @objc func drainPendingNotificationTaps(_ invoke: Invoke) {
    DispatchQueue.main.async {
      self.prunePendingNotificationTaps()
      let taps = self.pendingNotificationTaps
      self.pendingNotificationTaps = []
      invoke.resolve(DrainNotificationTapsResponse(taps: taps))
    }
  }

  private func enqueueNotificationTap(_ tap: NotificationTap) {
    prunePendingNotificationTaps()
    if !pendingNotificationTaps.contains(where: { $0.id == tap.id }) {
      pendingNotificationTaps.append(tap)
      if pendingNotificationTaps.count > VoipPushPlugin.maxPendingNotificationTaps {
        pendingNotificationTaps.removeFirst(
          pendingNotificationTaps.count - VoipPushPlugin.maxPendingNotificationTaps)
      }
    }
    do {
      // A signal only: the tap's data comes from the drain command, which
      // needs `allow-drain-pending-notification-taps`. Listeners (allowed by
      // `voip-push:minimal`) must not receive push data.
      try trigger("notification_tap", data: [String: String]())
    } catch {
      NSLog("[voip-push] notification_tap trigger failed: %@", error.localizedDescription)
    }
  }

  private func prunePendingNotificationTaps() {
    let cutoffMs = (Date().timeIntervalSince1970 - VoipPushPlugin.maxPendingActionAge) * 1000
    pendingNotificationTaps.removeAll { $0.tappedAt < cutoffMs }
  }

  /// Show remote alerts while the app is in the foreground (iOS hides them
  /// by default), so they can be tapped there too. Local notifications keep
  /// whatever presentation the previous delegate chooses.
  public func userNotificationCenter(
    _ center: UNUserNotificationCenter,
    willPresent notification: UNNotification,
    withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
  ) {
    if VoipPushPlugin.isRemote(notification) {
      if #available(iOS 14.0, *) {
        completionHandler([.banner, .list, .sound, .badge])
      } else {
        completionHandler([.alert, .sound, .badge])
      }
      return
    }
    if let previous = previousNotificationDelegate,
      previous.responds(
        to: #selector(
          UNUserNotificationCenterDelegate.userNotificationCenter(_:willPresent:withCompletionHandler:)))
    {
      previous.userNotificationCenter?(
        center, willPresent: notification, withCompletionHandler: completionHandler)
    } else {
      completionHandler([])
    }
  }

  public func userNotificationCenter(
    _ center: UNUserNotificationCenter,
    didReceive response: UNNotificationResponse,
    withCompletionHandler completionHandler: @escaping () -> Void
  ) {
    let notification = response.notification
    if VoipPushPlugin.isRemote(notification) {
      if response.actionIdentifier == UNNotificationDefaultActionIdentifier {
        let tap = NotificationTap(
          id: NotificationTap.id(for: notification),
          data: NotificationTap.data(from: notification.request.content.userInfo),
          tappedAt: (Date().timeIntervalSince1970 * 1000).rounded())
        DispatchQueue.main.async { self.enqueueNotificationTap(tap) }
      }
      completionHandler()
      return
    }
    if let previous = previousNotificationDelegate,
      previous.responds(
        to: #selector(
          UNUserNotificationCenterDelegate.userNotificationCenter(_:didReceive:withCompletionHandler:)))
    {
      previous.userNotificationCenter?(
        center, didReceive: response, withCompletionHandler: completionHandler)
    } else {
      completionHandler()
    }
  }
}
