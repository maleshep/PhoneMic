//! PhoneMic for Windows: a small window around the server that receives the phone's voice.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod audio;
mod net;
mod pairing;
mod server;

use std::path::PathBuf;
use std::sync::Arc;

use server::{Options, Shared, Snapshot};
use tauri::menu::{Menu, MenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{AppHandle, Manager, WindowEvent};

#[tauri::command]
fn state(shared: tauri::State<'_, Arc<Shared>>) -> Snapshot {
    shared.snapshot()
}

/// An exe placed beside an existing setup keeps its pairing; otherwise it uses the user's profile.
fn data_folder() -> PathBuf {
    let beside = std::env::current_exe()
        .ok()
        .and_then(|exe| exe.parent().map(|folder| folder.join("data")));
    match beside {
        Some(folder) if folder.join("token.txt").exists() => folder,
        _ => std::env::var_os("LOCALAPPDATA")
            .map(PathBuf::from)
            .unwrap_or_else(std::env::temp_dir)
            .join("PhoneMic"),
    }
}

/// `--port N`, `--data FOLDER` and `--no-audio` exist for testing.
fn options() -> Options {
    let mut options = Options { port: 8443, data: data_folder(), audio: true };
    let mut args = std::env::args().skip(1);
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--port" => options.port = args.next().and_then(|v| v.parse().ok()).unwrap_or(options.port),
            "--data" => options.data = args.next().map(PathBuf::from).unwrap_or(options.data),
            "--no-audio" => options.audio = false,
            _ => {}
        }
    }
    options
}

/// Brings the window back from the tray.
fn show(app: &AppHandle) {
    if let Some(window) = app.get_webview_window("main") {
        let _ = window.show();
        let _ = window.unminimize();
        let _ = window.set_focus();
    }
}

/// The tray icon is how you get the window back, or really quit.
fn tray(app: &tauri::App) -> tauri::Result<()> {
    let open = MenuItem::with_id(app, "open", "Open PhoneMic", true, None::<&str>)?;
    let quit = MenuItem::with_id(app, "quit", "Quit PhoneMic", true, None::<&str>)?;
    let mut icon = TrayIconBuilder::new()
        .tooltip("PhoneMic")
        .menu(&Menu::with_items(app, &[&open, &quit])?)
        .show_menu_on_left_click(false)
        .on_menu_event(|app, event| match event.id.as_ref() {
            "open" => show(app),
            "quit" => app.exit(0),
            _ => {}
        })
        .on_tray_icon_event(|tray, event| {
            if let TrayIconEvent::Click { button: MouseButton::Left, button_state: MouseButtonState::Up, .. } = event {
                show(tray.app_handle());
            }
        });
    if let Some(image) = app.default_window_icon() {
        icon = icon.icon(image.clone());
    }
    icon.build(app)?;
    Ok(())
}

fn main() {
    let shared = Arc::new(Shared::default());
    // Test runs use their own port or data folder, and mustn't wake the copy you're using.
    let testing = std::env::args().len() > 1;

    let mut builder = tauri::Builder::default();
    if !testing {
        // Opening PhoneMic again shows the running copy. This must be the first plugin.
        builder = builder.plugin(tauri_plugin_single_instance::init(|app, _, _| show(app)));
    }
    let server_state = shared.clone();
    let result = builder
        .manage(shared)
        .invoke_handler(tauri::generate_handler![state])
        .setup(move |app| {
            // Started here, so a second copy has already left before it could claim the port.
            server::start(options(), server_state);
            tray(app)?;
            Ok(())
        })
        .on_window_event(|window, event| {
            // Closing the window keeps the mic connection running in the tray.
            if let WindowEvent::CloseRequested { api, .. } = event {
                api.prevent_close();
                let _ = window.hide();
            }
        })
        .run(tauri::generate_context!());

    if let Err(error) = result {
        message_box(&format!(
            "The PhoneMic window could not open.\n\n{error}\n\nIt needs the Microsoft Edge WebView2 Runtime."
        ));
        std::process::exit(1);
    }
}

fn message_box(text: &str) {
    use windows_sys::Win32::UI::WindowsAndMessaging::{MessageBoxW, MB_ICONERROR};
    let wide = |s: &str| s.encode_utf16().chain(Some(0)).collect::<Vec<u16>>();
    // SAFETY: both strings are null-terminated and live until the call returns.
    unsafe { MessageBoxW(std::ptr::null_mut(), wide(text).as_ptr(), wide("PhoneMic").as_ptr(), MB_ICONERROR) };
}
