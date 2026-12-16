//! The V2Ray tab: the person's own configs and subscriptions, the public
//! pool's list, QR codes and the clipboard. It connects on its own path,
//! apart from the protocols on Home.

use std::time::Duration;

use freeport_engine::engine::configs::mine::{Added, View};
use freeport_engine::engine::configs::names::Listed;
use freeport_engine::engine::Phase;
use freeport_engine::model::Protocol;
use tauri::State;

use crate::Shared;

/// Subscriptions that are due are fetched again this often.
const AUTO_UPDATE_EVERY: Duration = Duration::from_secs(30 * 60);
/// The first look waits for the window and a possible session to settle.
const AUTO_UPDATE_FIRST: Duration = Duration::from_secs(20);
/// A QR image larger than this many pixels is refused.
const MAX_QR_PIXELS: usize = 4_000_000;

/// The local SOCKS port to fetch through while a session runs, so a filtered
/// subscription address still loads.
fn via(session: &Shared) -> Option<u16> {
    let engine = session.engine().ok()?;
    let connected = matches!(engine.watch().borrow().phase, Phase::Connected);
    connected.then(|| session.settings().socks_port)
}

fn running_mine(session: &Shared) -> bool {
    session.engine().is_ok_and(|engine| {
        let watch = engine.watch();
        let status = watch.borrow();
        status.phase.is_engaged() && status.protocol == Some(Protocol::Mine)
    })
}

#[tauri::command]
pub fn mine_view(session: State<'_, Shared>) -> Result<View, String> {
    session.engine().map(|engine| engine.mine().view()).map_err(|error| format!("{error:#}"))
}

#[tauri::command]
pub async fn mine_add(session: State<'_, Shared>, text: String) -> Result<Added, String> {
    let engine = session.engine().map_err(|error| format!("{error:#}"))?;
    Ok(engine.mine().add(&text, via(&session)).await)
}

/// Fetches one subscription again; the error, if any, is returned.
#[tauri::command]
pub async fn mine_update(session: State<'_, Shared>, id: String) -> Result<Option<String>, String> {
    let engine = session.engine().map_err(|error| format!("{error:#}"))?;
    Ok(engine.mine().update(&id, via(&session)).await)
}

#[tauri::command]
pub async fn mine_update_all(session: State<'_, Shared>) -> Result<(), String> {
    let engine = session.engine().map_err(|error| format!("{error:#}"))?;
    engine.mine().update_all(false, via(&session)).await;
    Ok(())
}

#[tauri::command]
pub fn mine_remove_subscription(session: State<'_, Shared>, id: String) -> Result<(), String> {
    let engine = session.engine().map_err(|error| format!("{error:#}"))?;
    engine.mine().remove_subscription(&id);
    Ok(())
}

#[tauri::command]
pub fn mine_set_auto(session: State<'_, Shared>, id: String, enabled: bool) -> Result<(), String> {
    let engine = session.engine().map_err(|error| format!("{error:#}"))?;
    engine.mine().set_auto_update(&id, enabled);
    Ok(())
}

#[tauri::command]
pub fn mine_remove_config(session: State<'_, Shared>, key: String) -> Result<(), String> {
    let engine = session.engine().map_err(|error| format!("{error:#}"))?;
    engine.mine().remove_config(&key);
    Ok(())
}

#[tauri::command]
pub fn mine_remove_failed(session: State<'_, Shared>) -> Result<(), String> {
    let engine = session.engine().map_err(|error| format!("{error:#}"))?;
    engine.mine().remove_failed();
    Ok(())
}

/// Chooses the config that carries the session (none: the quickest tested
/// one), and moves a running session of these configs onto it.
#[tauri::command]
pub async fn mine_select(session: State<'_, Shared>, key: Option<String>) -> Result<(), String> {
    let engine = session.engine().map_err(|error| format!("{error:#}"))?;
    engine.mine().select(key);
    if running_mine(&session) {
        session.connect().await.map_err(|error| format!("{error:#}"))?;
    }
    Ok(())
}

