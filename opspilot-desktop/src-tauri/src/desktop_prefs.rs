//! 桌面端偏好与开机自启管理（Windows 原生 HKCU Run 注册表，零新增外部 crate）

#[cfg(windows)]
use std::path::Path;

#[cfg(windows)]
const RUN_SUBKEY: &str = r"Software\Microsoft\Windows\CurrentVersion\Run";
#[cfg(windows)]
const RUN_VALUE_NAME: &str = "OpsPilot";

pub fn format_run_command(exe_path: &str) -> String {
    let clean = if let Some(rest) = exe_path.strip_prefix(r"\\?\UNC\") {
        format!(r"\\{rest}")
    } else if let Some(rest) = exe_path.strip_prefix(r"\\?\") {
        rest.to_string()
    } else {
        exe_path.to_string()
    };
    format!("\"{clean}\"")
}

#[cfg(windows)]
fn to_wide_null(s: &str) -> Vec<u16> {
    s.encode_utf16().chain(std::iter::once(0)).collect()
}

#[cfg(windows)]
mod win_reg {
    use super::*;

    const HKEY_CURRENT_USER: isize = 0x8000_0001u32 as i32 as isize;
    const KEY_READ: u32 = 0x20019;
    const KEY_SET_VALUE: u32 = 0x0002;
    const REG_SZ: u32 = 1;
    const ERROR_SUCCESS: i32 = 0;
    const ERROR_FILE_NOT_FOUND: i32 = 2;

    #[link(name = "advapi32")]
    extern "system" {
        fn RegOpenKeyExW(
            hkey: isize,
            lp_sub_key: *const u16,
            ul_options: u32,
            sam_desired: u32,
            phk_result: *mut isize,
        ) -> i32;
        fn RegCreateKeyExW(
            hkey: isize,
            lp_sub_key: *const u16,
            reserved: u32,
            lp_class: *mut u16,
            dw_options: u32,
            sam_desired: u32,
            lp_security_attributes: *const core::ffi::c_void,
            phk_result: *mut isize,
            lpdw_disposition: *mut u32,
        ) -> i32;
        fn RegQueryValueExW(
            hkey: isize,
            lp_value_name: *const u16,
            lp_reserved: *mut u32,
            lp_type: *mut u32,
            lp_data: *mut u8,
            lpcb_data: *mut u32,
        ) -> i32;
        fn RegSetValueExW(
            hkey: isize,
            lp_value_name: *const u16,
            reserved: u32,
            dw_type: u32,
            lp_data: *const u8,
            cb_data: u32,
        ) -> i32;
        fn RegDeleteValueW(hkey: isize, lp_value_name: *const u16) -> i32;
        fn RegCloseKey(hkey: isize) -> i32;
    }

    pub fn query_enabled() -> bool {
        let subkey = to_wide_null(RUN_SUBKEY);
        let value = to_wide_null(RUN_VALUE_NAME);
        let mut hkey: isize = 0;
        let rc = unsafe { RegOpenKeyExW(HKEY_CURRENT_USER, subkey.as_ptr(), 0, KEY_READ, &mut hkey) };
        if rc != ERROR_SUCCESS {
            return false;
        }
        let mut val_type: u32 = 0;
        let mut buf_len: u32 = 0;
        let qrc = unsafe {
            RegQueryValueExW(
                hkey,
                value.as_ptr(),
                std::ptr::null_mut(),
                &mut val_type,
                std::ptr::null_mut(),
                &mut buf_len,
            )
        };
        unsafe { RegCloseKey(hkey) };
        qrc == ERROR_SUCCESS && val_type == REG_SZ && buf_len > 2
    }

