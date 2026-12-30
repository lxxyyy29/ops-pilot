//! 免 Docker 单机版桌面端 sidecar JVM 生命周期管理：
//! - 直连自带 sidecar/jre/bin/java.exe，完全不依赖系统 Java / PATH
//! - 数据与日志存 %LOCALAPPDATA%\OpsPilot\{data,logs}（卸载不删用户数据）
//! - 绑定 Windows Job Object：托盘最小化保持运行，退出/崩溃时干净回收无孤儿进程
//! - 自动挑选空闲回环端口（默认 18089，冲突自动顺延至 18109）
//! - LLM API Key 与随机 JWT Secret 仅从 DPAPI secrets.dat 解密后经子进程环境变量注入内存

use crate::dpapi_secrets::{self, LlmSettingsView};
use crate::windows_job;
use serde::Serialize;
use std::collections::HashSet;
use std::fs::{self, OpenOptions};
use std::io::{Read, Seek, SeekFrom, Write};
use std::net::{TcpListener, TcpStream};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Mutex, OnceLock};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tauri::{AppHandle, Emitter, Manager};
use tauri_plugin_notification::NotificationExt;

const PROGRESS_EVENT: &str = "local-backend://progress";
const TICKETS_CHANGED_EVENT: &str = "standalone://tickets-changed";
const PORT_START: u16 = 18089;
const PORT_END: u16 = 18109;
const HEALTH_WAIT_TIMEOUT: Duration = Duration::from_secs(60);
const MAX_LOG_BYTES: u64 = 5 * 1024 * 1024;
const MAX_NOTIFY_LOG_BYTES: u64 = 512 * 1024;
const MAX_TICKET_RESPONSE_BYTES: u64 = 2 * 1024 * 1024;
const TICKET_WATCH_INTERVAL_MS: u64 = 4000;
const TICKET_WATCH_STEP_MS: u64 = 500;

struct RunningJvm {
    child: Child,
    port: u16,
}

static RUNNING_JVM: OnceLock<Mutex<Option<RunningJvm>>> = OnceLock::new();
static START_LOCK: OnceLock<Mutex<()>> = OnceLock::new();
static WATCHER_GEN: AtomicU64 = AtomicU64::new(0);
static NOTIFY_ENABLED: AtomicBool = AtomicBool::new(true);

fn jvm_slot() -> &'static Mutex<Option<RunningJvm>> {
    RUNNING_JVM.get_or_init(|| Mutex::new(None))
}

