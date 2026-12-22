# Changelog

All notable changes to this project will be documented in this file.
The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/).

## [Unreleased]

### Changed

- iOS: the plugin is now the `UNUserNotificationCenter` delegate. Local
  notifications are forwarded to the previous delegate; remote alerts are
  shown as banners while the app is in the foreground instead of being
  hidden.
- Android: FCM notification messages that arrive while the app is in the
  foreground are now drawn (they were dropped), so they can be tapped. They
  use FCM's `default_notification_icon` metadata (or a bundled monochrome
  bell), never the launcher icon.

### Fixed

- iOS: `end_call` on an answered call now waits (bounded, 2 s) for CallKit's
  `didActivate` before reporting the end, and resolves only once the end is
  reported. Ending the call mid-activation left the audio session held with
  no `didDeactivate` to follow, so a webview that then started its own
  audio ran silently (two-way dead air until the app was backgrounded). A
  `didActivate` that still lands with no live call is released
  (`setActive(false)`) and reported to the webview as `audio_session
  { active: false }`.

### Added

- Native call audio: an app-provided media engine can carry an answered
  call's audio in the app process, so the user talks straight from the lock
  screen and the system call stays up for the whole conversation. New
  commands `configure_native_media`, `get_active_call`, `set_call_muted`,
  `send_call_digits`, `set_call_speaker` and the `native_call` event (all in
  `voip-push:default`); answer actions gain `nativeMedia` and `context`. The
  plugin links no VoIP SDK; without an engine nothing changes. See the README.
- Alert-notification taps: a tap on an ordinary (non-call) push
  notification is queued as `{ id, data, tappedAt }` and announced with a
  `notification_tap` event, for foreground, background and cold-launch taps
  on iOS and Android. Drain with the new `drain_pending_notification_taps`
  command (allowed by `voip-push:default`); guest-js adds
  `onNotificationTap` and `drainPendingNotificationTaps`. Call-ring
  behavior is unchanged. Tap ids are unique per delivered notification;
  nested iOS payload values are JSON-encoded; Android persists the queue
  so a tap survives process death. The `notification_tap` event is a
  payload-free signal; tap data is only returned by the drain command, so a
  window granted `voip-push:minimal` (which may listen) can't read it.

- Native answer callback: ring pushes may carry an optional `answer_url`.
  When the user answers on the native call UI, the plugin POSTs
  `{ call_id, join_token, device_id }` to it directly (iOS inside a
  background task), so the server learns of a lock-screen answer without
  waiting for the webview. Absent/empty `answer_url` keeps the old behavior.
- Cancel-before-ring tombstones: a cancel for a call not yet rung
  suppresses a matching ring that arrives within 60 seconds.
- iOS: the shared `AVAudioSession` is configured for a voice call
  (`.playAndRecord` / `.voiceChat`, Bluetooth allowed) before every
  `reportNewIncomingCall` and on Answer, and CallKit's
  `didActivate` / `didDeactivate` callbacks are forwarded to the webview as
  the `audio_session` event (`{ active: boolean }`; `onAudioSession` in
  `guest-js`) so WebRTC audio can start the moment the session is live.
- Initial release: APNs/FCM push-token acquisition (`register_for_push`),
  native incoming-call UI (CallKit on iOS, self-managed Telecom +
  CallStyle notification on Android), and a durable Answer/Decline/End
  action bridge to the webview (`drain_pending_call_actions`, `end_call`).
- Typed JavaScript bindings in `guest-js` (`tauri-plugin-voip-push-api`).
- `voip-push:minimal` permission set for windows that load remote content
  (token registration + rotation events only).
- Rust command handlers for the full command surface; the blocking native
  bridge runs on the async runtime's blocking pool.

### Changed

- iOS: a `ring` for a `call_id` that is already ringing (or answered) on
  this device is ignored instead of raising a second CallKit call and
  orphaning the first. Android already dropped duplicate rings.
- A cancel for a call answered on this device is only ignored when its
  `reason` contains `answer`; any other reason (caller hung up, ring timed
  out) now ends the native call and queues an `end` action for the webview.

### Security

- Pending call actions are deduped, capped at 50, and expire after 24
  hours on both platforms, so join tokens cannot accumulate indefinitely.
- Durability-critical Android writes (`saveRing`, `markAnswered`,
  `enqueueAction`) use synchronous `commit()` so an Answer tap survives
  immediate process death.
