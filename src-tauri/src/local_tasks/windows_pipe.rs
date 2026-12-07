use std::mem::size_of;
use std::os::windows::io::{FromRawHandle, OwnedHandle};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Duration;

use tauri::Manager;
use tokio::io::{AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::windows::named_pipe::{NamedPipeServer, ServerOptions};
use tokio::sync::Semaphore;
use windows::core::{PCWSTR, PWSTR};
use windows::Win32::Foundation::{LocalFree, HANDLE, HLOCAL};
use windows::Win32::Security::Authorization::{
    ConvertSidToStringSidW, ConvertStringSecurityDescriptorToSecurityDescriptorW, SDDL_REVISION_1,
};
use windows::Win32::Security::{
    GetTokenInformation, TokenLogonSid, PSECURITY_DESCRIPTOR, SECURITY_ATTRIBUTES, TOKEN_GROUPS,
    TOKEN_QUERY,
};
use windows::Win32::System::Threading::{GetCurrentProcess, OpenProcessToken};

use super::{dispatch, protocol, state};
use crate::AppState;

struct Bridge {
    id: String,
    ready: Arc<AtomicBool>,
}

pub(super) fn available_id(app: &tauri::AppHandle) -> Result<String, String> {
    app.try_state::<Bridge>()
        .filter(|bridge| bridge.ready.load(Ordering::Acquire))
        .map(|bridge| bridge.id.clone())
        .ok_or_else(|| "TASK_MCP_HOST_UNAVAILABLE".into())
}

fn logon_sid() -> Result<String, String> {
    unsafe {
        let mut token = HANDLE::default();
        OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &mut token)
            .map_err(|error| error.to_string())?;
        let _token_guard = OwnedHandle::from_raw_handle(token.0);
        let mut required = 0;
        let _ = GetTokenInformation(token, TokenLogonSid, None, 0, &mut required);
        let mut buffer = vec![0usize; (required as usize).div_ceil(size_of::<usize>())];
        GetTokenInformation(
            token,
            TokenLogonSid,
            Some(buffer.as_mut_ptr().cast()),
            required,
            &mut required,
        )
        .map_err(|error| error.to_string())?;
        if (required as usize) < size_of::<TOKEN_GROUPS>() {
            return Err("TASK_WINDOWS_LOGON_UNAVAILABLE".into());
        }
        let groups = &*buffer.as_ptr().cast::<TOKEN_GROUPS>();
        if groups.GroupCount != 1 {
            return Err("TASK_WINDOWS_LOGON_UNAVAILABLE".into());
        }
        let mut text = PWSTR::null();
        ConvertSidToStringSidW(groups.Groups[0].Sid, &mut text)
            .map_err(|error| error.to_string())?;
        let result = text.to_string();
        let _ = LocalFree(Some(HLOCAL(text.0.cast())));
        result.map_err(|error| error.to_string())
    }
}

fn pipe(address: &str, sid: &str, first: bool) -> Result<NamedPipeServer, String> {
    let dacl: Vec<u16> = format!("D:P(A;;GA;;;{sid})\0").encode_utf16().collect();
    let mut descriptor = PSECURITY_DESCRIPTOR::default();
    unsafe {
        ConvertStringSecurityDescriptorToSecurityDescriptorW(
            PCWSTR(dacl.as_ptr()),
            SDDL_REVISION_1,
            &mut descriptor,
            None,
        )
        .map_err(|error| error.to_string())?;
        let mut attributes = SECURITY_ATTRIBUTES {
            nLength: size_of::<SECURITY_ATTRIBUTES>() as u32,
            lpSecurityDescriptor: descriptor.0,
            bInheritHandle: false.into(),
        };
        let result = ServerOptions::new()
            .first_pipe_instance(first)
            .reject_remote_clients(true)
            .create_with_security_attributes_raw(
                address,
                (&mut attributes as *mut SECURITY_ATTRIBUTES).cast(),
            );
        let _ = LocalFree(Some(HLOCAL(descriptor.0)));
        result.map_err(|error| error.to_string())
    }
}

pub(super) fn start(app: &tauri::AppHandle) -> Result<(), String> {
    let id = state::bridge_id(&app.state::<AppState>().db)?;
    let address = protocol::address(&id)?;
    let sid = logon_sid()?;
    let ready = Arc::new(AtomicBool::new(false));
    app.manage(Bridge {
        id,
        ready: ready.clone(),
    });
    let app = app.clone();
    tauri::async_runtime::spawn(async move {
        let result = listen(&app, &address, &sid, &ready).await;
        ready.store(false, Ordering::Release);
        if let Err(error) = result {
            eprintln!("[local-tasks] {error}");
        }
    });
    Ok(())
}

async fn listen(
    app: &tauri::AppHandle,
    address: &str,
    sid: &str,
    ready: &AtomicBool,
) -> Result<(), String> {
    let mut pending = pipe(address, sid, true)?;
    ready.store(true, Ordering::Release);
    super::notify(app);
    let capacity = Arc::new(Semaphore::new(8));
    loop {
        let connected = pending.connect().await;
        let next = pipe(address, sid, false)?;
        let client = std::mem::replace(&mut pending, next);
        if connected.is_err() {
            continue;
        }
        let Ok(slot) = capacity.clone().try_acquire_owned() else {
            continue;
        };
        let app = app.clone();
        tauri::async_runtime::spawn(async move {
            let _slot = slot;
            let _ = tokio::time::timeout(Duration::from_secs(15), request(&app, client)).await;
        });
    }
}

async fn request(app: &tauri::AppHandle, client: NamedPipeServer) {
    let mut stream = BufReader::new(client);
    let Some(raw) = protocol::frame(&mut stream).await else {
        return;
    };
    let reply: protocol::Reply = match serde_json::from_slice::<protocol::Envelope>(&raw) {
        Ok(envelope) if envelope.token.len() == 64 => dispatch(app, envelope).await,
        Ok(_) => Err("TASK_UNAUTHORIZED".into()),
        Err(_) => Err("INVALID_TASK_REQUEST".into()),
    };
    if let Ok(mut encoded) = serde_json::to_vec(&reply) {
        encoded.push(b'\n');
        if stream.get_mut().write_all(&encoded).await.is_ok() {
            let mut byte = [0];
            let _ = tokio::time::timeout(Duration::from_secs(1), stream.read(&mut byte)).await;
        }
    }
}

#[cfg(test)]
mod tests {
    #[tokio::test]
    async fn native_pipe_accepts_the_current_windows_logon() {
        use super::*;
        use tokio::net::windows::named_pipe::ClientOptions;
        let address = protocol::address(&uuid::Uuid::new_v4().simple().to_string()).unwrap();
        let server = pipe(&address, &logon_sid().unwrap(), true).unwrap();
        let mut client = ClientOptions::new().open(&address).unwrap();
        server.connect().await.unwrap();
        client.write_all(b"local\n").await.unwrap();
        assert_eq!(
            protocol::frame(&mut BufReader::new(server)).await.unwrap(),
            b"local\n"
        );
    }
}