fn start_mutex() -> &'static Mutex<()> {
    START_LOCK.get_or_init(|| Mutex::new(()))
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct ProgressPayload {
    stage: String,
    message: String,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct StandaloneStatus {
    pub available: bool,
    pub running: bool,
    pub port: Option<u16>,
    pub base_url: Option<String>,
    pub data_dir: String,
    pub log_file: String,
    pub secrets_path: String,
    pub sidecar_dir: Option<String>,
    pub llm_configured: bool,
    pub uninstall_note: String,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct StandaloneSession {
    pub ok: bool,
    pub port: u16,
    pub base_url: String,
    pub token: String,
    pub username: String,
    pub role: String,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct StandaloneStartResult {
    pub ok: bool,
    pub already_running: bool,
    pub error_kind: Option<String>,
    pub stage: String,
    pub message: String,
    pub detail: Option<String>,
    pub port: Option<u16>,
    pub base_url: Option<String>,
    pub data_dir: String,
    pub llm_configured: bool,
    pub auth_token: Option<String>,
    pub auth_username: Option<String>,
    pub auth_role: Option<String>,
}

fn emit_progress(app: &AppHandle, stage: &str, message: &str) {
    let _ = app.emit(
        PROGRESS_EVENT,
        ProgressPayload {
            stage: stage.to_string(),
            message: message.to_string(),
        },
    );
}

pub fn app_data_root() -> PathBuf {
    #[cfg(windows)]
    {
        if let Ok(local) = std::env::var("LOCALAPPDATA") {
            let trimmed = local.trim();
            if !trimmed.is_empty() {
                return PathBuf::from(trimmed).join("OpsPilot");
            }
        }
    }
    if let Ok(home) = std::env::var("USERPROFILE").or_else(|_| std::env::var("HOME")) {
        return PathBuf::from(home).join(".opspilot");
    }
    PathBuf::from(".opspilot")
}

/// 剥离 Windows `\\?\` 扩展路径前缀（兼容 `\\?\UNC\server\share` -> `\\server\share`）。
/// Temurin 17 `java.exe -jar \\?\C:\...` 会直接打开文件失败并秒退。
fn strip_verbatim_prefix_str(raw: &str) -> String {
    if let Some(rest) = raw.strip_prefix(r"\\?\UNC\") {
        format!(r"\\{rest}")
    } else if let Some(rest) = raw.strip_prefix(r"\\?\") {
        rest.to_string()
    } else {
        raw.to_string()
    }
}

fn normalize_sidecar_path(path: &Path) -> PathBuf {
    #[cfg(windows)]
    {
        if let Some(raw) = path.to_str() {
            return PathBuf::from(strip_verbatim_prefix_str(raw));
        }
    }
    path.to_path_buf()
}

fn find_sidecar_paths(app: &AppHandle) -> Option<(PathBuf, PathBuf, PathBuf)> {
    let mut candidates = Vec::new();
    // 优先使用 exe 同级目录，避开 Tauri resource_dir 在 Windows 上附加的 \\?\ 前缀
    if let Ok(exe) = std::env::current_exe() {
        if let Some(parent) = exe.parent() {
            candidates.push(normalize_sidecar_path(&parent.join("sidecar")));
            candidates.push(normalize_sidecar_path(&parent.join("resources").join("sidecar")));
        }
    }
    if let Ok(res_dir) = app.path().resource_dir() {
        candidates.push(normalize_sidecar_path(&res_dir.join("sidecar")));
    }
    for dir in candidates {
        let dir = normalize_sidecar_path(&dir);
        let java_bin = normalize_sidecar_path(&if cfg!(windows) {
            dir.join("jre").join("bin").join("java.exe")
        } else {
            dir.join("jre").join("bin").join("java")
        });
        let jar_path = normalize_sidecar_path(&dir.join("opspilot-standalone.jar"));
        if java_bin.is_file() && jar_path.is_file() {
            return Some((dir, java_bin, jar_path));
        }
    }
    None
}

pub fn pick_free_loopback_port(preferred_start: u16, preferred_end: u16) -> Option<u16> {
    for port in preferred_start..=preferred_end {
        if TcpListener::bind(("127.0.0.1", port)).is_ok() {
            return Some(port);
        }
    }
    TcpListener::bind(("127.0.0.1", 0))
        .ok()
        .and_then(|l| l.local_addr().ok().map(|a| a.port()))
}

fn check_health_tcp(port: u16) -> bool {
    let addr = match format!("127.0.0.1:{port}").parse() {
        Ok(a) => a,
        Err(_) => return false,
    };
    let Ok(mut stream) = TcpStream::connect_timeout(&addr, Duration::from_millis(800)) else {
        return false;
    };
    let _ = stream.set_read_timeout(Some(Duration::from_millis(1200)));
    let _ = stream.set_write_timeout(Some(Duration::from_millis(800)));
    let req = format!(
        "GET /actuator/health HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nConnection: close\r\n\r\n"
    );
    if stream.write_all(req.as_bytes()).is_err() {
        return false;
    }
    let mut resp = String::new();
    let _ = stream.take(2048).read_to_string(&mut resp);
    resp.starts_with("HTTP/1.1 200") && resp.contains("\"UP\"")
}

fn decode_chunked_body(raw: &[u8]) -> Result<Vec<u8>, String> {
    let mut out = Vec::new();
    let mut pos = 0usize;
    loop {
        let Some(rel_end) = raw[pos..].windows(2).position(|w| w == b"\r\n") else {
            return Err("本地会话响应格式异常".to_string());
        };
        let size_line = std::str::from_utf8(&raw[pos..pos + rel_end])
            .map_err(|_| "本地会话响应编码异常".to_string())?;
        let size_hex = size_line.split(';').next().unwrap_or("").trim();
        let chunk_len = usize::from_str_radix(size_hex, 16)
            .map_err(|_| "本地会话响应长度异常".to_string())?;
        pos += rel_end + 2;
        if chunk_len == 0 {
            break;
        }
        if pos + chunk_len + 2 > raw.len() {
            return Err("本地会话响应不完整".to_string());
        }
        out.extend_from_slice(&raw[pos..pos + chunk_len]);
        pos += chunk_len + 2;
    }
    Ok(out)
}

#[derive(Debug)]
enum HttpFetchError {
    Unauthorized,
    Other(String),
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct TicketSummary {
    id: i64,
    ticket_no: String,
    service_name: String,
    severity: String,
    fault_domain: String,
}

fn parse_http_json_body(raw: &[u8]) -> Result<serde_json::Value, HttpFetchError> {
    let Some(header_end) = raw.windows(4).position(|w| w == b"\r\n\r\n") else {
        return Err(HttpFetchError::Other("本地接口未返回有效 HTTP 响应".to_string()));
    };
    let head = std::str::from_utf8(&raw[..header_end])
        .map_err(|_| HttpFetchError::Other("本地响应头编码异常".to_string()))?;
    let status_line = head.lines().next().unwrap_or("");
    if status_line.contains(" 401 ")
        || status_line.ends_with(" 401")
        || status_line.contains(" 403 ")
        || status_line.ends_with(" 403")
    {
        return Err(HttpFetchError::Unauthorized);
    }
    if !status_line.contains(" 200 ") && !status_line.ends_with(" 200") {
        return Err(HttpFetchError::Other("本地接口返回非 200 状态".to_string()));
    }
    let is_chunked = head.lines().any(|l| {
        let low = l.to_ascii_lowercase();
        low.starts_with("transfer-encoding:") && low.contains("chunked")
    });
    let body_raw = &raw[header_end + 4..];
    let body_bytes = if is_chunked {
        decode_chunked_body(body_raw).map_err(HttpFetchError::Other)?
    } else {
        body_raw.to_vec()
    };
    serde_json::from_slice(&body_bytes)
        .map_err(|_| HttpFetchError::Other("本地响应 JSON 解析失败".to_string()))
}

fn parse_local_login_response(raw: &[u8], port: u16) -> Result<StandaloneSession, String> {
    let parsed = parse_http_json_body(raw).map_err(|e| match e {
        HttpFetchError::Unauthorized => "本地自动登录被拒绝".to_string(),
        HttpFetchError::Other(msg) => msg,
    })?;
    if parsed.get("code").and_then(|v| v.as_i64()) != Some(0) {
        return Err("本地自动登录未通过校验".to_string());
    }
    let data = parsed
        .get("data")
        .ok_or_else(|| "本地会话缺少返回数据".to_string())?;
    let token = data
        .get("token")
        .and_then(|v| v.as_str())
        .filter(|s| !s.is_empty())
        .ok_or_else(|| "本地会话缺少令牌".to_string())?
        .to_string();
    let username = data
        .get("username")
        .and_then(|v| v.as_str())
        .unwrap_or("admin")
        .to_string();
    let role = data
        .get("role")
        .and_then(|v| v.as_str())
        .unwrap_or("ADMIN")
        .to_string();
    Ok(StandaloneSession {
        ok: true,
        port,
        base_url: format!("http://127.0.0.1:{port}"),
        token,
        username,
        role,
    })
}

fn parse_tickets_response(raw: &[u8]) -> Result<Vec<TicketSummary>, HttpFetchError> {
    let parsed = parse_http_json_body(raw)?;
    if parsed.get("code").and_then(|v| v.as_i64()) != Some(0) {
        return Err(HttpFetchError::Other("工单列表响应码异常".to_string()));
    }
    let items = parsed
        .get("data")
        .and_then(|v| v.as_array())
        .ok_or_else(|| HttpFetchError::Other("工单列表缺少 data 数组".to_string()))?;
    let mut out = Vec::with_capacity(items.len());
    for item in items {
        let Some(id) = item.get("id").and_then(|v| v.as_i64()) else {
            continue;
        };
        let ticket_no = item
            .get("ticketNo")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string();
        let service_name = item
            .get("serviceName")
            .and_then(|v| v.as_str())
            .unwrap_or("未知服务")
            .to_string();
        let severity = item
            .get("severity")
            .and_then(|v| v.as_str())
            .unwrap_or("P1")
            .to_string();
        let fault_domain = item
            .get("faultDomain")
            .and_then(|v| v.as_str())
            .unwrap_or("APP")
            .to_string();
        out.push(TicketSummary {
            id,
            ticket_no,
            service_name,
            severity,
            fault_domain,
        });
    }
    Ok(out)
}

fn diff_new_tickets(known: &mut HashSet<i64>, current: &[TicketSummary]) -> Vec<TicketSummary> {
    let mut fresh = Vec::new();
    for item in current {
        if known.insert(item.id) {
            fresh.push(item.clone());
        }
    }
    fresh
}

fn format_ticket_notification(fresh: &[TicketSummary]) -> (String, String) {
    let first = &fresh[0];
    let title = if fresh.len() == 1 {
        "OpsPilot · 发现新故障工单".to_string()
    } else {
        format!("OpsPilot · 发现 {} 张新故障工单", fresh.len())
    };
    let suffix = if fresh.len() == 1 { "已进入排障队列" } else { "等已进入排障队列" };
    let body = format!(
        "{} · {}（{} / {}）{}",
        first.ticket_no, first.service_name, first.severity, first.fault_domain, suffix
    );
    (title, body)
}

fn exchange_local_admin_session(port: u16, username: &str, password: &str) -> Result<StandaloneSession, String> {
    if password.trim().is_empty() {
        return Err("本地随机凭据未初始化".to_string());
    }
    let addr = format!("127.0.0.1:{port}")
        .parse()
        .map_err(|_| "本地服务端口无效".to_string())?;
    let mut stream = TcpStream::connect_timeout(&addr, Duration::from_secs(2))
        .map_err(|_| "无法连接本地服务建立会话".to_string())?;
    let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));
    let body = serde_json::json!({
        "username": username,
        "password": password,
    })
    .to_string();
    let req = format!(
        "POST /api/auth/login HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nContent-Type: application/json\r\nAccept: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
        body.len(),
        body
    );
    stream
        .write_all(req.as_bytes())
        .map_err(|_| "发送本地会话请求失败".to_string())?;
    let mut resp = Vec::new();
    stream
        .take(64 * 1024)
        .read_to_end(&mut resp)
        .map_err(|_| "读取本地会话响应失败".to_string())?;
    parse_local_login_response(&resp, port)
}

fn fetch_recent_tickets(port: u16, token: &str) -> Result<Vec<TicketSummary>, HttpFetchError> {
    if token.trim().is_empty() {
        return Err(HttpFetchError::Unauthorized);
    }
    let addr = format!("127.0.0.1:{port}")
        .parse()
        .map_err(|_| HttpFetchError::Other("本地服务端口无效".to_string()))?;
    let mut stream = TcpStream::connect_timeout(&addr, Duration::from_secs(2))
        .map_err(|_| HttpFetchError::Other("无法连接本地服务轮询工单".to_string()))?;
    let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));
    let req = format!(
        "GET /api/tickets?scope=real&limit=20 HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nAuthorization: Bearer {token}\r\nAccept: application/json\r\nConnection: close\r\n\r\n"
    );
    stream
        .write_all(req.as_bytes())
        .map_err(|_| HttpFetchError::Other("发送工单轮询请求失败".to_string()))?;
    let mut resp = Vec::new();
    stream
        .take(MAX_TICKET_RESPONSE_BYTES)
        .read_to_end(&mut resp)
        .map_err(|_| HttpFetchError::Other("读取工单轮询响应失败".to_string()))?;
    parse_tickets_response(&resp)
}

