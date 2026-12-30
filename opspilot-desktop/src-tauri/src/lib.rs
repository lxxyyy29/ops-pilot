mod desktop_prefs;
mod dpapi_secrets;
mod local_backend;
mod standalone_jvm;
mod windows_job;

use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};
use tauri::{
    menu::{Menu, MenuItem},
    tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent},
    AppHandle, Manager, WindowEvent,
};
use tauri_plugin_global_shortcut::{Code, GlobalShortcutExt, Modifiers, Shortcut, ShortcutState};
use tauri_plugin_notification::NotificationExt;

static QUIT_DIALOG_OPEN: AtomicBool = AtomicBool::new(false);
static LAST_TRAY_HINT_SECS: AtomicU64 = AtomicU64::new(0);

#[tauri::command]
fn quit_app(app: AppHandle) {
    standalone_jvm::log_desktop_event("event=quit_settings confirmed=true");
    standalone_jvm::stop_sidecar_jvm();
    app.exit(0);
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
        // 官方签名校验自动更新（配合 tauri-plugin-process 在安装完成后自动重启）
        .plugin(tauri_plugin_updater::Builder::new().build())
        .plugin(tauri_plugin_process::init())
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
        .invoke_handler(tauri::generate_handler![
            local_backend::get_local_backend_config,
            local_backend::pick_local_backend_dir,
            local_backend::reset_local_backend_dir,
            local_backend::start_local_backend,
            standalone_jvm::get_standalone_status,
            standalone_jvm::get_standalone_session,
            standalone_jvm::start_standalone_backend,
            standalone_jvm::stop_standalone_backend,
            standalone_jvm::restart_standalone_backend,
            standalone_jvm::get_llm_settings,
            standalone_jvm::save_llm_settings,
            standalone_jvm::clear_llm_api_key,
            standalone_jvm::set_notify_enabled,
            desktop_prefs::get_autostart_enabled,
            desktop_prefs::set_autostart_enabled,
            quit_app,
        ])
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
                        if QUIT_DIALOG_OPEN
                            .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
                            .is_ok()
                        {
                            let app_handle = app.clone();
                            std::thread::spawn(move || {
                                let confirmed = desktop_prefs::confirm_quit_dialog();
                                QUIT_DIALOG_OPEN.store(false, Ordering::SeqCst);
                                if confirmed {
                                    standalone_jvm::log_desktop_event("event=quit_prompt result=yes");
                                    standalone_jvm::stop_sidecar_jvm();
                                    app_handle.exit(0);
                                } else {
                                    standalone_jvm::log_desktop_event("event=quit_prompt result=no");
                                }
                            });
                        }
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
                // 关闭窗口时最小化至系统托盘，保持后台告警连接并气泡提醒仍在盯梢
                let _ = window.hide();
                api.prevent_close();
                let now_secs = SystemTime::now()
                    .duration_since(UNIX_EPOCH)
                    .map(|d| d.as_secs())
                    .unwrap_or(0);
                let prev = LAST_TRAY_HINT_SECS.load(Ordering::SeqCst);
                if now_secs.saturating_sub(prev) >= 10 {
                    LAST_TRAY_HINT_SECS.store(now_secs, Ordering::SeqCst);
                    if standalone_jvm::is_notify_enabled() {
                        let res = window
                            .app_handle()
                            .notification()
                            .builder()
                            .title("OpsPilot 仍在后台盯梢")
                            .body("窗口已收起到右下角托盘，服务异常会继续提醒你。右键托盘「退出」将停止监控。")
                            .show();
                        match res {
                            Ok(()) => standalone_jvm::log_desktop_event("event=tray_hide notify=ok"),
                            Err(err) => standalone_jvm::log_desktop_event(&format!("event=tray_hide notify=err({err})")),
                        }
                    } else {
                        standalone_jvm::log_desktop_event("event=tray_hide notify=muted");
                    }
                }
            }
        })
        .build(tauri::generate_context!())
        .expect("OpsPilot 桌面客户端启动失败")
        .run(|_app, event| {
            if matches!(event, tauri::RunEvent::ExitRequested { .. } | tauri::RunEvent::Exit) {
                standalone_jvm::stop_sidecar_jvm();
            }
        });
}