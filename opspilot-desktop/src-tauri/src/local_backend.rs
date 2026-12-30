use serde::{Deserialize, Serialize};
use std::fs::{self, File};
use std::io::Read;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::thread;
use std::time::{Duration, Instant};
use tauri::{AppHandle, Emitter, Manager};

pub const DEFAULT_PROJECT_DIR: &str = "";
const CONFIG_FILE_NAME: &str = "local-backend.json";
const PROGRESS_EVENT: &str = "local-backend://progress";
const MAX_COMPOSE_BYTES: u64 = 64 * 1024;
const MAX_CAPTURED_CHARS: usize = 4000;
const DOCKER_ENGINE_WAIT: Duration = Duration::from_secs(45);
const DOCKER_INFO_TIMEOUT: Duration = Duration::from_secs(10);
const COMPOSE_UP_TIMEOUT: Duration = Duration::from_secs(150);

static START_IN_PROGRESS: AtomicBool = AtomicBool::new(false);

struct StartGuard;
impl Drop for StartGuard {
    fn drop(&mut self) {
        START_IN_PROGRESS.store(false, Ordering::SeqCst);
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
struct LocalBackendConfig {
    project_dir: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BackendDirStatus {
    pub path: String,
    pub configured: bool,
    pub valid: bool,
    pub has_demo_compose: bool,
    pub default_path: String,
    pub reason: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BackendProgressPayload {
    pub stage: String,
    pub message: String,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct StartBackendResult {
    pub ok: bool,
    pub error_kind: Option<String>,
    pub stage: String,
    pub message: String,
    pub detail: Option<String>,
    pub project_dir: Option<String>,
    pub docker_started: bool,
    pub uses_demo_compose: bool,
}

fn emit_progress(app: &AppHandle, stage: &str, message: &str) {
    let _ = app.emit(
        PROGRESS_EVENT,
        BackendProgressPayload {
            stage: stage.to_string(),
            message: message.to_string(),
        },
    );
}

fn config_file_path(app: &AppHandle) -> Result<PathBuf, String> {
    let dir = app
        .path()
        .app_config_dir()
        .map_err(|_| "无法读取桌面端配置目录".to_string())?;
    Ok(dir.join(CONFIG_FILE_NAME))
}

fn load_saved_project_dir(app: &AppHandle) -> Option<String> {
    let path = config_file_path(app).ok()?;
    let raw = fs::read_to_string(path).ok()?;
    let cfg: LocalBackendConfig = serde_json::from_str(&raw).ok()?;
    cfg.project_dir
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
}

fn save_project_dir(app: &AppHandle, dir: Option<&str>) -> Result<(), String> {
    let path = config_file_path(app)?;
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).map_err(|_| "无法创建桌面端配置目录".to_string())?;
    }
    let cfg = LocalBackendConfig {
        project_dir: dir.map(|s| s.trim().to_string()).filter(|s| !s.is_empty()),
    };
    let json = serde_json::to_string_pretty(&cfg).map_err(|_| "配置序列化失败".to_string())?;
    fs::write(path, json).map_err(|_| "保存项目目录配置失败".to_string())
}

pub fn validate_project_dir(dir: &Path) -> Result<bool, String> {
    if !dir.is_dir() {
        return Err("文件夹不存在或无法访问".to_string());
    }
    let compose_path = dir.join("docker-compose.yml");
    if !compose_path.is_file() {
        return Err("该文件夹里没有找到 docker-compose.yml".to_string());
    }
    let mut content = String::new();
    let mut file = File::open(&compose_path).map_err(|_| "无法读取 docker-compose.yml".to_string())?;
    file.by_ref()
        .take(MAX_COMPOSE_BYTES)
        .read_to_string(&mut content)
        .map_err(|_| "docker-compose.yml 内容无法识别".to_string())?;
    if !content.contains("opspilot-backend") || !content.contains("opspilot-web") {
        return Err("这个文件夹不像 OpsPilot 项目目录，请重新选择".to_string());
    }
    Ok(dir.join("docker-compose.demo.yml").is_file())
}

pub fn resolve_project_dir(configured: Option<&str>, default_path: &str) -> BackendDirStatus {
    if let Some(raw) = configured.map(str::trim).filter(|s| !s.is_empty()) {
        match validate_project_dir(Path::new(raw)) {
            Ok(has_demo) => {
                return BackendDirStatus {
                    path: raw.to_string(),
                    configured: true,
                    valid: true,
                    has_demo_compose: has_demo,
                    default_path: default_path.to_string(),
                    reason: None,
                };
            }
            Err(reason) => {
                return BackendDirStatus {
                    path: raw.to_string(),
                    configured: true,
                    valid: false,
                    has_demo_compose: false,
                    default_path: default_path.to_string(),
                    reason: Some(reason),
                };
            }
        }
    }
    if default_path.trim().is_empty() {
        return BackendDirStatus {
            path: String::new(),
            configured: false,
            valid: false,
            has_demo_compose: false,
            default_path: String::new(),
            reason: Some("尚未选择 OpsPilot 项目目录".to_string()),
        };
    }
    match validate_project_dir(Path::new(default_path)) {
        Ok(has_demo) => BackendDirStatus {
            path: default_path.to_string(),
            configured: false,
            valid: true,
            has_demo_compose: has_demo,
            default_path: default_path.to_string(),
            reason: None,
        },
        Err(reason) => BackendDirStatus {
            path: default_path.to_string(),
            configured: false,
            valid: false,
            has_demo_compose: false,
            default_path: default_path.to_string(),
            reason: Some(reason),
        },
    }
}

pub fn compose_args(has_demo_compose: bool) -> Vec<&'static str> {
    if has_demo_compose {
        vec!["compose", "-f", "docker-compose.yml", "-f", "docker-compose.demo.yml", "up", "-d"]
    } else {
        vec!["compose", "-f", "docker-compose.yml", "up", "-d"]
    }
}

fn redact_token_value(segment: &str) -> String {
    let lower = segment.to_ascii_lowercase();
    for key in ["password=", "passwd=", "secret=", "token=", "api_key=", "apikey="] {
        if let Some(pos) = lower.find(key) {
            let prefix_end = pos + key.len();
            let rest = &segment[prefix_end..];
            let end = rest.find(|c: char| c.is_whitespace() || c == ',' || c == ';' || c == '"' || c == '\'').unwrap_or(rest.len());
            return format!("{}***{}", &segment[..prefix_end], &rest[end..]);
        }
    }
    segment.to_string()
}

pub fn sanitize_output(raw: &str) -> String {
    let mut cleaned = String::new();
    for token in raw.split_whitespace() {
        let low = token.to_ascii_lowercase();
        let next = if low.starts_with("sk-") && token.len() > 8 {
            "***".to_string()
        } else if low.starts_with("eyj") && token.contains('.') && token.len() > 24 {
            "***".to_string()
        } else if let Some(scheme_pos) = token.find("://") {
            let after = &token[scheme_pos + 3..];
            if let Some(at_pos) = after.find('@') {
                if after[..at_pos].contains(':') {
                    format!("{}://***@{}", &token[..scheme_pos], &after[at_pos + 1..])
                } else {
                    redact_token_value(token)
                }
            } else {
                redact_token_value(token)
            }
        } else {
            redact_token_value(token)
        };
        if !cleaned.is_empty() {
            cleaned.push(' ');
        }
        cleaned.push_str(&next);
        if cleaned.chars().count() >= 200 {
            break;
        }
    }
    cleaned.chars().take(200).collect()
}

fn is_docker_daemon_error(raw: &str) -> bool {
    let low = raw.to_ascii_lowercase();
    low.contains("pipe/docker_engine")
        || low.contains("dockerdesktoplinuxengine")
        || low.contains("error during connect")
        || low.contains("is the docker daemon running")
        || low.contains("cannot connect to the docker daemon")
        || low.contains("the system cannot find the file specified")
}

fn extract_conflict_port(raw: &str) -> Option<String> {
    let low = raw.to_ascii_lowercase();
    for marker in ["127.0.0.1:", "0.0.0.0:", "[::]:", "port "] {
        if let Some(pos) = low.find(marker) {
            let digits: String = raw[pos + marker.len()..]
                .chars()
                .take_while(|c| c.is_ascii_digit())
                .collect();
            if !digits.is_empty() && digits.len() <= 5 {
                return Some(digits);
            }
        }
    }
    None
}

pub fn classify_compose_error(raw: &str) -> (&'static str, String, Option<String>) {
    let low = raw.to_ascii_lowercase();
    if is_docker_daemon_error(raw) {
        return (
            "DOCKER_NOT_READY",
            "Docker Desktop 还没启动或引擎未就绪。".to_string(),
            Some("请先打开 Docker Desktop，等它显示正在运行后再点「重试启动」。".to_string()),
        );
    }
    if low.contains("no such file or directory") && low.contains("compose") {
        return (
            "DIR_MISSING",
            "没有找到 OpsPilot 的启动配置文件。".to_string(),
            Some("请点击「选择项目文件夹」，重新指向 OpsPilot 项目根目录。".to_string()),
        );
    }
    if low.contains("address already in use") || low.contains("port is already allocated") || low.contains("bind:") {
        let port_hint = extract_conflict_port(raw)
            .map(|p| format!("本地 {p} 端口已被其他程序占用。"))
            .unwrap_or_else(|| "所需端口已被其他程序占用。".to_string());
        return (
            "START_FAILED",
            port_hint,
            Some("请先关闭占用该端口的程序，或在设置里改用其他地址后重试。".to_string()),
        );
    }
    if low.contains("pull access denied") || low.contains("timeout") || low.contains("network") {
        return (
            "START_FAILED",
            "拉取镜像或网络连接超时，暂时没能启动服务。".to_string(),
            Some("请确认网络可用（或本地镜像已构建完成）后再点「重试启动」。".to_string()),
        );
    }
    let brief = sanitize_output(raw);
    let hint = if brief.is_empty() {
        "请确认 Docker 正常运行且端口未被占用，然后点「重试启动」。".to_string()
    } else {
        format!("原因摘要：{brief}")
    };
    ("START_FAILED", "本地服务启动时遇到异常。".to_string(), Some(hint))
}

#[cfg(windows)]
fn apply_no_window(cmd: &mut Command) {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    cmd.creation_flags(CREATE_NO_WINDOW);
}

#[cfg(not(windows))]
fn apply_no_window(_cmd: &mut Command) {}

fn find_docker_executable() -> Option<PathBuf> {
    let candidates = [
        PathBuf::from(r"C:\Program Files\Docker\Docker\resources\bin\docker.exe"),
        PathBuf::from("docker"),
    ];
    for candidate in candidates {
        if candidate.is_absolute() && !candidate.is_file() {
            continue;
        }
        let mut cmd = Command::new(&candidate);
        cmd.arg("--version").stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::null());
        apply_no_window(&mut cmd);
        if let Ok(status) = cmd.status() {
            if status.success() {
                return Some(candidate);
            }
        }
    }
    None
}

fn docker_desktop_exe_path() -> Option<PathBuf> {
    let mut candidates = vec![PathBuf::from(r"C:\Program Files\Docker\Docker\Docker Desktop.exe")];
    if let Ok(local_app_data) = std::env::var("LOCALAPPDATA") {
        candidates.push(
            PathBuf::from(local_app_data)
                .join("Programs")
                .join("Docker")
                .join("Docker")
                .join("Docker Desktop.exe"),
        );
    }
    candidates.into_iter().find(|p| p.is_file())
}

fn run_command_with_timeout(mut cmd: Command, timeout: Duration) -> Result<(bool, String), String> {
    cmd.stdin(Stdio::null()).stdout(Stdio::piped()).stderr(Stdio::piped());
    apply_no_window(&mut cmd);
    let mut child = cmd.spawn().map_err(|e| format!("无法启动命令：{e}"))?;
    let stdout = child.stdout.take();
    let stderr = child.stderr.take();
    let out_handle = thread::spawn(move || {
        let mut buf = String::new();
        if let Some(r) = stdout {
            let _ = r.take(MAX_CAPTURED_CHARS as u64).read_to_string(&mut buf);
        }
        buf
    });
    let err_handle = thread::spawn(move || {
        let mut buf = String::new();
        if let Some(r) = stderr {
            let _ = r.take(MAX_CAPTURED_CHARS as u64).read_to_string(&mut buf);
        }
        buf
    });

    let start = Instant::now();
    let exit_status = loop {
        match child.try_wait() {
            Ok(Some(status)) => break Some(status),
            Ok(None) => {
                if start.elapsed() >= timeout {
                    let _ = child.kill();
                    let _ = child.wait();
                    break None;
                }
                thread::sleep(Duration::from_millis(200));
            }
            Err(e) => return Err(format!("等待命令结果失败：{e}")),
        }
    };
    let out = out_handle.join().unwrap_or_default();
    let err = err_handle.join().unwrap_or_default();
    let combined = if err.trim().is_empty() { out } else { err };
    match exit_status {
        Some(status) => Ok((status.success(), combined)),
        None => Ok((false, "timeout waiting for command".to_string())),
    }
}

fn is_docker_engine_ready(docker_bin: &Path) -> Result<(), String> {
    let mut cmd = Command::new(docker_bin);
    cmd.args(["info", "--format", "{{.ServerVersion}}"]);
    match run_command_with_timeout(cmd, DOCKER_INFO_TIMEOUT) {
        Ok((true, _)) => Ok(()),
        Ok((false, output)) => Err(output),
        Err(err) => Err(err),
    }
}

fn try_launch_docker_desktop() -> bool {
    let Some(exe) = docker_desktop_exe_path() else {
        return false;
    };
    let mut cmd = Command::new(exe);
    cmd.stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::null());
    cmd.spawn().is_ok()
}

