const COMMANDS: &[&str] = &[
    "register_for_push",
    // VoIP + native call bridge. `register_listener`/`remove_listener`
    // back the webview's `addPluginListener` (voip_token / fcm_token /
    // call_action / notification_tap events); the others route through the Rust command
    // handlers in src/commands.rs.
    "register_listener",
    "remove_listener",
    "drain_pending_call_actions",
    "drain_pending_notification_taps",
    "end_call",
    // Native call audio (app-provided media engine).
    "configure_native_media",
    "get_active_call",
    "set_call_muted",
    "send_call_digits",
    "set_call_speaker",
];

fn main() {
    // Native source changes must retrigger the build (swift-rs compiles the
    // ios/ package into the Rust staticlib on iOS targets; the android/
    // library project is linked into the app's Gradle build by the Tauri CLI).
    println!("cargo:rerun-if-changed=ios/Sources/VoipPushPlugin.swift");
    println!("cargo:rerun-if-changed=ios/Sources/MediaEngine.swift");
    println!("cargo:rerun-if-changed=ios/Package.swift");
    println!("cargo:rerun-if-changed=android/src/main");

    tauri_plugin::Builder::new(COMMANDS)
        .ios_path("ios")
        .android_path("android")
        .build();
}
