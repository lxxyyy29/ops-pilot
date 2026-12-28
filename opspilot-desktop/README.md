# OpsPilot Desktop（Tauri 2.0）

直接复用 `../opspilot-web/dist` 构建产物，内置系统托盘、单实例保护、关闭最小化到托盘、原生通知、窗口状态记忆（位置 / 尺寸 / 最大化）、系统默认浏览器打开外链与全局快捷键。

## 功能与快捷键（v1.1.0）

- `Ctrl + Shift + O`：全局呼出 / 隐藏主窗口（被其它软件占用时静默忽略）。
- `Ctrl / ⌘ + K`：应用内打开命令面板，搜索页面、工单或操作（刷新 / 导出报告 / 通知开关 / 检查更新等）。
- `Alt + 1~4`：快速切换「智能排障台 / 故障模拟实验室 / 系统安全防护 / 我的项目监控与接入中心」。
- 接入中心（v1.1.0）：「项目监控与拓扑」｜「通用信号接入（5 格式示例复制与历史信号回填）」｜「AI 凭证与审计（签发可撤销只读 API Key、查看审计与复制 MCP 配置）」。
- 原生系统通知：直连模式下 HITL 待确认、根因报告、排障完成与新工单进入队列时提醒，可在「后端连接设置 → 系统通知」开关。
- 导出报告：排障台头部「导出报告」把当前工单的 RCA 结论、时间线与 HITL 记录导出为 Markdown。
- 检查更新 / 软件内更新（Tauri Updater）：桌面端启动时自动检查 GitHub Releases 的 `latest.json` 更新清单；发现新版弹出更新提醒（新旧版本号 + Release notes 三行摘要），点「立即更新」在软件内下载、校验 minisign 签名、安装并自动重启；点「稍后再说」本次运行不再弹窗，下次启动重新提醒。注：首个集成 Tauri Updater 的版本需手动安装一次，之后即可直接软件内更新。
- 关闭窗口时隐藏到系统托盘继续接收告警；托盘左键恢复窗口，右键菜单可退出。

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
4. 桌面端未手动配置地址时自动探测 `http://127.0.0.1:18088`（演示栈）→ `8080`（本机直跑后端）→ `80`（标准栈），命中哪个用哪个；Docker 部署的后端容器不映射 8080，填 8080 连不上。也可在右上角 ⚙️「后端连接设置」填入云端 HTTPS 地址（见 `docs/云端部署.md`），或直接使用免登录「演示模式」。点「直连后端」连不上时会打开连接设置并说明原因，不会无反应。
5. 连接本地/远端后端时，请确保后端 `OPSPILOT_CORS_ALLOWED_ORIGINS` 已包含桌面端 WebView 来源：`http://tauri.localhost`（Windows）与 `tauri://localhost`（macOS / Linux）。仓库默认配置与 `.env.example` 已包含这两个来源。