fn append_notify_log(root: &Path, message: &str) {
    let logs_dir = root.join("logs");
    let _ = fs::create_dir_all(&logs_dir);
    let log_path = logs_dir.join("desktop-notify.log");
    if let Ok(meta) = fs::metadata(&log_path) {
        if meta.len() >= MAX_NOTIFY_LOG_BYTES {
            let bak = logs_dir.join("desktop-notify.log.1");
            let _ = fs::remove_file(&bak);
            let _ = fs::rename(&log_path, &bak);
        }
    }
    if let Ok(mut f) = OpenOptions::new().create(true).append(true).open(&log_path) {
        let ts = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0);
        let safe = crate::local_backend::sanitize_output(message);
        let _ = writeln!(f, "[{ts}] {safe}");
    }
}

fn spawn_ticket_watcher(
    app: AppHandle,
    port: u16,
    root: PathBuf,
    admin_password: String,
    initial_token: String,
) {
    let gen = WATCHER_GEN.fetch_add(1, Ordering::SeqCst) + 1;
    let _ = thread::Builder::new()
        .name("opspilot-ticket-watcher".to_string())
        .spawn(move || {
            let mut token = initial_token;
            let mut known_ids: HashSet<i64> = HashSet::new();
            let mut seeded = false;
            let mut last_relogin = Instant::now()
                .checked_sub(Duration::from_secs(10))
                .unwrap_or_else(Instant::now);

            while WATCHER_GEN.load(Ordering::SeqCst) == gen {
                if cleanup_if_exited() != Some(port) {
                    break;
                }
                match fetch_recent_tickets(port, &token) {
                    Ok(tickets) => {
                        if !seeded {
                            for item in &tickets {
                                known_ids.insert(item.id);
                            }
                            seeded = true;
                        } else {
                            let fresh = diff_new_tickets(&mut known_ids, &tickets);
                            if !fresh.is_empty() {
                                let _ = app.emit(TICKETS_CHANGED_EVENT, fresh.len());
                                let first_no = fresh[0].ticket_no.clone();
                                if NOTIFY_ENABLED.load(Ordering::SeqCst) {
                                    let (title, body) = format_ticket_notification(&fresh);
                                    match app.notification().builder().title(&title).body(&body).show() {
                                        Ok(()) => append_notify_log(
                                            &root,
                                            &format!("ticket={first_no} count={} notify=ok", fresh.len()),
                                        ),
                                        Err(err) => append_notify_log(
                                            &root,
                                            &format!("ticket={first_no} count={} notify=err({err})", fresh.len()),
                                        ),
                                    }
                                } else {
                                    append_notify_log(
                                        &root,
                                        &format!("ticket={first_no} count={} notify=muted", fresh.len()),
                                    );
                                }
                            }
                        }
                    }
                    Err(HttpFetchError::Unauthorized) => {
                        if !admin_password.trim().is_empty()
                            && last_relogin.elapsed() >= Duration::from_secs(5)
                        {
                            last_relogin = Instant::now();
                            if let Ok(sess) = exchange_local_admin_session(port, "admin", &admin_password) {
                                token = sess.token;
                            }
                        }
                    }
                    Err(HttpFetchError::Other(_)) => {}
                }

                let mut waited = 0u64;
                while waited < TICKET_WATCH_INTERVAL_MS {
                    if WATCHER_GEN.load(Ordering::SeqCst) != gen {
                        return;
                    }
                    thread::sleep(Duration::from_millis(TICKET_WATCH_STEP_MS));
                    waited += TICKET_WATCH_STEP_MS;
                }
            }
        });
}

