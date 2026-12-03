//! [LOCAL-ONLY / NEVER-PR] Remote-desktop paste delivery for Windows.
//!
//! Remote-control clients such as RustDesk do not forward TSF commits or Unicode
//! `SendInput` keystrokes to the remote machine, but they do synchronise the clipboard
//! and forward Ctrl+V. When a dictation starts in one of the configured client
//! processes, the whole session switches to this path:
//!
//! 1. write the final transcript to the local clipboard (verified);
//! 2. wait so the client can synchronise the clipboard to the remote machine;
//! 3. re-check that the captured target is still in the foreground — otherwise keep the
//!    text on the clipboard and never paste into another app;
//! 4. send Ctrl+V;
//! 5. do not restore the previous clipboard (restoring would race the remote sync).
//!
//! Live composition and streaming keystrokes are disabled for such a session by the
//! adapter, so interim transcripts never reach the target and the text is submitted once.
//!
//! Configuration lives in `<data dir>/remote-paste.json` (not synced, machine-specific):
//! `{ "enabled": true, "apps": ["rustdesk"], "clipboardSyncDelayMs": 500 }`.
//! It is re-read when each dictation starts. Logs never contain the transcript text.
//!
//! Ownership is judged by clipboard *content*, not by the clipboard sequence number:
//! the client opens/reads (and may rewrite) the clipboard right after every change in
//! order to sync it, which made a strict sequence/read check fail intermittently and
//! skip Ctrl+V. Busy-clipboard reads and writes are retried.

use std::time::Duration;

use serde::Deserialize;

use super::clipboard_delivery;
use crate::types::{InsertStatus, PasteShortcut};

pub(crate) const CONFIG_FILE_NAME: &str = "remote-paste.json";
const DEFAULT_APPS: &[&str] = &["rustdesk"];
const DEFAULT_SYNC_DELAY_MS: u64 = 500;
const MAX_SYNC_DELAY_MS: u64 = 10_000;
/// Keep the delivery lock briefly after Ctrl+V so the next dictation cannot replace the
/// clipboard while the client is still forwarding this paste.
const POST_PASTE_HOLD_MS: u64 = 300;
/// The client may hold the clipboard open while it reads it for syncing.
const CLIPBOARD_ATTEMPTS: u32 = 10;
const CLIPBOARD_RETRY_MS: u64 = 20;

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct RemotePasteConfig {
    pub(crate) enabled: bool,
    /// Normalised executable names (lowercase, no `.exe`).
    pub(crate) apps: Vec<String>,
    pub(crate) clipboard_sync_delay_ms: u64,
}

