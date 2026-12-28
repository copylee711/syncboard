//! Windows notifications (toasts) for things that arrive from the phone. Windows draws
//! them; SyncBoard keeps nothing in memory for them.
//!
//! Windows shows toasts only for an AppUserModelID it knows. A portable exe has none, so
//! SyncBoard registers one under HKCU\Software\Classes\AppUserModelId (name and icon on
//! toasts) and puts a Start-menu shortcut carrying it: recent Windows 11 builds accept toasts
//! for a registry-only ID but never display them.

use std::sync::{mpsc, OnceLock};
use windows::Win32::System::WinRT::{RoActivateInstance, RoInitialize, RoUninitialize, RO_INIT_MULTITHREADED};
use windows::core::HSTRING;
use windows::Data::Xml::Dom::XmlDocument;
use windows::UI::Notifications::{ToastNotification, ToastNotificationManager};
use winreg::enums::HKEY_CURRENT_USER;
use winreg::RegKey;

const AUMID: &str = "SyncBoard.Desktop";
static ICON: &[u8] = include_bytes!("../icons/128x128.png");

fn register() -> bool {
    static DONE: OnceLock<bool> = OnceLock::new();
    *DONE.get_or_init(|| {
        let icon = std::env::var_os("LOCALAPPDATA")
            .map(|d| std::path::PathBuf::from(d).join("SyncBoard").join("toast-icon.png"));
        if let Some(p) = &icon {
            let _ = std::fs::create_dir_all(p.parent().unwrap());
            if std::fs::metadata(p).map(|m| m.len() != ICON.len() as u64).unwrap_or(true) {
                let _ = std::fs::write(p, ICON);
            }
        }
        if let Err(e) = shortcut() {
            eprintln!("[notify] start-menu shortcut: {e}");
        }
        let key = RegKey::predef(HKEY_CURRENT_USER).create_subkey(format!(r"Software\Classes\AppUserModelId\{AUMID}"));
        match key {
            Ok((k, _)) => {
                let _ = k.set_value("DisplayName", &"SyncBoard");
                if let Some(p) = icon {
                    let _ = k.set_value("IconUri", &p.display().to_string());
                }
                true
            }
            Err(e) => {
                eprintln!("[notify] cannot register: {e}");
                false
            }
        }
    })
}

/// %APPDATA%\Microsoft\Windows\Start Menu\Programs\SyncBoard.lnk → this exe, with our AUMID.
fn shortcut() -> windows::core::Result<()> {
    use windows::core::{Interface, HSTRING, PWSTR};
    use windows::Win32::Storage::EnhancedStorage::PKEY_AppUserModel_ID;
    use windows::Win32::System::Com::StructuredStorage::{PropVariantClear, PROPVARIANT};
    use windows::Win32::System::Com::{CoCreateInstance, CoTaskMemAlloc, IPersistFile, CLSCTX_INPROC_SERVER};
    use windows::Win32::System::Variant::VT_LPWSTR;
    use windows::Win32::UI::Shell::PropertiesSystem::IPropertyStore;
    use windows::Win32::UI::Shell::{IShellLinkW, ShellLink};

    let (Some(appdata), Ok(exe)) = (std::env::var_os("APPDATA"), std::env::current_exe()) else { return Ok(()) };
    let lnk = std::path::PathBuf::from(appdata).join(r"Microsoft\Windows\Start Menu\Programs\SyncBoard.lnk");
    unsafe {
        let link: IShellLinkW = CoCreateInstance(&ShellLink, None, CLSCTX_INPROC_SERVER)?;
        link.SetPath(&HSTRING::from(exe.as_os_str()))?;
        if let Some(dir) = exe.parent() {
            link.SetWorkingDirectory(&HSTRING::from(dir.as_os_str()))?;
        }
        let store: IPropertyStore = link.cast()?;
        // A VT_LPWSTR PROPVARIANT; PropVariantClear frees the CoTaskMem string.
        let wide: Vec<u16> = AUMID.encode_utf16().chain(std::iter::once(0)).collect();
        let buf = CoTaskMemAlloc(wide.len() * 2) as *mut u16;
        if buf.is_null() {
            return Err(windows::core::Error::from_win32());
        }
        std::ptr::copy_nonoverlapping(wide.as_ptr(), buf, wide.len());
        let mut pv = PROPVARIANT::default();
        (*pv.Anonymous.Anonymous).vt = VT_LPWSTR;
        (*pv.Anonymous.Anonymous).Anonymous.pwszVal = PWSTR(buf);
        let r = store.SetValue(&PKEY_AppUserModel_ID, &pv).and_then(|_| store.Commit());
        let _ = PropVariantClear(&mut pv);
        r?;
        link.cast::<IPersistFile>()?.Save(&HSTRING::from(lnk.as_os_str()), true)?;
    }
    Ok(())
}