fn pick_folder_native() -> Result<Option<String>, String> {
    #[cfg(windows)]
    {
        let script = concat!(
            "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8; ",
            "Add-Type -AssemblyName System.Windows.Forms; ",
            "$owner = New-Object System.Windows.Forms.Form; $owner.TopMost = $true; ",
            "$dlg = New-Object System.Windows.Forms.FolderBrowserDialog; ",
            "$dlg.Description = '请选择 OpsPilot 项目根目录（包含 docker-compose.yml）'; ",
            "$dlg.ShowNewFolderButton = $false; ",
            "if ($dlg.ShowDialog($owner) -eq [System.Windows.Forms.DialogResult]::OK) { ",
            "[Console]::Write($dlg.SelectedPath) }; ",
            "$owner.Dispose()"
        );
        let mut cmd = Command::new("powershell.exe");
        cmd.args(["-NoProfile", "-NonInteractive", "-Sta", "-Command", script]);
        let (ok, output) = run_command_with_timeout(cmd, Duration::from_secs(180))?;
        if !ok {
            return Err("无法打开文件夹选择窗口".to_string());
        }
        let picked = output.trim().to_string();
        if picked.is_empty() {
            Ok(None)
        } else {
            Ok(Some(picked))
        }
    }
    #[cfg(not(windows))]
    {
        Err("当前系统暂不支持自动弹出目录选择框".to_string())
    }
}