impl Default for RemotePasteConfig {
    fn default() -> Self {
        Self {
            enabled: true,
            apps: DEFAULT_APPS.iter().map(|app| (*app).to_string()).collect(),
            clipboard_sync_delay_ms: DEFAULT_SYNC_DELAY_MS,
        }
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct RawConfig {
    enabled: Option<bool>,
    apps: Option<Vec<String>>,
    clipboard_sync_delay_ms: Option<u64>,
}

/// Lowercase, trimmed, without a trailing `.exe`, so `RustDesk.exe` matches `rustdesk`.
pub(crate) fn normalize_app_name(name: &str) -> String {
    let name = name.trim().to_lowercase();
    match name.strip_suffix(".exe") {
        Some(stem) => stem.to_string(),
        None => name,
    }
}

/// Missing keys keep their defaults; an unreadable file falls back to the defaults entirely.
pub(crate) fn parse_config(json: &str) -> RemotePasteConfig {
    let defaults = RemotePasteConfig::default();
    let raw: RawConfig = match serde_json::from_str(json) {
        Ok(raw) => raw,
        Err(error) => {
            log::warn!("[remote-paste] invalid {CONFIG_FILE_NAME}, using defaults: {error}");
            return defaults;
        }
    };
    RemotePasteConfig {
        enabled: raw.enabled.unwrap_or(defaults.enabled),
        apps: raw
            .apps
            .map(|apps| {
                apps.iter()
                    .map(|app| normalize_app_name(app))
                    .filter(|app| !app.is_empty())
                    .collect()
            })
            .unwrap_or(defaults.apps),
        clipboard_sync_delay_ms: raw
            .clipboard_sync_delay_ms
            .unwrap_or(defaults.clipboard_sync_delay_ms)
            .min(MAX_SYNC_DELAY_MS),
    }
}

pub(crate) fn load_config() -> RemotePasteConfig {
    let path = match crate::persistence::data_dir() {
        Ok(dir) => dir.join(CONFIG_FILE_NAME),
        Err(error) => {
            log::warn!("[remote-paste] data dir unavailable, using defaults: {error}");
            return RemotePasteConfig::default();
        }
    };
    match std::fs::read_to_string(&path) {
        Ok(json) => parse_config(&json),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => RemotePasteConfig::default(),
        Err(error) => {
            log::warn!("[remote-paste] cannot read {CONFIG_FILE_NAME}, using defaults: {error}");
            RemotePasteConfig::default()
        }
    }
}

/// The per-session decision, fixed when the dictation starts.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct RemotePastePlan {
    pub(crate) app: String,
    pub(crate) clipboard_sync_delay: Duration,
}

pub(crate) fn plan_for_app(config: &RemotePasteConfig, app_name: &str) -> Option<RemotePastePlan> {
    if !config.enabled {
        return None;
    }
    let app = normalize_app_name(app_name);
    if app.is_empty() || !config.apps.iter().any(|candidate| *candidate == app) {
        return None;
    }
    Some(RemotePastePlan {
        app,
        clipboard_sync_delay: Duration::from_millis(config.clipboard_sync_delay_ms),
    })
}

/// The configured remote-desktop client that owns `pid`, if any. The hotkey hook thread uses
/// this to put its keyboard hook back in front of the client's own key-grabbing hook.
pub(crate) fn remote_app_for_process(pid: u32) -> Option<String> {
    let name = process_exe_name(pid)?;
    plan_for_app(&load_config(), &name).map(|plan| plan.app)
}

fn process_exe_name(pid: u32) -> Option<String> {
    use windows::core::PWSTR;
    use windows::Win32::Foundation::CloseHandle;
    use windows::Win32::System::Threading::{
        OpenProcess, QueryFullProcessImageNameW, PROCESS_NAME_WIN32,
        PROCESS_QUERY_LIMITED_INFORMATION,
    };

    unsafe {
        let process = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid).ok()?;
        let mut path = [0u16; 1024];
        let mut length = path.len() as u32;
        let result = QueryFullProcessImageNameW(
            process,
            PROCESS_NAME_WIN32,
            PWSTR(path.as_mut_ptr()),
            &mut length,
        );
        let _ = CloseHandle(process);
        result.ok()?;
        let name = path[..length as usize]
            .rsplit(|unit| *unit == b'\\' as u16)
            .next()?;
        Some(String::from_utf16_lossy(name))
    }
}

/// Decide from the target captured when the dictation started.
pub(crate) fn plan_for_target(
    target: &crate::selection::SelectionInsertionTarget,
) -> Option<RemotePastePlan> {
    let app = crate::selection::front_app_for_target(target)?;
    let plan = plan_for_app(&load_config(), &app)?;
    log::info!(
        "[remote-paste] session uses clipboard paste app={} sync_delay_ms={}",
        plan.app,
        plan.clipboard_sync_delay.as_millis()
    );
    Some(plan)
}

/// A dictation into a remote-control client must not show partials or type chunks.
pub(crate) fn session_context(
    context: &openless_core::DictationContext,
) -> openless_core::DictationContext {
    let mut context = context.clone();
    context.insertion.composition_input = false;
    context.insertion.streaming = false;
    context
}

/// Native operations, separated so the delivery decisions can be unit tested.
pub(crate) trait RemotePasteHost {
    /// `Err` means the clipboard could not be opened (typically held by another process).
    fn text(&mut self) -> Result<Option<String>, String>;
    fn set_text(&mut self, text: &str) -> Result<(), String>;
    fn sleep(&mut self, duration: Duration);
    fn target_is_foreground(&mut self) -> bool;
    fn send_ctrl_v(&mut self) -> Result<(), String>;
}

/// Why a delivery ended the way it did. Logged; never contains text.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Reason {
    Pasted,
    PasteOutcomeUnknown,
    WriteFailed,
    WriteNotRetained,
    ClipboardChanged,
    ForegroundLost,
}