fn rotate_log_if_large(log_file: &Path) {
    let Ok(meta) = fs::metadata(log_file) else {
        return;
    };
    if meta.len() >= MAX_LOG_BYTES {
        let bak = log_file.with_extension("log.1");
        let _ = fs::remove_file(&bak);
        let _ = fs::rename(log_file, &bak);
    }
}

#[cfg(windows)]
fn decode_windows_acp(bytes: &[u8]) -> Option<String> {
    if bytes.is_empty() {
        return Some(String::new());
    }
    const CP_ACP: u32 = 0;
    #[link(name = "kernel32")]
    extern "system" {
        fn MultiByteToWideChar(
            code_page: u32,
            dw_flags: u32,
            lp_multi_byte_str: *const u8,
            cb_multi_byte: i32,
            lp_wide_char_str: *mut u16,
            cch_wide_char: i32,
        ) -> i32;
    }
    let len = i32::try_from(bytes.len()).ok()?;
    unsafe {
        let needed = MultiByteToWideChar(CP_ACP, 0, bytes.as_ptr(), len, std::ptr::null_mut(), 0);
        if needed <= 0 {
            return None;
        }
        let mut wide = vec![0u16; needed as usize];
        let written = MultiByteToWideChar(CP_ACP, 0, bytes.as_ptr(), len, wide.as_mut_ptr(), needed);
        if written <= 0 {
            return None;
        }
        wide.truncate(written as usize);
        Some(String::from_utf16_lossy(&wide))
    }
}

