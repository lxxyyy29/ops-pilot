//! 免 Docker 单机版桌面端 sidecar JVM 生命周期管理：
//! - 直连自带 sidecar/jre/bin/java.exe，完全不依赖系统 Java / PATH
//! - 数据与日志存 %LOCALAPPDATA%\OpsPilot\{data,logs}（卸载不删用户数据）
//! - 绑定 Windows Job Object：托盘最小化保持运行，退出/崩溃时干净回收无孤儿进程
//! - 自动挑选空闲回环端口（默认 18089，冲突自动顺延至 18109）
//! - LLM API Key 与随机 JWT Secret 仅从 DPAPI secrets.dat 解密后经子进程环境变量注入内存

use crate::dpapi_secrets::{self, LlmSettingsView};
use crate::windows_job;
use serde::Serialize;
use std::fs::{self, OpenOptions};
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::{Mutex, OnceLock};
use std::thread;
use std::time::{Duration, Instant};
use tauri::{AppHandle, Emitter, Manager};

const PROGRESS_EVENT: &str = "local-backend://progress";
const PORT_START: u16 = 18089;
const PORT_END: u16 = 18109;
const HEALTH_WAIT_TIMEOUT: Duration = Duration::from_secs(60);
const MAX_LOG_BYTES: u64 = 5 * 1024 * 1024;

struct RunningJvm {
    child: Child,
    port: u16,
}

static RUNNING_JVM: OnceLock<Mutex<Option<RunningJvm>>> = OnceLock::new();
static START_LOCK: OnceLock<Mutex<()>> = OnceLock::new();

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

fn find_sidecar_paths(app: &AppHandle) -> Option<(PathBuf, PathBuf, PathBuf)> {
    let mut candidates = Vec::new();
    if let Ok(res_dir) = app.path().resource_dir() {
        candidates.push(res_dir.join("sidecar"));
    }
    if let Ok(exe) = std::env::current_exe() {
        if let Some(parent) = exe.parent() {
            candidates.push(parent.join("sidecar"));
            candidates.push(parent.join("resources").join("sidecar"));
        }
    }
    for dir in candidates {
        let java_bin = if cfg!(windows) {
            dir.join("jre").join("bin").join("java.exe")
        } else {
            dir.join("jre").join("bin").join("java")
        };
        let jar_path = dir.join("opspilot-standalone.jar");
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

fn read_last_error_line(log_file: &Path) -> Option<String> {
    let raw = fs::read_to_string(log_file).ok()?;
    let last = raw
        .lines()
        .rev()
        .find(|line| !line.trim().is_empty())
        .map(crate::local_backend::sanitize_output)?;
    if last.is_empty() { None } else { Some(last) }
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
            };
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
    let secrets = match dpapi_secrets::ensure_jwt_secret(&root) {
        Ok(s) => s,
        Err(err) => return fail("START_FAILED", "checking_docker", "初始化本地安全凭证失败。",
            Some(err), data_dir_str, llm_view.configured),
    };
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
        "-Duser.timezone=Asia/Shanghai",
        "-jar",
    ])
    .arg(&jar_path)
    .arg("--spring.profiles.active=standalone")
    .current_dir(&data_dir)
    .env("OPSPILOT_SERVER_PORT", port.to_string())
    .env("OPSPILOT_DATA_DIR", &data_dir_str)
    .env("OPSPILOT_JWT_SECRET", secrets.jwt_secret.unwrap_or_default())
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