fn fail_result(
    kind: &str,
    stage: &str,
    message: String,
    detail: Option<String>,
    project_dir: Option<String>,
    docker_started: bool,
    uses_demo_compose: bool,
) -> StartBackendResult {
    StartBackendResult {
        ok: false,
        error_kind: Some(kind.to_string()),
        stage: stage.to_string(),
        message,
        detail,
        project_dir,
        docker_started,
        uses_demo_compose,
    }
}

fn start_local_backend_sync(app: AppHandle) -> StartBackendResult {
    if START_IN_PROGRESS
        .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
        .is_err()
    {
        return fail_result(
            "BUSY",
            "starting_stack",
            "上一次启动还在进行，请稍候片刻。".to_string(),
            None,
            None,
            false,
            false,
        );
    }
    let _guard = StartGuard;

    emit_progress(&app, "locating", "正在检查项目目录…");
    let saved = load_saved_project_dir(&app);
    let dir_status = resolve_project_dir(saved.as_deref(), DEFAULT_PROJECT_DIR);
    if !dir_status.valid {
        return fail_result(
            "DIR_MISSING",
            "locating",
            dir_status
                .reason
                .unwrap_or_else(|| "没在默认位置找到可启动的项目文件。".to_string()),
            Some("请点「选择项目文件夹」指向 OpsPilot 项目根目录，以后会自动记住。".to_string()),
            Some(dir_status.path),
            false,
            false,
        );
    }
    let project_dir = dir_status.path.clone();
    let has_demo = dir_status.has_demo_compose;

    emit_progress(&app, "checking_docker", "正在检查 Docker 服务状态…");
    let Some(docker_bin) = find_docker_executable() else {
        return fail_result(
            "DOCKER_NOT_READY",
            "checking_docker",
            "这台电脑没有检测到 Docker Desktop。".to_string(),
            Some("请先安装并打开 Docker Desktop，然后再点「重试启动」。".to_string()),
            Some(project_dir),
            false,
            has_demo,
        );
    };

    let mut docker_started = false;
    if is_docker_engine_ready(&docker_bin).is_err() {
        emit_progress(&app, "starting_docker", "正在打开 Docker Desktop，等待引擎就绪…");
        if try_launch_docker_desktop() {
            docker_started = true;
            let start = Instant::now();
            let mut ready = false;
            while start.elapsed() < DOCKER_ENGINE_WAIT {
                thread::sleep(Duration::from_secs(2));
                if is_docker_engine_ready(&docker_bin).is_ok() {
                    ready = true;
                    break;
                }
            }
            if !ready {
                return fail_result(
                    "DOCKER_NOT_READY",
                    "starting_docker",
                    "Docker Desktop 已尝试启动，但引擎还没准备好。".to_string(),
                    Some("请等 Docker Desktop 窗口显示正在运行后，再点「重试启动」。".to_string()),
                    Some(project_dir),
                    true,
                    has_demo,
                );
            }
        } else {
            return fail_result(
                "DOCKER_NOT_READY",
                "checking_docker",
                "Docker Desktop 没有运行，且未能自动拉起。".to_string(),
                Some("请先手动打开 Docker Desktop，等它显示正在运行后再点「重试启动」。".to_string()),
                Some(project_dir),
                false,
                has_demo,
            );
        }
    }

    emit_progress(&app, "starting_stack", "正在启动本地后端服务…");
    let mut cmd = Command::new(&docker_bin);
    cmd.args(compose_args(has_demo)).current_dir(&project_dir);
    match run_command_with_timeout(cmd, COMPOSE_UP_TIMEOUT) {
        Ok((true, _)) => StartBackendResult {
            ok: true,
            error_kind: None,
            stage: "waiting_health".to_string(),
            message: "服务已启动，正在等待后端准备完成…".to_string(),
            detail: None,
            project_dir: Some(project_dir),
            docker_started,
            uses_demo_compose: has_demo,
        },
        Ok((false, output)) => {
            let (kind, msg, hint) = classify_compose_error(&output);
            fail_result(kind, "starting_stack", msg, hint, Some(project_dir), docker_started, has_demo)
        }
        Err(err) => fail_result(
            "START_FAILED",
            "starting_stack",
            "启动本地服务时遇到异常。".to_string(),
            Some(sanitize_output(&err)),
            Some(project_dir),
            docker_started,
            has_demo,
        ),
    }
}