/// Write, retrying while the clipboard is held open by another process.
fn write_with_retries(
    host: &mut impl RemotePasteHost,
    text: &str,
    busy_retries: &mut u32,
) -> Result<(), String> {
    let mut last_error = String::new();
    for attempt in 0..CLIPBOARD_ATTEMPTS {
        if attempt > 0 {
            *busy_retries += 1;
            host.sleep(Duration::from_millis(CLIPBOARD_RETRY_MS));
        }
        match host.set_text(text) {
            Ok(()) => return Ok(()),
            Err(error) => last_error = error,
        }
    }
    Err(last_error)
}

/// Whether the clipboard holds exactly `text`, judged by content only.
///
/// A read failure (clipboard busy) or a transiently empty clipboard (another process is
/// in the middle of rewriting it) is retried; different text is a definitive "no".
fn holds_text(host: &mut impl RemotePasteHost, text: &str, busy_retries: &mut u32) -> bool {
    for attempt in 0..CLIPBOARD_ATTEMPTS {
        if attempt > 0 {
            *busy_retries += 1;
            host.sleep(Duration::from_millis(CLIPBOARD_RETRY_MS));
        }
        match host.text() {
            Ok(Some(current)) => return current == text,
            Ok(None) | Err(_) => {}
        }
    }
    false
}

fn run_delivery(
    host: &mut impl RemotePasteHost,
    text: &str,
    plan: &RemotePastePlan,
    busy_retries: &mut u32,
) -> (Reason, InsertStatus) {
    if let Err(error) = write_with_retries(host, text, busy_retries) {
        log::warn!("[remote-paste] clipboard write failed: {error}");
        return (Reason::WriteFailed, InsertStatus::Failed);
    }
    if !holds_text(host, text, busy_retries) {
        return (Reason::WriteNotRetained, InsertStatus::Failed);
    }
    host.sleep(plan.clipboard_sync_delay);
    // Someone else copied during the delay: never paste their content to the remote.
    if !holds_text(host, text, busy_retries) {
        return (Reason::ClipboardChanged, InsertStatus::NotRequested);
    }
    // Focus moved during the delay: keep the text on the clipboard, never paste elsewhere.
    if !host.target_is_foreground() {
        return (Reason::ForegroundLost, InsertStatus::CopiedFallback);
    }
    let reason = match host.send_ctrl_v() {
        Ok(()) => Reason::Pasted,
        Err(error) => {
            // A key-up failure may follow a delivered Ctrl+V.
            log::warn!("[remote-paste] Ctrl+V failed: {error}");
            Reason::PasteOutcomeUnknown
        }
    };
    host.sleep(Duration::from_millis(POST_PASTE_HOLD_MS));
    (reason, InsertStatus::PasteSent)
}

/// Clipboard write -> verify -> sync delay -> verify + foreground guard -> Ctrl+V, no restore.
/// Holds the shared clipboard delivery lock so other insertion paths cannot interleave.
pub(crate) fn deliver_with(
    host: &mut impl RemotePasteHost,
    text: &str,
    plan: &RemotePastePlan,
) -> InsertStatus {
    if text.is_empty() {
        return InsertStatus::CopiedFallback;
    }
    let _delivery = clipboard_delivery::lock();
    let mut busy_retries = 0;
    let (reason, status) = run_delivery(host, text, plan, &mut busy_retries);
    log::info!(
        "[remote-paste] delivery app={} chars={} sync_delay_ms={} busy_retries={} reason={:?} status={:?}",
        plan.app,
        text.chars().count(),
        plan.clipboard_sync_delay.as_millis(),
        busy_retries,
        reason,
        status
    );
    status
}

#[cfg(target_os = "windows")]
struct NativeRemotePasteHost {
    clipboard: arboard::Clipboard,
    target: crate::selection::SelectionInsertionTarget,
}

#[cfg(target_os = "windows")]
impl RemotePasteHost for NativeRemotePasteHost {
    fn text(&mut self) -> Result<Option<String>, String> {
        match self.clipboard.get_text() {
            Ok(text) => Ok(Some(text)),
            Err(arboard::Error::ContentNotAvailable) => Ok(None),
            Err(error) => Err(error.to_string()),
        }
    }

    fn set_text(&mut self, text: &str) -> Result<(), String> {
        self.clipboard
            .set_text(text.to_string())
            .map_err(|error| error.to_string())
    }

    fn sleep(&mut self, duration: Duration) {
        std::thread::sleep(duration);
    }

    fn target_is_foreground(&mut self) -> bool {
        crate::selection::dictation_target_is_foreground(&self.target)
    }

