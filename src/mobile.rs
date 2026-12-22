use serde::de::DeserializeOwned;
use serde::Serialize;
use tauri::{
    plugin::{PluginApi, PluginHandle},
    AppHandle, Runtime,
};

use crate::{
    ActiveCall, DrainedCallActions, DrainedNotificationTaps, NativeMediaSupport, PushRegistration,
};

#[cfg(target_os = "ios")]
tauri::ios_plugin_binding!(init_plugin_voip_push);

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct EndCallArgs {
    call_id: String,
}

#[derive(Serialize)]
struct ConfigureNativeMediaArgs {
    credential: Option<String>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct SetCallMutedArgs {
    call_id: String,
    muted: bool,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct SendCallDigitsArgs {
    call_id: String,
    digits: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct SetCallSpeakerArgs {
    call_id: String,
    on: bool,
}

/// Handle to the native plugin class (ios/Sources/VoipPushPlugin.swift or
/// android/src/main/java/com/voippush/VoipPushPlugin.kt).
pub struct VoipPush<R: Runtime>(PluginHandle<R>);

impl<R: Runtime> VoipPush<R> {
    pub fn init<C: DeserializeOwned>(
        _app: &AppHandle<R>,
        api: PluginApi<R, C>,
    ) -> crate::Result<Self> {
        #[cfg(target_os = "ios")]
        let handle = api.register_ios_plugin(init_plugin_voip_push)?;
        #[cfg(target_os = "android")]
        let handle = api.register_android_plugin("com.voippush", "VoipPushPlugin")?;
        Ok(Self(handle))
    }

    pub async fn register_for_push(&self) -> crate::Result<PushRegistration> {
        self.run_blocking::<PushRegistration, _>("registerForPush", ())
            .await
    }

    pub async fn drain_pending_call_actions(&self) -> crate::Result<DrainedCallActions> {
        self.run_blocking::<DrainedCallActions, _>("drainPendingCallActions", ())
            .await
    }

    pub async fn drain_pending_notification_taps(&self) -> crate::Result<DrainedNotificationTaps> {
        self.run_blocking::<DrainedNotificationTaps, _>("drainPendingNotificationTaps", ())
            .await
    }

    pub async fn end_call(&self, call_id: String) -> crate::Result<()> {
        self.run_blocking::<(), _>("endCall", EndCallArgs { call_id })
            .await
    }

    pub async fn configure_native_media(
        &self,
        credential: Option<String>,
    ) -> crate::Result<NativeMediaSupport> {
        self.run_blocking::<NativeMediaSupport, _>(
            "configureNativeMedia",
            ConfigureNativeMediaArgs { credential },
        )
        .await
    }

    pub async fn get_active_call(&self) -> crate::Result<ActiveCall> {
        self.run_blocking::<ActiveCall, _>("getActiveCall", ()).await
    }

    pub async fn set_call_muted(&self, call_id: String, muted: bool) -> crate::Result<()> {
        self.run_blocking::<(), _>("setCallMuted", SetCallMutedArgs { call_id, muted })
            .await
    }

    pub async fn send_call_digits(&self, call_id: String, digits: String) -> crate::Result<()> {
        self.run_blocking::<(), _>("sendCallDigits", SendCallDigitsArgs { call_id, digits })
            .await
    }

    pub async fn set_call_speaker(&self, call_id: String, on: bool) -> crate::Result<()> {
        self.run_blocking::<(), _>("setCallSpeaker", SetCallSpeakerArgs { call_id, on })
            .await
    }

    /// `run_mobile_plugin` blocks until the native side responds (up to 30s
    /// for APNs token acquisition), so run it on the dedicated blocking pool
    /// instead of tying up one of the async runtime's worker threads.
    async fn run_blocking<T, A>(&self, command: &'static str, args: A) -> crate::Result<T>
    where
        T: DeserializeOwned + Send + 'static,
        A: Serialize + Send + 'static,
    {
        let handle = self.0.clone();
        tauri::async_runtime::spawn_blocking(move || {
            handle
                .run_mobile_plugin::<T>(command, args)
                .map_err(crate::Error::from)
        })
        .await?
    }
}
