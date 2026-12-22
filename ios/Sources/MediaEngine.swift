import Foundation
import Security

/// The host app's optional native media engine — the code that carries an
/// answered call's audio in this process instead of the webview (see README,
/// "Native call audio"). The app names an `NSObject` subclass in the
/// `VoipPushMediaEngine` Info.plist key; the plugin sends it Objective-C
/// messages and the engine reports call state back as
/// `VoipPushMediaEngineEvent` notifications. The plugin never links the
/// engine's own SDK.
///
/// Engine contract (all called on the main queue):
///   - `connect:` `NSDictionary` — `callId`, `uuid` (CallKit UUID string),
///     `token` (access token), `params` (`[String: String]` connect params)
///   - `disconnect:` `NSString` — call id
///   - `setMuted:` `NSDictionary` — `callId`, `muted` (`NSNumber`)
///   - `sendDigits:` `NSDictionary` — `callId`, `digits`
///   - `setAudioEnabled:` `NSNumber` — CallKit activated / deactivated the
///     audio session; the engine must not touch audio I/O while disabled.
/// Events: `userInfo` with `callId`, `state` (`connecting` | `ringing` |
/// `connected` | `reconnecting` | `reconnected` | `disconnected` | `failed`)
/// and an optional `error` string.
final class MediaEngine {
  static let eventNotification = Notification.Name("VoipPushMediaEngineEvent")
  private static let classKey = "VoipPushMediaEngine"
  private static let selectors = ["connect:", "disconnect:", "setMuted:", "sendDigits:", "setAudioEnabled:"]

  private let engine: NSObject

  private init(_ engine: NSObject) {
    self.engine = engine
  }

  /// The app's engine, or nil when the app ships none (the plugin then keeps
  /// CallKit ring-only and the webview carries the audio).
  static func load() -> MediaEngine? {
    guard let name = Bundle.main.object(forInfoDictionaryKey: classKey) as? String, !name.isEmpty
    else { return nil }
    guard let type = NSClassFromString(name) as? NSObject.Type else {
      NSLog("[voip-push] media engine class %@ not found", name)
      return nil
    }
    let engine = type.init()
    for selector in selectors where !engine.responds(to: NSSelectorFromString(selector)) {
      NSLog("[voip-push] media engine %@ does not implement %@", name, selector)
      return nil
    }
    return MediaEngine(engine)
  }

  func connect(callId: String, uuid: UUID, token: String, params: [String: String]) {
    let request: NSDictionary = [
      "callId": callId, "uuid": uuid.uuidString, "token": token, "params": params,
    ]
    _ = engine.perform(NSSelectorFromString("connect:"), with: request)
  }

  func disconnect(callId: String) {
    _ = engine.perform(NSSelectorFromString("disconnect:"), with: callId as NSString)
  }

  func setMuted(callId: String, muted: Bool) {
    let request: NSDictionary = ["callId": callId, "muted": NSNumber(value: muted)]
    _ = engine.perform(NSSelectorFromString("setMuted:"), with: request)
  }

  func sendDigits(callId: String, digits: String) {
    let request: NSDictionary = ["callId": callId, "digits": digits]
    _ = engine.perform(NSSelectorFromString("sendDigits:"), with: request)
  }

  func setAudioEnabled(_ enabled: Bool) {
    _ = engine.perform(NSSelectorFromString("setAudioEnabled:"), with: NSNumber(value: enabled))
  }
}

/// The device credential the app's backend issued for native media. Kept in
/// the Keychain, readable after first unlock: a ring can arrive while the
/// phone is locked, with the webview (and its storage) not running.
enum MediaCredentialStore {
  private static let service = "voip-push.media-credential"
  private static let account = "default"

  private static var query: [String: Any] {
    [
      kSecClass as String: kSecClassGenericPassword,
      kSecAttrService as String: service,
      kSecAttrAccount as String: account,
    ]
  }

  static func read() -> String? {
    var lookup = query
    lookup[kSecReturnData as String] = true
    lookup[kSecMatchLimit as String] = kSecMatchLimitOne
    var result: AnyObject?
    guard SecItemCopyMatching(lookup as CFDictionary, &result) == errSecSuccess,
      let data = result as? Data
    else { return nil }
    return String(data: data, encoding: .utf8)
  }

  /// Store the credential, or delete it when `value` is nil or empty.
  @discardableResult
  static func write(_ value: String?) -> Bool {
    SecItemDelete(query as CFDictionary)
    guard let value = value, !value.isEmpty, let data = value.data(using: .utf8) else {
      return true
    }
    var item = query
    item[kSecValueData as String] = data
    item[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
    let status = SecItemAdd(item as CFDictionary, nil)
    if status != errSecSuccess {
      NSLog("[voip-push] media credential store failed: %d", Int(status))
    }
    return status == errSecSuccess
  }
}