    fn send_ctrl_v(&mut self) -> Result<(), String> {
        super::simulate_paste(PasteShortcut::CtrlV)
    }
}

/// Blocking: call from a blocking worker, never from the UI thread.
#[cfg(target_os = "windows")]
pub(crate) fn deliver(
    text: &str,
    plan: &RemotePastePlan,
    target: crate::selection::SelectionInsertionTarget,
) -> InsertStatus {
    if text.is_empty() {
        return InsertStatus::CopiedFallback;
    }
    let clipboard = match arboard::Clipboard::new() {
        Ok(clipboard) => clipboard,
        Err(error) => {
            log::warn!("[remote-paste] clipboard unavailable: {error}");
            return InsertStatus::Failed;
        }
    };
    deliver_with(&mut NativeRemotePasteHost { clipboard, target }, text, plan)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[derive(Default)]
    struct FakeHost {
        clipboard: Option<String>,
        foreground: bool,
        /// Number of upcoming reads that fail as if another process held the clipboard.
        busy_reads: u32,
        /// Number of upcoming writes that fail as if the clipboard were busy.
        busy_writes: u32,
        /// The next read after the sync delay sees the clipboard briefly empty (rewrite).
        empty_once_after_delay: bool,
        external_copy_during_delay: Option<String>,
        events: Vec<String>,
    }

    impl RemotePasteHost for FakeHost {
        fn text(&mut self) -> Result<Option<String>, String> {
            if self.busy_reads > 0 {
                self.busy_reads -= 1;
                self.events.push("read:busy".into());
                return Err("clipboard occupied".into());
            }
            if self.empty_once_after_delay && self.events.iter().any(|e| e == "sleep:500") {
                self.empty_once_after_delay = false;
                self.events.push("read:empty".into());
                return Ok(None);
            }
            Ok(self.clipboard.clone())
        }
        fn set_text(&mut self, text: &str) -> Result<(), String> {
            if self.busy_writes > 0 {
                self.busy_writes -= 1;
                self.events.push("write:busy".into());
                return Err("clipboard occupied".into());
            }
            self.events.push(format!("set:{text}"));
            self.clipboard = Some(text.to_string());
            Ok(())
        }
        fn sleep(&mut self, duration: Duration) {
            self.events.push(format!("sleep:{}", duration.as_millis()));
            if duration.as_millis() == 500 {
                if let Some(text) = self.external_copy_during_delay.take() {
                    self.clipboard = Some(text);
                }
            }
        }
        fn target_is_foreground(&mut self) -> bool {
            self.events.push("check".into());
            self.foreground
        }
        fn send_ctrl_v(&mut self) -> Result<(), String> {
            self.events.push("ctrl+v".into());
            Ok(())
        }
    }

    fn plan() -> RemotePastePlan {
        RemotePastePlan {
            app: "rustdesk".into(),
            clipboard_sync_delay: Duration::from_millis(500),
        }
    }

    fn pasted(host: &FakeHost) -> bool {
        host.events.iter().any(|event| event == "ctrl+v")
    }

    #[test]
    fn defaults_cover_rustdesk_with_a_500ms_delay() {
        let config = RemotePasteConfig::default();
        assert!(config.enabled);
        assert_eq!(config.apps, vec!["rustdesk"]);
        assert_eq!(config.clipboard_sync_delay_ms, 500);
    }

    #[test]
    fn parse_keeps_defaults_for_missing_keys_and_invalid_json() {
        assert_eq!(parse_config("{}"), RemotePasteConfig::default());
        assert_eq!(parse_config("not json"), RemotePasteConfig::default());
        let config = parse_config(
            r#"{"enabled":false,"apps":["RustDesk.exe"," ToDesk ",""],"clipboardSyncDelayMs":800}"#,
        );
        assert!(!config.enabled);
        assert_eq!(config.apps, vec!["rustdesk", "todesk"]);
        assert_eq!(config.clipboard_sync_delay_ms, 800);
        assert_eq!(
            parse_config(r#"{"clipboardSyncDelayMs":999999}"#).clipboard_sync_delay_ms,
            MAX_SYNC_DELAY_MS
        );
    }

    #[test]
    fn app_matching_is_case_insensitive_and_ignores_exe() {
        let config = RemotePasteConfig::default();
        assert!(plan_for_app(&config, "rustdesk").is_some());
        assert!(plan_for_app(&config, "RustDesk.EXE").is_some());
        assert!(plan_for_app(&config, "notepad").is_none());
        assert!(plan_for_app(&config, "rustdesk-helper").is_none());
        assert!(plan_for_app(&config, "").is_none());
        let disabled = RemotePasteConfig {
            enabled: false,
            ..RemotePasteConfig::default()
        };
        assert!(plan_for_app(&disabled, "rustdesk").is_none());
        assert_eq!(
            plan_for_app(&config, "RustDesk").unwrap().clipboard_sync_delay,
            Duration::from_millis(500)
        );
    }

    #[test]
    fn waits_then_checks_foreground_then_pastes_without_restoring() {
        let mut host = FakeHost {
            clipboard: Some("previous".into()),
            foreground: true,
            ..Default::default()
        };
        let text = "第一行\n第二行 abc 123，。";
        assert_eq!(deliver_with(&mut host, text, &plan()), InsertStatus::PasteSent);
        assert_eq!(
            host.events,
            vec![format!("set:{text}"), "sleep:500".into(), "check".into(), "ctrl+v".into(), "sleep:300".into()]
        );
        // The previous clipboard is intentionally not restored.
        assert_eq!(host.clipboard.as_deref(), Some(text));
    }

    /// Regression: RustDesk reads the clipboard right after every change. A busy read
    /// right after our write used to skip Ctrl+V (the user had to press it manually).
    #[test]
    fn busy_clipboard_right_after_the_write_still_pastes() {
        let mut host = FakeHost {
            foreground: true,
            busy_reads: 3,
            ..Default::default()
        };
        assert_eq!(deliver_with(&mut host, "hello", &plan()), InsertStatus::PasteSent);
        assert!(pasted(&host));
    }

    #[test]
    fn busy_clipboard_on_write_is_retried() {
        let mut host = FakeHost {
            foreground: true,
            busy_writes: 2,
            ..Default::default()
        };
        assert_eq!(deliver_with(&mut host, "hello", &plan()), InsertStatus::PasteSent);
        assert!(pasted(&host));
    }

    #[test]
    fn a_transient_empty_clipboard_during_a_same_content_rewrite_still_pastes() {
        let mut host = FakeHost {
            foreground: true,
            empty_once_after_delay: true,
            ..Default::default()
        };
        assert_eq!(deliver_with(&mut host, "hello", &plan()), InsertStatus::PasteSent);
        assert!(host.events.iter().any(|event| event == "read:empty"));
        assert!(pasted(&host));
    }

    #[test]
    fn a_clipboard_that_stays_busy_fails_without_pasting() {
        let mut host = FakeHost {
            foreground: true,
            busy_reads: u32::MAX,
            ..Default::default()
        };
        assert_eq!(deliver_with(&mut host, "hello", &plan()), InsertStatus::Failed);
        assert!(!pasted(&host));
    }

    #[test]
    fn focus_change_during_the_delay_never_pastes() {
        let mut host = FakeHost {
            foreground: false,
            ..Default::default()
        };
        assert_eq!(deliver_with(&mut host, "hello", &plan()), InsertStatus::CopiedFallback);
        assert!(!pasted(&host));
        assert_eq!(host.clipboard.as_deref(), Some("hello"));
    }

    #[test]
    fn a_newer_external_copy_is_never_pasted() {
        let mut host = FakeHost {
            foreground: true,
            external_copy_during_delay: Some("user copy".into()),
            ..Default::default()
        };
        assert_eq!(deliver_with(&mut host, "hello", &plan()), InsertStatus::NotRequested);
        assert!(!pasted(&host));
        assert_eq!(host.clipboard.as_deref(), Some("user copy"));
    }

    #[test]
    fn empty_text_is_a_noop() {
        let mut host = FakeHost {
            foreground: true,
            ..Default::default()
        };
        assert_eq!(deliver_with(&mut host, "", &plan()), InsertStatus::CopiedFallback);
        assert!(host.events.is_empty());
    }

    #[test]
    fn session_context_disables_partials_and_streaming() {
        let mut context = openless_core::DictationContext::default();
        context.insertion.composition_input = true;
        context.insertion.streaming = true;
        let remote = session_context(&context);
        assert!(!remote.insertion.composition_input);
        assert!(!remote.insertion.streaming);
    }
}