fn decode_log_bytes(bytes: &[u8]) -> String {
    if let Ok(utf8) = std::str::from_utf8(bytes) {
        return utf8.to_string();
    }
    #[cfg(windows)]
    {
        if let Some(decoded) = decode_windows_acp(bytes) {
            return decoded;
        }
    }
    String::from_utf8_lossy(bytes).into_owned()
}

fn read_last_error_line(log_file: &Path) -> Option<String> {
    const TAIL_BYTES: u64 = 64 * 1024;
    let mut file = fs::File::open(log_file).ok()?;
    let file_len = file.metadata().ok()?.len();
    if file_len > TAIL_BYTES {
        let _ = file.seek(SeekFrom::End(-(TAIL_BYTES as i64)));
    }
    let mut buf = Vec::new();
    file.read_to_end(&mut buf).ok()?;
    for line_bytes in buf.rsplit(|&b| b == b'\n') {
        let decoded = decode_log_bytes(line_bytes);
        let trimmed = decoded.trim();
        if !trimmed.is_empty() {
            let safe = crate::local_backend::sanitize_output(trimmed);
            if !safe.is_empty() {
                return Some(safe);
            }
        }
    }
    None
}

fn cleanup_if_exited() -> Option<u16> {
    let Ok(mut guard) = jvm_slot().lock() else {
        return None;
    };
    if let Some(ref mut proc_info) = *guard {
        match proc_info.child.try_wait() {
            Ok(None) => return Some(proc_info.port),
            _ => {
                *guard = None;
                return None;
            }
        }
    }
    None
}

#[cfg(windows)]
fn apply_no_window(cmd: &mut Command) {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    cmd.creation_flags(CREATE_NO_WINDOW);
}

#[cfg(not(windows))]
fn apply_no_window(_cmd: &mut Command) {}

pub fn stop_sidecar_jvm() {
    WATCHER_GEN.fetch_add(1, Ordering::SeqCst);
    let taken = jvm_slot().lock().ok().and_then(|mut g| g.take());
    if let Some(mut proc_info) = taken {
        let _ = proc_info.child.kill();
        let _ = proc_info.child.wait();
    }
    windows_job::terminate_and_close();
}

pub fn build_status(app: &AppHandle) -> StandaloneStatus {
    let root = app_data_root();
    let data_dir = root.join("data");
    let log_file = root.join("logs").join("backend.log");
    let llm = dpapi_secrets::build_settings_view(&root);
    let sidecar = find_sidecar_paths(app);
    let running_port = cleanup_if_exited();
    let healthy = running_port.map(check_health_tcp).unwrap_or(false);
    StandaloneStatus {
        available: sidecar.is_some(),
        running: healthy,
        port: if healthy { running_port } else { None },
        base_url: if healthy {
            running_port.map(|p| format!("http://127.0.0.1:{p}"))
        } else {
            None
        },
        data_dir: data_dir.to_string_lossy().to_string(),
        log_file: log_file.to_string_lossy().to_string(),
        secrets_path: llm.secrets_path,
        sidecar_dir: sidecar.map(|(d, _, _)| d.to_string_lossy().to_string()),
        llm_configured: llm.configured,
        uninstall_note: "卸载软件不会删除此目录中的项目与工单数据，重装后数据会自动保留。".to_string(),
    }
}

fn fail(kind: &str, stage: &str, message: &str, detail: Option<String>, data_dir: String, llm_ok: bool) -> StandaloneStartResult {
    StandaloneStartResult {
        ok: false,
        already_running: false,
        error_kind: Some(kind.to_string()),
        stage: stage.to_string(),
        message: message.to_string(),
        detail,
        port: None,
        base_url: None,
        data_dir,
        llm_configured: llm_ok,
        auth_token: None,
        auth_username: None,
        auth_role: None,
    }
}