fn xml_escape(s: &str) -> String {
    s.replace('&', "&amp;").replace('<', "&lt;").replace('>', "&gt;").replace('"', "&quot;")
}

type Job = Box<dyn FnOnce() + Send>;

// Keep the apartment alive across notifications. Only owned Rust data crosses
// the queue, never a WinRT object or a reference to the caller's stack.
fn dispatch(job: Job) -> Result<(), String> {
    static WORKER: OnceLock<Result<mpsc::Sender<Job>, String>> = OnceLock::new();
    let worker = WORKER.get_or_init(|| {
        let (tx, rx) = mpsc::channel::<Job>();
        let (ready, startup) = mpsc::channel();
        std::thread::Builder::new().name("notifications".into()).spawn(move || {
            // This fresh thread owns its MTA initialization and all toast objects.
            let init = unsafe { RoInitialize(RO_INIT_MULTITHREADED) };
            if let Err(e) = init {
                let _ = ready.send(Err(e.to_string()));
                return;
            }
            let _ = ready.send(Ok(()));
            for job in rx {
                job();
            }
            unsafe { RoUninitialize() };
        }).map_err(|e| e.to_string())?;
        startup.recv().map_err(|e| e.to_string())??;
        Ok(tx)
    });
    worker.as_ref().map_err(Clone::clone)?.send(job).map_err(|e| e.to_string())
}

pub fn show(title: String, lines: Vec<String>, skip_if_running: Option<String>) {
    let result = dispatch(Box::new(move || {
        if skip_if_running.as_deref().is_some_and(crate::pc_app_running) {
            return;
        }
        if let Err(e) = deliver(&title, &lines) {
            eprintln!("[notify] {e}");
        }
    }));
    if let Err(e) = result {
        eprintln!("[notify] {e}");
    }
}

// The settings page needs the actual result, including Windows policy errors.
pub fn try_show(title: &str, lines: &[&str]) -> Result<(), String> {
    let title = title.to_owned();
    let lines: Vec<_> = lines.iter().map(|s| s.to_string()).collect();
    let (tx, rx) = mpsc::channel();
    dispatch(Box::new(move || {
        let _ = tx.send(deliver(&title, &lines));
    }))?;
    rx.recv().map_err(|e| e.to_string())?
}

fn document(xml: &str) -> windows::core::Result<XmlDocument> {
    use windows::core::{Interface, RuntimeName};
    // #3 crashed dereferencing the cached activation factory in XmlDocument::new.
    // Ask WinRT to activate directly and release the document on this thread.
    let doc: XmlDocument = unsafe { RoActivateInstance(&HSTRING::from(XmlDocument::NAME))? }.cast()?;
    doc.LoadXml(&HSTRING::from(xml))?;
    Ok(doc)
}

fn deliver(title: &str, lines: &[String]) -> Result<(), String> {
    if !register() {
        return Err("无法注册通知（写入注册表失败）".into());
    }
    let text: String = lines.iter().map(|l| format!("<text>{}</text>", xml_escape(l))).collect();
    let xml = format!(
        r#"<toast><visual><binding template="ToastGeneric"><text>{}</text>{text}</binding></visual><audio src="ms-winsoundevent:Notification.SMS"/></toast>"#,
        xml_escape(title)
    );
    let r = (|| -> windows::core::Result<()> {
        let doc = document(&xml)?;
        let toast = ToastNotification::CreateToastNotification(&doc)?;
        let notifier = ToastNotificationManager::CreateToastNotifierWithId(&HSTRING::from(AUMID))?;
        // 0 = Enabled; otherwise turned off for this app, for the user, or by policy.
        // Some Windows builds can't answer for an app without a Start-menu shortcut
        // ("element not found"); showing works anyway.
        let setting = notifier.Setting().map(|s| s.0).unwrap_or(0);
        if setting != 0 {
            return Err(windows::core::Error::new(windows::core::HRESULT(-1), "Windows 已关闭 SyncBoard 的通知，请在「设置 → 系统 → 通知」里打开"));
        }
        notifier.Show(&toast)
    })();
    r.map_err(|e| e.message().to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn repeated_activations_share_one_worker_and_survive_invalid_xml() {
        let (tx, rx) = mpsc::channel();
        for i in 0..100 {
            let tx = tx.clone();
            dispatch(Box::new(move || {
                let xml = if i == 1 { "<toast>" } else { "<toast/>" };
                let result = document(xml).and_then(|doc| ToastNotification::CreateToastNotification(&doc));
                tx.send((std::thread::current().id(), result.is_ok())).unwrap();
            })).unwrap();
        }
        drop(tx);
        let results: Vec<_> = rx.iter().collect();
        assert_eq!(results.len(), 100);
        assert_ne!(results[0].0, std::thread::current().id());
        for (i, (thread, ok)) in results.iter().enumerate() {
            assert_eq!(*thread, results[0].0);
            assert_eq!(*ok, i != 1);
        }
    }
}
