//! The DNS tab: its servers, and the scan for resolvers that work here.

use freeport_engine::engine::dns::servers::Listed;
use freeport_engine::engine::dns::{self, Scan};
use freeport_engine::model::Protocol;
use serde::Serialize;
use tauri::State;

use crate::Shared;

#[derive(Serialize)]
pub struct DnsView {
    available: bool,
    #[serde(flatten)]
    listed: Listed,
    scan: Option<Scan>,
}

#[tauri::command]
pub fn dns_view(session: State<'_, Shared>) -> Result<DnsView, String> {
    let engine = session.engine().map_err(|error| format!("{error:#}"))?;
    Ok(DnsView { available: dns::is_available(), listed: engine.dns().servers.listed(), scan: engine.dns().last_scan() })
}

/// Adds the servers found in `text`; answers how many were new.
#[tauri::command]
pub async fn dns_add(session: State<'_, Shared>, text: String) -> Result<usize, String> {
    let engine = session.engine().map_err(|error| format!("{error:#}"))?;
    let added = engine.dns().servers.add(&text);
    if added > 0 {
        reconnect(&session).await?;
    }
    Ok(added)
}

#[tauri::command]
pub async fn dns_remove(session: State<'_, Shared>, zone: String) -> Result<(), String> {
    let engine = session.engine().map_err(|error| format!("{error:#}"))?;
    let used = engine.dns().servers.listed().selected.as_ref() == Some(&zone);
    engine.dns().servers.remove(&zone);
    if used {
        reconnect(&session).await?;
    }
    Ok(())
}

/// Chooses the server that carries the session, or the first that answers with None.
#[tauri::command]
pub async fn dns_select(session: State<'_, Shared>, zone: Option<String>) -> Result<(), String> {
    let engine = session.engine().map_err(|error| format!("{error:#}"))?;
    engine.dns().servers.select(zone);
    reconnect(&session).await
}

/// Starts the scan, or stops the one that runs.
#[tauri::command]
pub fn dns_scan(session: State<'_, Shared>) -> Result<(), String> {
    let engine = session.engine().map_err(|error| format!("{error:#}"))?;
    if engine.dns().last_scan().is_some_and(|scan| scan.running) {
        engine.dns().stop_scan();
        return Ok(());
    }
    tauri::async_runtime::spawn(async move { engine.dns().scan().await });
    Ok(())
}

/// Starts a running DNS session over with the servers as they are now.
async fn reconnect(session: &Shared) -> Result<(), String> {
    let engine = session.engine().map_err(|error| format!("{error:#}"))?;
    let running = {
        let watch = engine.watch();
        let status = watch.borrow();
        status.phase.is_engaged() && status.protocol == Some(Protocol::Dns)
    };
    if running {
        session.connect().await.map_err(|error| format!("{error:#}"))?;
    }
    Ok(())
}