fn start_standalone_sync(app: AppHandle) -> StandaloneStartResult {
    let Ok(_guard) = start_mutex().try_lock() else {
        let root = app_data_root();
        let llm = dpapi_secrets::build_settings_view(&root);
        return fail("BUSY", "starting_jvm", "本地服务正在启动中，请稍候片刻。", None,
            root.join("data").to_string_lossy().to_string(), llm.configured);
    };

    let root = app_data_root();
    let data_dir = root.join("data");
    let logs_dir = root.join("logs");
    let log_file = logs_dir.join("backend.log");
    let data_dir_str = data_dir.to_string_lossy().to_string();
    let llm_view = dpapi_secrets::build_settings_view(&root);

    if let Some(port) = cleanup_if_exited() {
        if check_health_tcp(port) {
            let admin_pw = dpapi_secrets::ensure_local_secrets(&root)
                .ok()
                .and_then(|s| s.local_admin_password);
            let session = admin_pw
                .as_deref()
                .and_then(|pw| exchange_local_admin_session(port, "admin", pw).ok());
            if let Some(sess) = session {
                if let Some(pw) = admin_pw {
                    spawn_ticket_watcher(app.clone(), port, root.clone(), pw, sess.token.clone());
                }
                return StandaloneStartResult {
                    ok: true,
                    already_running: true,
                    error_kind: None,
                    stage: "ready".to_string(),
                    message: "本地服务已在运行。".to_string(),
                    detail: None,
                    port: Some(port),
                    base_url: Some(format!("http://127.0.0.1:{port}")),
                    data_dir: data_dir_str,
                    llm_configured: llm_view.configured,
                    auth_token: Some(sess.token),
                    auth_username: Some(sess.username),
                    auth_role: Some(sess.role),
                };
            }
        }
        stop_sidecar_jvm();
    }

    emit_progress(&app, "locating", "正在检查自带运行组件…");
    let Some((_sidecar_dir, java_bin, jar_path)) = find_sidecar_paths(&app) else {
        return fail(
            "SIDECAR_MISSING",
            "locating",
            "安装包缺少内置运行组件，暂时无法自动启动本地服务。",
            Some("请重新下载完整安装包，或点击下方「修改连接地址」连接 Docker/云端服务器。".to_string()),
            data_dir_str,
            llm_view.configured,
        );
    };

    emit_progress(&app, "checking_docker", "正在准备本机数据目录与安全配置…");
    if fs::create_dir_all(&data_dir).is_err() || fs::create_dir_all(&logs_dir).is_err() {
        return fail("START_FAILED", "checking_docker", "无法创建本机数据目录。",
            Some(format!("请检查目录权限：{data_dir_str}")), data_dir_str, llm_view.configured);
    }
    let secrets = match dpapi_secrets::ensure_local_secrets(&root) {
        Ok(s) => s,
        Err(err) => return fail("START_FAILED", "checking_docker", "初始化本地安全凭证失败。",
            Some(err), data_dir_str, llm_view.configured),
    };
    let local_admin_password = secrets.local_admin_password.clone().unwrap_or_default();
    let Some(port) = pick_free_loopback_port(PORT_START, PORT_END) else {
        return fail("PORT_EXHAUSTED", "checking_docker", "本机没有可用的空闲端口。",
            Some("请关闭占用 18089~18109 的程序后重试。".to_string()), data_dir_str, llm_view.configured);
    };

    emit_progress(&app, "starting_stack", "正在启动本地后端服务…");
    rotate_log_if_large(&log_file);
    let Ok(out_log) = OpenOptions::new().create(true).append(true).open(&log_file) else {
        return fail("START_FAILED", "starting_stack", "无法打开本地日志写入句柄。", None, data_dir_str, llm_view.configured);
    };
    let Ok(err_log) = out_log.try_clone() else {
        return fail("START_FAILED", "starting_stack", "无法打开本地错误日志句柄。", None, data_dir_str, llm_view.configured);
    };

    let mut cmd = Command::new(&java_bin);
    cmd.args([
        "-Xms64m",
        "-Xmx384m",
        "-XX:+UseSerialGC",
        "-Dfile.encoding=UTF-8",
        "-Duser.timezone=Asia/Shanghai",
        "-jar",
    ])
    .arg(&jar_path)
    .arg("--spring.profiles.active=standalone")
    .current_dir(&data_dir)
    .env("OPSPILOT_SERVER_PORT", port.to_string())
    .env("OPSPILOT_DATA_DIR", &data_dir_str)
    .env("OPSPILOT_PATROL_ENABLED", "true")
    .env("OPSPILOT_JWT_SECRET", secrets.jwt_secret.unwrap_or_default())
    .env("OPSPILOT_ADMIN_USERNAME", "admin")
    .env("OPSPILOT_ADMIN_PASSWORD", &local_admin_password)
    .env("OPSPILOT_SRE_PASSWORD", "")
    .env("OPSPILOT_VIEWER_PASSWORD", "")
    .env("OPSPILOT_LLM_BASE_URL", secrets.llm_base_url.unwrap_or_else(|| dpapi_secrets::DEFAULT_LLM_BASE_URL.to_string()))
    .env("OPSPILOT_LLM_MODEL", secrets.llm_model.unwrap_or_else(|| dpapi_secrets::DEFAULT_LLM_MODEL.to_string()))
    .env("OPSPILOT_LLM_API_KEY", secrets.llm_api_key.unwrap_or_default())
    .stdin(Stdio::null())
    .stdout(Stdio::from(out_log))
    .stderr(Stdio::from(err_log));
    apply_no_window(&mut cmd);

    let child = match cmd.spawn() {
        Ok(c) => c,
        Err(_) => return fail("START_FAILED", "starting_stack", "启动内置 Java 进程失败。",
            Some("请检查杀毒软件是否拦截了 sidecar/jre/bin/java.exe。".to_string()), data_dir_str, llm_view.configured),
    };
    let pid = child.id();
    let _ = windows_job::attach_child_pid(pid);
    if let Ok(mut slot) = jvm_slot().lock() {
        *slot = Some(RunningJvm { child, port });
    }

    emit_progress(&app, "waiting_health", "正在等待本地服务准备就绪…");
    let deadline = Instant::now() + HEALTH_WAIT_TIMEOUT;
    while Instant::now() < deadline {
        if check_health_tcp(port) {
            let sess = match exchange_local_admin_session(port, "admin", &local_admin_password) {
                Ok(s) => s,
                Err(err) => {
                    stop_sidecar_jvm();
                    return fail(
                        "AUTH_FAILED",
                        "waiting_health",
                        "本地服务已启动，但自动建立本地会话失败。",
                        Some(err),
                        data_dir_str,
                        llm_view.configured,
                    );
                }
            };
            spawn_ticket_watcher(
                app.clone(),
                port,
                root.clone(),
                local_admin_password.clone(),
                sess.token.clone(),
            );
            return StandaloneStartResult {
                ok: true,
                already_running: false,
                error_kind: None,
                stage: "ready".to_string(),
                message: "本地服务已就绪。".to_string(),
                detail: None,
                port: Some(port),
                base_url: Some(format!("http://127.0.0.1:{port}")),
                data_dir: data_dir_str,
                llm_configured: llm_view.configured,
                auth_token: Some(sess.token),
                auth_username: Some(sess.username),
                auth_role: Some(sess.role),
            };
        }
        let exited_early = jvm_slot()
            .lock()
            .ok()
            .and_then(|mut g| g.as_mut().and_then(|r| r.child.try_wait().ok().flatten()))
            .is_some();
        if exited_early {
            stop_sidecar_jvm();
            let last_line = read_last_error_line(&log_file);
            return fail("JVM_EXITED", "waiting_health", "本地服务启动后意外退出。",
                last_line.or_else(|| Some("请查看本地日志文件或点「重试启动」。".to_string())),
                data_dir_str, llm_view.configured);
        }
        thread::sleep(Duration::from_millis(500));
    }

    fail("TIMEOUT", "waiting_health", "等待本地服务就绪超时。",
        Some("首次启动可能稍慢，可点「重新检测」或查看日志。".to_string()), data_dir_str, llm_view.configured)
}

