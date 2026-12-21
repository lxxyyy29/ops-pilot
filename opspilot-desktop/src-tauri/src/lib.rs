use tauri::{
    menu::{Menu, MenuItem},
    tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent},
    AppHandle, Manager, WindowEvent,
};
use tauri_plugin_global_shortcut::{Code, GlobalShortcutExt, Modifiers, Shortcut, ShortcutState};

/// 一键更新：下载 GitHub Release 的 NSIS 安装包，校验 SHA256 后静默安装并重启。
/// 只接受本仓库 Release 资产地址 + 64 位十六进制摘要，防止前端被注入任意程序地址。
/// 官方 tauri-plugin-updater 需签名私钥进 CI Secrets 才能出包，当前无该通道，
/// 故用 GitHub API 资产 digest 做完整性校验（HTTPS + SHA256 双重保证）。
#[tauri::command]
async fn download_and_install_update(app: AppHandle, url: String, sha256: String) -> Result<(), String> {
    const PREFIX: &str = "https://github.com/lxxyyy29/ops-pilot/releases/download/";
    if !url.starts_with(PREFIX) || !url.ends_with("-setup.exe") {
        return Err("更新地址不合法：只接受本仓库 Release 的安装包".to_string());
    }
    let sha = sha256.trim().to_ascii_lowercase();
    if sha.len() != 64 || !sha.chars().all(|c| c.is_ascii_hexdigit()) {
        return Err("更新包缺少 SHA256 校验值，已拒绝自动安装，请前往下载页手动更新".to_string());
    }
    #[cfg(not(windows))]
    {
        let _ = (app, url, sha);
        Err("自动更新目前仅支持 Windows 桌面端".to_string())
    }
    #[cfg(windows)]
    {
        let exe = std::env::current_exe().map_err(|e| e.to_string())?;
        // URL/摘要/路径全部经环境变量传入，不拼进脚本字符串，杜绝命令注入
        let script = concat!(
            "$ErrorActionPreference='Stop';[Net.ServicePointManager]::SecurityProtocol='Tls12';",
            "$dst=Join-Path $env:TEMP 'OpsPilot-update-setup.exe';",
            "Invoke-WebRequest -Uri $env:OPSPILOT_UPDATE_URL -OutFile $dst -UseBasicParsing;",
            "$hash=(Get-FileHash -Path $dst -Algorithm SHA256).Hash.ToLower();",
            "if($hash -ne $env:OPSPILOT_UPDATE_SHA256){Remove-Item $dst -Force -ErrorAction SilentlyContinue;throw 'SHA256 mismatch'};",
            "$env:OPSPILOT_UPDATE_DST=$dst;",
            "Start-Process powershell -WindowStyle Hidden -ArgumentList '-NoProfile','-Command',",
            "'Start-Sleep -Seconds 2; Start-Process -FilePath $env:OPSPILOT_UPDATE_DST -ArgumentList '/S' -Wait; Start-Process -FilePath $env:OPSPILOT_UPDATE_EXE'"
        );
        let status = std::process::Command::new("powershell")
            .args(["-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", script])
            .env("OPSPILOT_UPDATE_URL", &url)
            .env("OPSPILOT_UPDATE_SHA256", &sha)
            .env("OPSPILOT_UPDATE_EXE", &exe)
            .status()
            .map_err(|e| format!("启动更新下载失败：{e}"))?;
        if !status.success() {
            return Err("更新包下载或校验失败，请检查网络后重试，或前往下载页手动更新".to_string());
        }
        // 安装器由隐藏的 helper 在本进程退出后静默运行，装完自动拉起新版
        app.exit(0);
        Ok(())
    }
}

/// 切换主窗口显示 / 隐藏（托盘点击、全局快捷键共用）
fn show_main_window(app: &AppHandle) {
    if let Some(window) = app.get_webview_window("main") {
        let _ = window.show();
        let _ = window.unminimize();
        let _ = window.set_focus();
    }
}

fn toggle_main_window(app: &AppHandle) {
    if let Some(window) = app.get_webview_window("main") {
        let visible = window.is_visible().unwrap_or(false);
        let minimized = window.is_minimized().unwrap_or(false);
        if visible && !minimized {
            let _ = window.hide();
        } else {
            let _ = window.show();
            let _ = window.unminimize();
            let _ = window.set_focus();
        }
    }
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    // 全局快捷键 Ctrl+Shift+O：呼出 / 隐藏主窗口
    let toggle_shortcut = Shortcut::new(Some(Modifiers::CONTROL | Modifiers::SHIFT), Code::KeyO);

    tauri::Builder::default()
        .invoke_handler(tauri::generate_handler![download_and_install_update])
        // 记住窗口位置 / 尺寸 / 最大化状态
        .plugin(tauri_plugin_window_state::Builder::default().build())
        // 用系统默认浏览器打开 GitHub / Release 等外链
        .plugin(tauri_plugin_opener::init())
        .plugin(
            tauri_plugin_global_shortcut::Builder::new()
                .with_handler(move |app, shortcut, event| {
                    if event.state() == ShortcutState::Pressed && shortcut == &toggle_shortcut {
                        toggle_main_window(app);
                    }
                })
                .build(),
        )
        .plugin(tauri_plugin_notification::init())
        .plugin(tauri_plugin_single_instance::init(|app, _args, _cwd| {
            show_main_window(app);
        }))
        .setup(|app| {
            // 注册全局快捷键；被其它软件占用时静默忽略，不影响启动
            let shortcut = Shortcut::new(Some(Modifiers::CONTROL | Modifiers::SHIFT), Code::KeyO);
            let _ = app.global_shortcut().register(shortcut);

            let show_item = MenuItem::with_id(app, "show", "打开 OpsPilot  (Ctrl+Shift+O)", true, None::<&str>)?;
            let quit_item = MenuItem::with_id(app, "quit", "退出", true, None::<&str>)?;
            let menu = Menu::with_items(app, &[&show_item, &quit_item])?;

            let mut tray = TrayIconBuilder::new()
                .menu(&menu)
                .tooltip("OpsPilot")
                .on_menu_event(|app, event| match event.id.as_ref() {
                    "show" => {
                        show_main_window(app);
                    }
                    "quit" => {
                        app.exit(0);
                    }
                    _ => {}
                })
                .on_tray_icon_event(|tray, event| {
                    if let TrayIconEvent::Click {
                        button: MouseButton::Left,
                        button_state: MouseButtonState::Up,
                        ..
                    } = event
                    {
                        show_main_window(tray.app_handle());
                    }
                });
            if let Some(icon) = app.default_window_icon() {
                tray = tray.icon(icon.clone());
            }
            tray.build(app)?;
            // 启动即显示并聚焦主窗口：否则 WebView 未获焦点时，
            // 自动化工具（UIA/合成输入）的点击与打字会落空、界面无反馈
            show_main_window(app.handle());
            Ok(())
        })
        .on_window_event(|window, event| {
            if let WindowEvent::CloseRequested { api, .. } = event {
                // 关闭窗口时最小化至系统托盘，保持后台告警连接
                let _ = window.hide();
                api.prevent_close();
            }
        })
        .run(tauri::generate_context!())
        .expect("OpsPilot 桌面客户端启动失败");
}