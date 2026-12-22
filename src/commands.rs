use tauri::{command, AppHandle, Runtime, State};

use crate::{
    ActiveCall, DrainedCallActions, DrainedNotificationTaps, NativeMediaSupport, PushRegistration,
    Result, VoipPush,
};

/// Request notification permission, register with APNs/FCM, and return the
/// device token. `async` is load-bearing: it moves the command off the main
/// thread onto Tauri's async runtime, because the native side needs the
/// main thread to show the permission prompt and receive the APNs delegate
/// callback — a sync command deadlocks the app at startup. The blocking
/// native bridge itself runs on the dedicated blocking pool (see
/// `VoipPush::register_for_push`), so it cannot starve async workers.
#[command]
pub(crate) async fn register_for_push<R: Runtime>(
    _app: AppHandle<R>,
    voip_push: State<'_, VoipPush<R>>,
) -> Result<PushRegistration> {
    voip_push.register_for_push().await
}

/// Read-and-clear the queue of Answer/Decline/End taps made on the native
/// call surfaces. Returns an empty list on desktop.
#[command]
pub(crate) async fn drain_pending_call_actions<R: Runtime>(
    _app: AppHandle<R>,
    voip_push: State<'_, VoipPush<R>>,
) -> Result<DrainedCallActions> {
    voip_push.drain_pending_call_actions().await
}

/// Read-and-clear the queue of taps on ordinary (non-call) push
/// notifications. Returns an empty list on desktop.
#[command]
pub(crate) async fn drain_pending_notification_taps<R: Runtime>(
    _app: AppHandle<R>,
    voip_push: State<'_, VoipPush<R>>,
) -> Result<DrainedNotificationTaps> {
    voip_push.drain_pending_notification_taps().await
}

/// Dismiss the native call UI (CallKit / Telecom) for a call the webview
/// reports as over. No-op on desktop.
#[command]
pub(crate) async fn end_call<R: Runtime>(
    _app: AppHandle<R>,
    voip_push: State<'_, VoipPush<R>>,
    call_id: String,
) -> Result<()> {
    voip_push.end_call(call_id).await
}

/// Store (or clear, with `null`) the backend credential for native call
/// audio, and report whether the app ships a native media engine.
#[command]
pub(crate) async fn configure_native_media<R: Runtime>(
    _app: AppHandle<R>,
    voip_push: State<'_, VoipPush<R>>,
    credential: Option<String>,
) -> Result<NativeMediaSupport> {
    voip_push.configure_native_media(credential).await
}

/// The call whose audio the native media engine is carrying, if any.
#[command]
pub(crate) async fn get_active_call<R: Runtime>(
    _app: AppHandle<R>,
    voip_push: State<'_, VoipPush<R>>,
) -> Result<ActiveCall> {
    voip_push.get_active_call().await
}

#[command]
pub(crate) async fn set_call_muted<R: Runtime>(
    _app: AppHandle<R>,
    voip_push: State<'_, VoipPush<R>>,
    call_id: String,
    muted: bool,
) -> Result<()> {
    voip_push.set_call_muted(call_id, muted).await
}

#[command]
pub(crate) async fn send_call_digits<R: Runtime>(
    _app: AppHandle<R>,
    voip_push: State<'_, VoipPush<R>>,
    call_id: String,
    digits: String,
) -> Result<()> {
    voip_push.send_call_digits(call_id, digits).await
}

#[command]
pub(crate) async fn set_call_speaker<R: Runtime>(
    _app: AppHandle<R>,
    voip_push: State<'_, VoipPush<R>>,
    call_id: String,
    on: bool,
) -> Result<()> {
    voip_push.set_call_speaker(call_id, on).await
}