#[tauri::command]
pub fn get_standalone_status(app: AppHandle) -> StandaloneStatus {
    build_status(&app)
}

#[tauri::command]
pub async fn get_standalone_session() -> Result<StandaloneSession, String> {
    tauri::async_runtime::spawn_blocking(|| {
        let Some(port) = cleanup_if_exited() else {
            return Err("本地服务未运行".to_string());
        };
        if !check_health_tcp(port) {
            return Err("本地服务尚未就绪".to_string());
        }
        let secrets = dpapi_secrets::load_secrets(&app_data_root())?;
        let password = secrets
            .local_admin_password
            .filter(|s| s.trim().len() >= 32)
            .ok_or_else(|| "本地随机凭据未初始化".to_string())?;
        exchange_local_admin_session(port, "admin", &password)
    })
    .await
    .map_err(|_| "建立本地会话任务中断".to_string())?
}

#[tauri::command]
pub async fn start_standalone_backend(app: AppHandle) -> Result<StandaloneStartResult, String> {
    tauri::async_runtime::spawn_blocking(move || start_standalone_sync(app))
        .await
        .map_err(|_| "启动本地服务任务中断".to_string())
}

#[tauri::command]
pub async fn stop_standalone_backend() -> Result<(), String> {
    tauri::async_runtime::spawn_blocking(stop_sidecar_jvm)
        .await
        .map_err(|_| "停止本地服务失败".to_string())
}

#[tauri::command]
pub async fn restart_standalone_backend(app: AppHandle) -> Result<StandaloneStartResult, String> {
    tauri::async_runtime::spawn_blocking(move || {
        stop_sidecar_jvm();
        thread::sleep(Duration::from_millis(400));
        start_standalone_sync(app)
    })
    .await
    .map_err(|_| "重启本地服务失败".to_string())
}

#[tauri::command]
pub fn get_llm_settings() -> LlmSettingsView {
    dpapi_secrets::build_settings_view(&app_data_root())
}

#[tauri::command]
pub fn save_llm_settings(
    api_key: Option<String>,
    base_url: Option<String>,
    model: Option<String>,
) -> Result<LlmSettingsView, String> {
    dpapi_secrets::update_llm_settings(&app_data_root(), api_key, base_url, model)
}

#[tauri::command]
pub fn clear_llm_api_key() -> Result<LlmSettingsView, String> {
    dpapi_secrets::clear_api_key(&app_data_root())
}

