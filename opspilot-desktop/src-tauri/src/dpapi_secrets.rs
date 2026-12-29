//! 本机加密凭证存储（Windows DPAPI CurrentUser 范围）：
//! - LLM API Key、随机 JWT 密钥与单机版随机管理员口令以 DPAPI 密文保存于 %LOCALAPPDATA%\OpsPilot\secrets.dat
//! - 明文绝不落盘、绝不写日志、绝不回传给前端；仅通过子进程环境变量注入本地 JVM 内存

use serde::{Deserialize, Serialize};
use std::fs;
use std::path::{Path, PathBuf};

pub const DEFAULT_LLM_BASE_URL: &str = "https://api.deepseek.com/v1";
pub const DEFAULT_LLM_MODEL: &str = "deepseek-chat";
const SECRETS_FILE_NAME: &str = "secrets.dat";

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct StoredSecrets {
    pub llm_api_key: Option<String>,
    pub llm_base_url: Option<String>,
    pub llm_model: Option<String>,
    pub jwt_secret: Option<String>,
    pub local_admin_password: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LlmSettingsView {
    pub supported: bool,
    pub configured: bool,
    pub base_url: String,
    pub model: String,
    pub key_hint: String,
    pub secrets_path: String,
}

pub fn secrets_file_path(app_data_root: &Path) -> PathBuf {
    app_data_root.join(SECRETS_FILE_NAME)
}

#[cfg(windows)]
mod platform {
    use std::ffi::c_void;
    use std::ptr::{null, null_mut};
    use std::slice;

    const CRYPTPROTECT_UI_FORBIDDEN: u32 = 0x1;
    const BCRYPT_USE_SYSTEM_PREFERRED_RNG: u32 = 0x0000_0002;

    #[repr(C)]
    struct DataBlob {
        cb_data: u32,
        pb_data: *mut u8,
    }

    #[link(name = "crypt32")]
    extern "system" {
        fn CryptProtectData(
            p_data_in: *const DataBlob,
            sz_data_descr: *const u16,
            p_optional_entropy: *const DataBlob,
            pv_reserved: *mut c_void,
            p_prompt_struct: *mut c_void,
            dw_flags: u32,
            p_data_out: *mut DataBlob,
        ) -> i32;
        fn CryptUnprotectData(
            p_data_in: *const DataBlob,
            ppsz_data_descr: *mut *mut u16,
            p_optional_entropy: *const DataBlob,
            pv_reserved: *mut c_void,
            p_prompt_struct: *mut c_void,
            dw_flags: u32,
            p_data_out: *mut DataBlob,
        ) -> i32;
    }

    #[link(name = "kernel32")]
    extern "system" {
        fn LocalFree(h_mem: *mut c_void) -> *mut c_void;
    }

    #[link(name = "bcrypt")]
    extern "system" {
        fn BCryptGenRandom(
            h_algorithm: *mut c_void,
            pb_buffer: *mut u8,
            cb_buffer: u32,
            dw_flags: u32,
        ) -> i32;
    }

    pub fn is_supported() -> bool {
        true
    }

    pub fn protect(plain: &[u8]) -> Result<Vec<u8>, String> {
        let input = DataBlob {
            cb_data: plain.len() as u32,
            pb_data: plain.as_ptr() as *mut u8,
        };
        let mut output = DataBlob { cb_data: 0, pb_data: null_mut() };
        unsafe {
            let ok = CryptProtectData(
                &input,
                null(),
                null(),
                null_mut(),
                null_mut(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut output,
            );
            if ok == 0 || output.pb_data.is_null() {
                return Err("DPAPI 加密失败".to_string());
            }
            let bytes = slice::from_raw_parts(output.pb_data, output.cb_data as usize).to_vec();
            LocalFree(output.pb_data as *mut c_void);
            Ok(bytes)
        }
    }

    pub fn unprotect(cipher: &[u8]) -> Result<Vec<u8>, String> {
        let input = DataBlob {
            cb_data: cipher.len() as u32,
            pb_data: cipher.as_ptr() as *mut u8,
        };
        let mut output = DataBlob { cb_data: 0, pb_data: null_mut() };
        unsafe {
            let ok = CryptUnprotectData(
                &input,
                null_mut(),
                null(),
                null_mut(),
                null_mut(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut output,
            );
            if ok == 0 || output.pb_data.is_null() {
                return Err("DPAPI 解密失败（可能是其他 Windows 用户写入的文件）".to_string());
            }
            let bytes = slice::from_raw_parts(output.pb_data, output.cb_data as usize).to_vec();
            LocalFree(output.pb_data as *mut c_void);
            Ok(bytes)
        }
    }

    pub fn random_hex(num_bytes: usize) -> Result<String, String> {
        let mut buf = vec![0u8; num_bytes];
        unsafe {
            let status = BCryptGenRandom(null_mut(), buf.as_mut_ptr(), num_bytes as u32, BCRYPT_USE_SYSTEM_PREFERRED_RNG);
            if status != 0 {
                return Err("系统随机数生成失败".to_string());
            }
        }
        Ok(buf.iter().map(|b| format!("{b:02x}")).collect())
    }
}

#[cfg(not(windows))]
mod platform {
    pub fn is_supported() -> bool {
        false
    }

    pub fn protect(_plain: &[u8]) -> Result<Vec<u8>, String> {
        Err("当前系统暂不支持 Windows DPAPI 加密存储".to_string())
    }

    pub fn unprotect(_cipher: &[u8]) -> Result<Vec<u8>, String> {
        Err("当前系统暂不支持 Windows DPAPI 加密存储".to_string())
    }

    pub fn random_hex(_num_bytes: usize) -> Result<String, String> {
        Err("当前系统暂不支持 BCrypt 随机数生成".to_string())
    }
}

pub fn load_secrets(app_data_root: &Path) -> Result<StoredSecrets, String> {
    let path = secrets_file_path(app_data_root);
    if !path.is_file() {
        return Ok(StoredSecrets::default());
    }
    let cipher = fs::read(&path).map_err(|_| "无法读取本地加密配置文件 secrets.dat".to_string())?;
    let plain = platform::unprotect(&cipher)?;
    serde_json::from_slice::<StoredSecrets>(&plain)
        .map_err(|_| "本地加密配置格式异常，请重新保存".to_string())
}

pub fn save_secrets(app_data_root: &Path, secrets: &StoredSecrets) -> Result<(), String> {
    fs::create_dir_all(app_data_root).map_err(|_| "无法创建本地应用数据目录".to_string())?;
    let plain = serde_json::to_vec(secrets).map_err(|_| "凭证序列化失败".to_string())?;
    let cipher = platform::protect(&plain)?;
    let path = secrets_file_path(app_data_root);
    let tmp = app_data_root.join("secrets.dat.tmp");
    fs::write(&tmp, &cipher).map_err(|_| "写入加密配置临时文件失败".to_string())?;
    fs::rename(&tmp, &path).map_err(|_| "保存 secrets.dat 失败".to_string())?;
    Ok(())
}

pub fn ensure_local_secrets(app_data_root: &Path) -> Result<StoredSecrets, String> {
    let mut secrets = load_secrets(app_data_root).unwrap_or_default();
    let mut changed = false;
    let needs_jwt = secrets
        .jwt_secret
        .as_deref()
        .map(|s| s.trim().len() < 32)
        .unwrap_or(true);
    if needs_jwt {
        secrets.jwt_secret = Some(platform::random_hex(32)?);
        changed = true;
    }
    let needs_admin_pass = secrets
        .local_admin_password
        .as_deref()
        .map(|s| s.trim().len() < 32)
        .unwrap_or(true);
    if needs_admin_pass {
        secrets.local_admin_password = Some(platform::random_hex(32)?);
        changed = true;
    }
    if changed {
        save_secrets(app_data_root, &secrets)?;
    }
    Ok(secrets)
}

pub fn build_settings_view(app_data_root: &Path) -> LlmSettingsView {
    let path = secrets_file_path(app_data_root).to_string_lossy().to_string();
    if !platform::is_supported() {
        return LlmSettingsView {
            supported: false,
            configured: false,
            base_url: DEFAULT_LLM_BASE_URL.to_string(),
            model: DEFAULT_LLM_MODEL.to_string(),
            key_hint: "当前系统暂不支持本地 DPAPI 加密".to_string(),
            secrets_path: path,
        };
    }
    let secrets = load_secrets(app_data_root).unwrap_or_default();
    let key = secrets.llm_api_key.as_deref().unwrap_or("").trim();
    let configured = !key.is_empty();
    let key_hint = if configured {
        let len = key.chars().count();
        format!("已使用 Windows DPAPI 加密保存（长度 {len} 位）")
    } else {
        "未配置，排查时将自动用规则兜底".to_string()
    };
    LlmSettingsView {
        supported: true,
        configured,
        base_url: secrets
            .llm_base_url
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| DEFAULT_LLM_BASE_URL.to_string()),
        model: secrets
            .llm_model
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| DEFAULT_LLM_MODEL.to_string()),
        key_hint,
        secrets_path: path,
    }
}

pub fn update_llm_settings(
    app_data_root: &Path,
    new_api_key: Option<String>,
    base_url: Option<String>,
    model: Option<String>,
) -> Result<LlmSettingsView, String> {
    let mut secrets = load_secrets(app_data_root).unwrap_or_default();
    if let Some(k) = new_api_key {
        let trimmed = k.trim();
        if !trimmed.is_empty() {
            secrets.llm_api_key = Some(trimmed.to_string());
        }
    }
    if let Some(url) = base_url {
        let trimmed = url.trim();
        secrets.llm_base_url = if trimmed.is_empty() {
            None
        } else {
            Some(trimmed.to_string())
        };
    }
    if let Some(m) = model {
        let trimmed = m.trim();
        secrets.llm_model = if trimmed.is_empty() {
            None
        } else {
            Some(trimmed.to_string())
        };
    }
    save_secrets(app_data_root, &secrets)?;
    Ok(build_settings_view(app_data_root))
}

pub fn clear_api_key(app_data_root: &Path) -> Result<LlmSettingsView, String> {
    let mut secrets = load_secrets(app_data_root).unwrap_or_default();
    secrets.llm_api_key = None;
    save_secrets(app_data_root, &secrets)?;
    Ok(build_settings_view(app_data_root))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn legacy_secrets_json_without_local_admin_password_deserializes() {
        let raw = r#"{"llmApiKey":"k-demo","llmBaseUrl":"https://api.example.com/v1","llmModel":"m","jwtSecret":"0123456789abcdef0123456789abcdef"}"#;
        let parsed: StoredSecrets = serde_json::from_str(raw).expect("legacy json should parse");
        assert_eq!(parsed.llm_api_key.as_deref(), Some("k-demo"));
        assert!(parsed.local_admin_password.is_none());
    }
}
