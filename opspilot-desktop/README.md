# OpsPilot Desktop（Tauri 2.0）

直接复用 `../opspilot-web/dist` 构建产物，内置系统托盘、单实例保护、关闭最小化到托盘与原生通知权限。

## Windows 本地打包步骤

1. 确保已安装 Rust（`rustup`）、Visual Studio Build Tools（C++ 桌面开发）与 Node 18+。
2. 确认 `src-tauri/icons/` 下的图标齐全：仓库已内置 `32x32.png`、`128x128.png`、`128x128@2x.png`、`icon.ico`（Windows 打包必需）。
   如需替换品牌图标或补全 macOS `.icns`，可运行：
   ```powershell
   cd opspilot-desktop
   npm install
   npx tauri icon ../opspilot-web/public/pwa-512x512.png
   ```
   注意：macOS 打包需要额外生成 `src-tauri/icons/icon.icns` 并加入 `tauri.conf.json` 的 `bundle.icon` 列表。
3. 开发预览 / 正式打包：
   ```powershell
   npm run dev
   npm run build
   ```
   打包产物位于 `src-tauri/target/release/bundle/`（通常十余 MB）。
4. 桌面端默认后端地址为 `http://127.0.0.1:8080`（未手动配置时自动使用）；也可在右上角 ⚙️「后端连接设置」填入云端 HTTPS 地址，或直接使用免登录「演示模式」。
5. 连接本地/远端后端时，请确保后端 `OPSPILOT_CORS_ALLOWED_ORIGINS` 已包含桌面端 WebView 来源：`http://tauri.localhost`（Windows）与 `tauri://localhost`（macOS / Linux）。仓库默认配置与 `.env.example` 已包含这两个来源。