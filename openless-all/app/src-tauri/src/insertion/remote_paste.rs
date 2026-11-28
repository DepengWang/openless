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

use std::time::Duration;

use serde::Deserialize;

use super::clipboard_delivery::{self, ClipboardDelivery, DispatchError};
use crate::types::{InsertStatus, PasteShortcut};

pub(crate) const CONFIG_FILE_NAME: &str = "remote-paste.json";
const DEFAULT_APPS: &[&str] = &["rustdesk"];
const DEFAULT_SYNC_DELAY_MS: u64 = 500;
const MAX_SYNC_DELAY_MS: u64 = 10_000;
/// Keep the delivery lock briefly after Ctrl+V so the next dictation cannot replace the
/// clipboard while the client is still forwarding this paste.
const POST_PASTE_HOLD_MS: u64 = 300;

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
    fn text(&mut self) -> Result<Option<String>, String>;
    fn set_text(&mut self, text: &str) -> Result<(), String>;
    fn sequence(&self) -> Option<u64>;
    fn sleep(&mut self, duration: Duration);
    fn target_is_foreground(&mut self) -> bool;
    fn send_ctrl_v(&mut self) -> Result<(), String>;
}

struct RemoteDelivery<'a, H: RemotePasteHost> {
    host: &'a mut H,
    sync_delay: Duration,
    /// Clipboard revision right after our write; a different revision after the delay
    /// means someone else copied, and their content must not be pasted.
    written_sequence: Option<u64>,
    foreground_lost: bool,
    clipboard_changed: bool,
}

impl<H: RemotePasteHost> ClipboardDelivery for RemoteDelivery<'_, H> {
    fn text(&mut self) -> Result<Option<String>, String> {
        self.host.text()
    }

    fn set_text(&mut self, text: &str) -> Result<(), String> {
        self.host.set_text(text)?;
        self.written_sequence = self.host.sequence();
        Ok(())
    }

    fn sequence(&self) -> Option<u64> {
        self.host.sequence()
    }

    fn paste(&mut self) -> Result<(), DispatchError> {
        self.host.sleep(self.sync_delay);
        if self.written_sequence.is_some() && self.host.sequence() != self.written_sequence {
            self.clipboard_changed = true;
            return Err(DispatchError::NotSent);
        }
        if !self.host.target_is_foreground() {
            self.foreground_lost = true;
            return Err(DispatchError::NotSent);
        }
        self.host.send_ctrl_v().map_err(|error| {
            log::warn!("[remote-paste] Ctrl+V failed: {error}");
            // A key-up failure may follow a delivered Ctrl+V.
            DispatchError::OutcomeUnknown
        })
    }

    fn wait_for_consumption(&mut self) {
        self.host.sleep(Duration::from_millis(POST_PASTE_HOLD_MS));
    }
}

/// Run the shared clipboard transaction with the remote delay, foreground guard and no restore.
pub(crate) fn deliver_with(
    host: &mut impl RemotePasteHost,
    text: &str,
    plan: &RemotePastePlan,
) -> InsertStatus {
    let mut delivery = RemoteDelivery {
        host,
        sync_delay: plan.clipboard_sync_delay,
        written_sequence: None,
        foreground_lost: false,
        clipboard_changed: false,
    };
    let status = clipboard_delivery::insert_with(&mut delivery, text, false, None, || true);
    log::info!(
        "[remote-paste] delivery app={} chars={} sync_delay_ms={} foreground_lost={} clipboard_changed={} status={:?}",
        plan.app,
        text.chars().count(),
        plan.clipboard_sync_delay.as_millis(),
        delivery.foreground_lost,
        delivery.clipboard_changed,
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

    fn sequence(&self) -> Option<u64> {
        super::clipboard_sequence()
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
        sequence: u64,
        foreground: bool,
        external_copy_during_sleep: Option<String>,
        events: Vec<String>,
    }

    impl RemotePasteHost for FakeHost {
        fn text(&mut self) -> Result<Option<String>, String> {
            Ok(self.clipboard.clone())
        }
        fn set_text(&mut self, text: &str) -> Result<(), String> {
            self.events.push(format!("set:{text}"));
            self.clipboard = Some(text.to_string());
            self.sequence += 1;
            Ok(())
        }
        fn sequence(&self) -> Option<u64> {
            Some(self.sequence)
        }
        fn sleep(&mut self, duration: Duration) {
            self.events.push(format!("sleep:{}", duration.as_millis()));
            if let Some(text) = self.external_copy_during_sleep.take() {
                self.clipboard = Some(text);
                self.sequence += 1;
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
        let status = deliver_with(&mut host, "第一行\n第二行 abc 123，。", &plan());
        assert_eq!(status, InsertStatus::PasteSent);
        assert_eq!(
            host.events,
            vec!["set:第一行\n第二行 abc 123，。", "sleep:500", "check", "ctrl+v", "sleep:300"]
        );
        // The previous clipboard is intentionally not restored.
        assert_eq!(host.clipboard.as_deref(), Some("第一行\n第二行 abc 123，。"));
    }

    #[test]
    fn focus_change_during_the_delay_never_pastes() {
        let mut host = FakeHost {
            foreground: false,
            ..Default::default()
        };
        let status = deliver_with(&mut host, "hello", &plan());
        assert_eq!(status, InsertStatus::CopiedFallback);
        assert!(!host.events.iter().any(|event| event == "ctrl+v"));
        assert_eq!(host.clipboard.as_deref(), Some("hello"));
    }

    #[test]
    fn a_newer_external_copy_is_never_pasted() {
        let mut host = FakeHost {
            foreground: true,
            external_copy_during_sleep: Some("user copy".into()),
            ..Default::default()
        };
        // A user copy landing during the sync delay must not be pasted to the remote,
        // and must not be overwritten.
        let status = deliver_with(&mut host, "hello", &plan());
        assert_eq!(status, InsertStatus::NotRequested);
        assert!(!host.events.iter().any(|event| event == "ctrl+v"));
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