#[tauri::command]
pub fn get_local_backend_config(app: AppHandle) -> Result<BackendDirStatus, String> {
    let saved = load_saved_project_dir(&app);
    Ok(resolve_project_dir(saved.as_deref(), DEFAULT_PROJECT_DIR))
}

#[tauri::command]
pub async fn pick_local_backend_dir(app: AppHandle) -> Result<Option<BackendDirStatus>, String> {
    let picked = tauri::async_runtime::spawn_blocking(pick_folder_native)
        .await
        .map_err(|_| "打开目录选择框失败".to_string())??;
    let Some(dir) = picked else {
        return Ok(None);
    };
    match validate_project_dir(Path::new(&dir)) {
        Ok(has_demo) => {
            save_project_dir(&app, Some(&dir))?;
            Ok(Some(BackendDirStatus {
                path: dir,
                configured: true,
                valid: true,
                has_demo_compose: has_demo,
                default_path: DEFAULT_PROJECT_DIR.to_string(),
                reason: None,
            }))
        }
        Err(reason) => Ok(Some(BackendDirStatus {
            path: dir,
            configured: false,
            valid: false,
            has_demo_compose: false,
            default_path: DEFAULT_PROJECT_DIR.to_string(),
            reason: Some(reason),
        })),
    }
}

