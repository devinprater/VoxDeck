//! Small helpers the Battle.net module needs from the crate root, kept local so the port does
//! not pull in DroidDeck's Amazon/EA modules.

use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

use jni::objects::{GlobalRef, JClass, JObject, JString, JValue};
use jni::sys::{jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::{JNIEnv, JavaVM};

#[derive(Debug, PartialEq, Eq)]
pub enum Stop {
    Cancelled,
    Failed(String),
}

pub trait Events: Sync {
    fn log(&self, line: &str);
    fn status(&self, text: &str);
    fn checking(&self, done_bytes: u64, total_bytes: u64, files: u32, files_total: u32);
    fn sizes(&self, pending_bytes: u64, total_bytes: u64);
    fn progress(&self, done: u64, total: u64, files: u32, files_total: u32);
    fn before_replace(&self) -> bool;
}

pub async fn cancel_requested(cancel: &AtomicBool) {
    while !cancel.load(Ordering::SeqCst) {
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
}

pub fn user_agent() -> String {
    "VoxDeck/0.1 (Android)".to_string()
}

fn scrub_urls(line: &str) -> String {
    // Drop query strings and fragments from any URL in a log line: they can carry tokens.
    let mut out = String::with_capacity(line.len());
    for token in line.split_inclusive(' ') {
        let trimmed = token.trim_end();
        let suffix = &token[trimmed.len()..];
        if trimmed.starts_with("http://") || trimmed.starts_with("https://") {
            let cut = trimmed.find(|c| c == '?' || c == '#').map(|i| &trimmed[..i]).unwrap_or(trimmed);
            out.push_str(cut);
            out.push_str(suffix);
        } else {
            out.push_str(token);
        }
    }
    out
}

pub(crate) fn read_string(env: &mut JNIEnv, value: &JString) -> String {
    if value.is_null() {
        return String::new();
    }
    env.get_string(value).map(|s| s.to_string_lossy().into_owned()).unwrap_or_default()
}

pub(crate) fn new_string(env: &mut JNIEnv, text: &str) -> jstring {
    env.new_string(text).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

pub(crate) struct Listener {
    pub(crate) vm: JavaVM,
    pub(crate) target: GlobalRef,
}

impl Listener {
    fn with_env<R>(&self, fallback: R, f: impl FnOnce(&mut JNIEnv) -> R) -> R {
        let Ok(mut env) = self.vm.attach_current_thread_as_daemon() else {
            return fallback;
        };
        let out = f(&mut env);
        if env.exception_check().unwrap_or(false) {
            let _ = env.exception_clear();
        }
        out
    }

    fn text(&self, method: &str, text: &str) {
        self.with_env((), |env| {
            let Ok(s) = env.new_string(text) else { return };
            let s = JObject::from(s);
            let _ = env.call_method(self.target.as_obj(), method, "(Ljava/lang/String;)V", &[JValue::Object(&s)]);
            let _ = env.delete_local_ref(s);
        });
    }

    fn counts(&self, method: &str, a: u64, b: u64, c: u32, d: u32) {
        self.with_env((), |env| {
            let _ = env.call_method(
                self.target.as_obj(),
                method,
                "(JJII)V",
                &[
                    JValue::Long(a.min(i64::MAX as u64) as i64),
                    JValue::Long(b.min(i64::MAX as u64) as i64),
                    JValue::Int(c.min(i32::MAX as u32) as i32),
                    JValue::Int(d.min(i32::MAX as u32) as i32),
                ],
            );
        });
    }

    pub(crate) fn complete(&self, success: bool, cancelled: bool, error: &str, result: &str) {
        self.with_env((), |env| {
            let (Ok(e), Ok(r)) = (env.new_string(error), env.new_string(result)) else { return };
            let (e, r) = (JObject::from(e), JObject::from(r));
            let _ = env.call_method(
                self.target.as_obj(),
                "onComplete",
                "(ZZLjava/lang/String;Ljava/lang/String;)V",
                &[
                    JValue::Bool(if success { JNI_TRUE } else { JNI_FALSE }),
                    JValue::Bool(if cancelled { JNI_TRUE } else { JNI_FALSE }),
                    JValue::Object(&e),
                    JValue::Object(&r),
                ],
            );
            let _ = env.delete_local_ref(e);
            let _ = env.delete_local_ref(r);
        });
    }
}

impl Events for Listener {
    fn log(&self, line: &str) {
        self.text("onLog", &scrub_urls(line));
    }

    fn status(&self, text: &str) {
        self.text("onStatus", text);
    }

    fn checking(&self, done_bytes: u64, total_bytes: u64, files: u32, files_total: u32) {
        self.counts("onCheck", done_bytes, total_bytes, files, files_total);
    }

    fn sizes(&self, pending_bytes: u64, total_bytes: u64) {
        self.with_env((), |env| {
            let _ = env.call_method(
                self.target.as_obj(),
                "onSizes",
                "(JJ)V",
                &[
                    JValue::Long(pending_bytes.min(i64::MAX as u64) as i64),
                    JValue::Long(total_bytes.min(i64::MAX as u64) as i64),
                ],
            );
        });
    }

    fn progress(&self, done: u64, total: u64, files: u32, files_total: u32) {
        self.counts("onProgress", done, total, files, files_total);
    }

    fn before_replace(&self) -> bool {
        self.with_env(false, |env| match env.call_method(self.target.as_obj(), "beforeReplace", "()Z", &[]) {
            Ok(v) => v.z().unwrap_or(false),
            Err(_) => false,
        })
    }
}