    pub fn set_enabled(enabled: bool, exe_path: &Path) -> Result<bool, String> {
        let subkey = to_wide_null(RUN_SUBKEY);
        let value = to_wide_null(RUN_VALUE_NAME);
        let mut hkey: isize = 0;
        let mut disp: u32 = 0;
        let rc = unsafe {
            RegCreateKeyExW(
                HKEY_CURRENT_USER,
                subkey.as_ptr(),
                0,
                std::ptr::null_mut(),
                0,
                KEY_SET_VALUE | KEY_READ,
                std::ptr::null(),
                &mut hkey,
                &mut disp,
            )
        };
        if rc != ERROR_SUCCESS {
            return Err(format!("打开启动项注册表失败（错误码 {rc}）"));
        }
        let res = if enabled {
            let raw = exe_path.to_string_lossy();
            let cmd = format_run_command(&raw);
            let wide = to_wide_null(&cmd);
            let byte_len = u32::try_from(wide.len() * 2).map_err(|_| "路径过长".to_string())?;
            let src = unsafe {
                RegSetValueExW(
                    hkey,
                    value.as_ptr(),
                    0,
                    REG_SZ,
                    wide.as_ptr() as *const u8,
                    byte_len,
                )
            };
            if src == ERROR_SUCCESS {
                Ok(true)
            } else {
                Err(format!("写入开机自启项失败（错误码 {src}）"))
            }
        } else {
            let drc = unsafe { RegDeleteValueW(hkey, value.as_ptr()) };
            if drc == ERROR_SUCCESS || drc == ERROR_FILE_NOT_FOUND {
                Ok(false)
            } else {
                Err(format!("删除开机自启项失败（错误码 {drc}）"))
            }
        };
        unsafe { RegCloseKey(hkey) };
        res
    }
}

#[cfg(windows)]
pub fn confirm_quit_dialog() -> bool {
    const MB_YESNO: u32 = 0x0000_0004;
    const MB_ICONWARNING: u32 = 0x0000_0030;
    const MB_DEFBUTTON2: u32 = 0x0000_0100;
    const MB_SETFOREGROUND: u32 = 0x0001_0000;
    const MB_TOPMOST: u32 = 0x0004_0000;
    const IDYES: i32 = 6;

    #[link(name = "user32")]
    extern "system" {
        fn MessageBoxW(hwnd: isize, text: *const u16, caption: *const u16, utype: u32) -> i32;
    }

    let text = to_wide_null(
        "彻底退出后将停止监控你的服务，期间发生故障不会再收到提醒。\n\n如果只是想收起窗口，请点「否」让 OpsPilot 在托盘继续盯梢。\n确定要彻底退出吗？",
    );
    let caption = to_wide_null("OpsPilot · 确认退出");
    let ret = unsafe {
        MessageBoxW(
            0,
            text.as_ptr(),
            caption.as_ptr(),
            MB_YESNO | MB_ICONWARNING | MB_DEFBUTTON2 | MB_SETFOREGROUND | MB_TOPMOST,
        )
    };
    ret == IDYES
}

#[cfg(not(windows))]
pub fn confirm_quit_dialog() -> bool {
    true
}

#[tauri::command]
pub fn get_autostart_enabled() -> bool {
    #[cfg(windows)]
    {
        return win_reg::query_enabled();
    }
    #[cfg(not(windows))]
    {
        false
    }
}

#[tauri::command]
pub fn set_autostart_enabled(enabled: bool) -> Result<bool, String> {
    #[cfg(windows)]
    {
        let exe = std::env::current_exe().map_err(|_| "无法获取当前程序路径".to_string())?;
        return win_reg::set_enabled(enabled, &exe);
    }
    #[cfg(not(windows))]
    {
        let _ = enabled;
        Err("当前系统暂不支持开机自启设置".to_string())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn format_run_command_strips_verbatim_and_quotes_path() {
        assert_eq!(
            format_run_command(r"\\?\C:\Users\demo\AppData\Local\OpsPilot\opspilot-desktop.exe"),
            r#""C:\Users\demo\AppData\Local\OpsPilot\opspilot-desktop.exe""#
        );
        assert_eq!(
            format_run_command(r"C:\Program Files\OpsPilot\opspilot-desktop.exe"),
            r#""C:\Program Files\OpsPilot\opspilot-desktop.exe""#
        );
        assert_eq!(
            format_run_command(r"\\?\UNC\server\share\OpsPilot\opspilot-desktop.exe"),
            r#""\\server\share\OpsPilot\opspilot-desktop.exe""#
        );
    }
}
