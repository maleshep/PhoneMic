//! PhoneMic for Windows: a small window around the server that receives the phone's voice.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod audio;
mod net;
mod pairing;
mod server;

use std::path::PathBuf;
use std::sync::Arc;

use server::{Options, Shared, Snapshot};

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

fn main() {
    let shared = Arc::new(Shared::default());
    server::start(options(), shared.clone());

    let result = tauri::Builder::default()
        .manage(shared)
        .invoke_handler(tauri::generate_handler![state])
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