/// Tests `keys`, or a subscription's configs, or every config when both are
/// empty. It runs in the background; the view shows which are being tested.
#[tauri::command]
pub fn mine_test(session: State<'_, Shared>, source: Option<String>, keys: Vec<String>, speed: bool) -> Result<(), String> {
    let engine = session.engine().map_err(|error| format!("{error:#}"))?;
    let keys = match (keys.is_empty(), source) {
        (true, Some(source)) => engine.mine().keys_of(Some(&source)),
        _ => keys,
    };
    tauri::async_runtime::spawn(async move { engine.mine().test(keys, speed).await });
    Ok(())
}

/// The public config picked from the list; None for automatic.
#[tauri::command]
pub fn public_pinned(session: State<'_, Shared>) -> Option<String> {
    session.engine().ok().and_then(|engine| engine.pinned_public())
}

/// Picks a public config, or automatic with None; the window reconnects a live session.
#[tauri::command]
pub fn public_pin(session: State<'_, Shared>, id: Option<String>) -> Result<(), String> {
    session.engine().map(|engine| engine.pin_public(id)).map_err(|error| format!("{error:#}"))
}

#[tauri::command]
pub fn public_configs(session: State<'_, Shared>) -> Vec<Listed> {
    session.engine().map(|engine| engine.public_configs()).unwrap_or_default()
}

/// The clipboard's text, read here: the page may not read it itself.
#[tauri::command]
pub async fn clipboard_text() -> Result<String, String> {
    tauri::async_runtime::spawn_blocking(read_clipboard)
        .await
        .map_err(|error| error.to_string())?
        .map_err(|error| format!("could not read the clipboard: {error}"))
}

fn read_clipboard() -> std::io::Result<String> {
    #[cfg(target_os = "macos")]
    let mut command = std::process::Command::new("pbpaste");
    #[cfg(windows)]
    let mut command = {
        use std::os::windows::process::CommandExt;
        let mut command = std::process::Command::new("powershell");
        command
            .args(["-NoProfile", "-NonInteractive", "-Command", "[Console]::OutputEncoding=[Text.Encoding]::UTF8; Get-Clipboard -Raw"])
            .creation_flags(0x0800_0000);
        command
    };
    #[cfg(not(any(target_os = "macos", windows)))]
    let mut command = {
        let mut command = std::process::Command::new("xclip");
        command.args(["-selection", "clipboard", "-o"]);
        command
    };
    let output = command.output()?;
    Ok(String::from_utf8_lossy(&output.stdout).into_owned())
}

/// A QR code of `text` as an SVG the page draws.
#[tauri::command]
pub fn qr_svg(text: String) -> Result<String, String> {
    let code = qrcode::QrCode::with_error_correction_level(text.as_bytes(), qrcode::EcLevel::L).map_err(|error| error.to_string())?;
    Ok(code
        .render::<qrcode::render::svg::Color>()
        .min_dimensions(240, 240)
        .quiet_zone(true)
        .dark_color(qrcode::render::svg::Color("#000000"))
        .light_color(qrcode::render::svg::Color("#ffffff"))
        .build())
}

/// Reads the QR codes in a picture, sent as one grey byte per pixel.
#[tauri::command]
pub fn qr_read(width: usize, height: usize, grey: Vec<u8>) -> Result<Vec<String>, String> {
    if width == 0 || height == 0 || width.saturating_mul(height) > MAX_QR_PIXELS || grey.len() != width * height {
        return Err("the picture could not be read".into());
    }
    let mut image = rqrr::PreparedImage::prepare_from_greyscale(width, height, |x, y| grey[y * width + x]);
    let found: Vec<String> = image.detect_grids().into_iter().filter_map(|grid| grid.decode().ok().map(|(_, text)| text)).collect();
    Ok(found)
}

/// Fetches due subscriptions again while the app runs.
pub fn keep_updated(session: Shared) {
    tauri::async_runtime::spawn(async move {
        tokio::time::sleep(AUTO_UPDATE_FIRST).await;
        loop {
            if let Ok(engine) = session.engine() {
                engine.mine().update_all(true, via(&session)).await;
            }
            tokio::time::sleep(AUTO_UPDATE_EVERY).await;
        }
    });
}