#[tauri::command]
pub fn reset_local_backend_dir(app: AppHandle) -> Result<BackendDirStatus, String> {
    save_project_dir(&app, None)?;
    Ok(resolve_project_dir(None, DEFAULT_PROJECT_DIR))
}

#[tauri::command]
pub async fn start_local_backend(app: AppHandle) -> Result<StartBackendResult, String> {
    tauri::async_runtime::spawn_blocking(move || start_local_backend_sync(app))
        .await
        .map_err(|_| "启动任务意外中断，请重试".to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn compose_args_use_demo_when_present() {
        assert_eq!(
            compose_args(true),
            vec!["compose", "-f", "docker-compose.yml", "-f", "docker-compose.demo.yml", "up", "-d"]
        );
        assert_eq!(compose_args(false), vec!["compose", "-f", "docker-compose.yml", "up", "-d"]);
    }

    #[test]
    fn sanitize_redacts_secrets_and_urls() {
        let out = sanitize_output("err password=supersecret token=abc123 sk-1234567890abcdef http://user:pass@host:8080/x");
        assert!(!out.contains("supersecret"));
        assert!(!out.contains("abc123"));
        assert!(!out.contains("sk-1234567890abcdef"));
        assert!(!out.contains("user:pass"));
        assert!(out.contains("http://***@host:8080/x"));
    }

    #[test]
    fn classify_distinguishes_three_failure_kinds() {
        let (k1, _, _) = classify_compose_error("error during connect: open //./pipe/dockerDesktopLinuxEngine: The system cannot find the file specified.");
        assert_eq!(k1, "DOCKER_NOT_READY");

        let (k2, _, _) = classify_compose_error("open docker-compose.yml: no such file or directory");
        assert_eq!(k2, "DIR_MISSING");

        let (k3, m3, _) = classify_compose_error("ports are not available: bind: 127.0.0.1:18088 address already in use");
        assert_eq!(k3, "START_FAILED");
        assert!(m3.contains("18088"));
    }

    #[test]
    fn resolve_project_dir_handles_empty_default_without_author_path() {
        let status = resolve_project_dir(None, DEFAULT_PROJECT_DIR);
        assert!(!status.configured);
        assert!(!status.valid);
        assert!(status.path.is_empty());
        assert!(status.default_path.is_empty());
    }
}