#[tauri::command]
pub fn set_notify_enabled(enabled: bool) {
    NOTIFY_ENABLED.store(enabled, Ordering::SeqCst);
}

pub fn is_notify_enabled() -> bool {
    NOTIFY_ENABLED.load(Ordering::SeqCst)
}

pub fn log_desktop_event(message: &str) {
    append_notify_log(&app_data_root(), message);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn strip_verbatim_prefix_handles_drive_unc_and_plain_paths() {
        assert_eq!(
            strip_verbatim_prefix_str(r"\\?\C:\Users\demo\OpsPilot\sidecar\opspilot-standalone.jar"),
            r"C:\Users\demo\OpsPilot\sidecar\opspilot-standalone.jar"
        );
        assert_eq!(
            strip_verbatim_prefix_str(r"\\?\UNC\fileserver\share\OpsPilot\sidecar"),
            r"\\fileserver\share\OpsPilot\sidecar"
        );
        assert_eq!(
            strip_verbatim_prefix_str(r"C:\Program Files\OpsPilot\sidecar"),
            r"C:\Program Files\OpsPilot\sidecar"
        );
        assert_eq!(
            strip_verbatim_prefix_str("/opt/opspilot/sidecar"),
            "/opt/opspilot/sidecar"
        );
    }

    #[test]
    fn decode_log_bytes_handles_utf8_and_non_utf8() {
        assert_eq!(decode_log_bytes("错误: 启动失败".as_bytes()), "错误: 启动失败");
        let non_utf8 = [0xB4u8, 0xED, 0xCE, 0xF3, b':', b' ', b'b', b'a', b'd'];
        let decoded = decode_log_bytes(&non_utf8);
        assert!(!decoded.is_empty());
        assert!(decoded.contains("bad"));
    }

    #[test]
    fn read_last_error_line_reads_non_utf8_and_sanitizes() {
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let path = std::env::temp_dir().join(format!("opspilot-log-test-{unique}.log"));
        let mut bytes = Vec::new();
        bytes.extend_from_slice(b"first line\n");
        bytes.extend_from_slice(&[0xB4u8, 0xED, 0xCE, 0xF3, b':', b' ']);
        bytes.extend_from_slice(b"token=secret123 jar_broken\r\n   \n");
        fs::write(&path, &bytes).expect("write temp log");
        let got = read_last_error_line(&path);
        let _ = fs::remove_file(&path);
        let line = got.expect("should return non-empty decoded line");
        assert!(line.contains("jar_broken"));
        assert!(!line.contains("secret123"));
    }

    #[test]
    fn parse_local_login_response_supports_plain_and_chunked_json() {
        let plain = b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n\r\n{\"code\":0,\"data\":{\"token\":\"tok-123\",\"username\":\"admin\",\"role\":\"ADMIN\"}}";
        let s1 = parse_local_login_response(plain, 18089).expect("plain response");
        assert_eq!(s1.token, "tok-123");
        assert_eq!(s1.username, "admin");
        assert_eq!(s1.role, "ADMIN");

        let body = "{\"code\":0,\"data\":{\"token\":\"tok-chunk\",\"username\":\"admin\",\"role\":\"ADMIN\"}}";
        let chunked = format!(
            "HTTP/1.1 200 \r\nTransfer-Encoding: chunked\r\n\r\n{:x}\r\n{}\r\n0\r\n\r\n",
            body.len(),
            body
        );
        let s2 = parse_local_login_response(chunked.as_bytes(), 18090).expect("chunked response");
        assert_eq!(s2.token, "tok-chunk");
        assert_eq!(s2.base_url, "http://127.0.0.1:18090");

        let denied = b"HTTP/1.1 403 Forbidden\r\n\r\n{\"code\":10003,\"message\":\"bad\"}";
        assert!(parse_local_login_response(denied, 18089).is_err());
    }

    #[test]
    fn parse_diff_and_format_ticket_notifications() {
        let body = r#"{"code":0,"data":[{"id":10,"ticketNo":"OPS-10","serviceName":"api-a","severity":"P0","faultDomain":"APP"},{"id":11,"ticketNo":"OPS-11","serviceName":"api-b","severity":"P1","faultDomain":"DB"}]}"#;
        let raw = format!("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n\r\n{body}");
        let list = parse_tickets_response(raw.as_bytes()).expect("tickets parsed");
        assert_eq!(list.len(), 2);

        let mut known = HashSet::from([10i64]);
        let fresh = diff_new_tickets(&mut known, &list);
        assert_eq!(fresh.len(), 1);
        assert_eq!(fresh[0].ticket_no, "OPS-11");
        let (title, msg) = format_ticket_notification(&fresh);
        assert!(title.contains("发现新故障工单"));
        assert!(msg.contains("OPS-11") && msg.contains("api-b"));

        let empty = diff_new_tickets(&mut known, &list);
        assert!(empty.is_empty());

        let unauth = b"HTTP/1.1 401 Unauthorized\r\n\r\n{\"code\":10003}";
        assert!(matches!(parse_tickets_response(unauth), Err(HttpFetchError::Unauthorized)));
    }
}
