# 01: 通用项目档案管理、一键自动发现与依赖拓扑归约

**What to build:**
让用户可以在控制台管理多个接入项目（同时支持本地目录、远端日志 HTTP 接口、远端 Git 仓库、定时巡检开关与白名单自愈 Webhook 配置），支持输入本地目录一键「自动发现」解析 `docker-compose*.yml`、应用配置、日志文件与业务包前缀；系统启动时自动预置 `ragent-local` 档案，并在项目状态视图中通过 `dependsOn` 依赖图自动标出「疑似一级根因节点」与「连带受影响节点」，全链路跑通前后端接口与自动化测试。

**Blocked by:** None (can start immediately)

**Status:** done

- [x] 新增 `ops_target_project` 表（含 `source_mode`、`repo_root`、`git_repo_url`、`topology_json`、`log_sources_json`、`patrol_enabled`、`patrol_interval_sec`、`remediation_webhooks_json`）与 `ops_ticket.target_project_id` / `rca_verdict_json` 可空字段，历史四域靶场与全部既有测试保持全绿
- [x] 提供 `POST /api/projects/discover` 接口：扫描白名单本地目录自动识别服务端口、容器名、`dependsOn` 依赖边、日志源、项目语言与包前缀；目录越出 `allowed-roots` 白名单时 100% 拒绝
- [x] 提供项目档案 CRUD 接口（`GET/POST/PUT/DELETE /api/projects`），保存时校验路径白名单、容器名正则与远端 URL 防 SSRF 规则，并幂等预置 `ragent-local` 默认档案
- [x] 提供 `GET /api/projects/{id}/status` 接口：并发探测拓扑连通性，按 `dependsOn` 有向图返回 `rootCauseCandidates`（一级根因候选）与 `cascadingNodes`（连带受影响节点）
- [x] 前端左侧菜单升级为「项目接入与诊断」，支持多项目切换、新建/编辑弹窗（含「一键自动发现」及远端日志/Git/定时巡检/自愈 Webhook 配置项），并在拓扑卡片上明确高亮「一级根因」与「连带受影响」徽章
- [x] 新增自动化测试覆盖目录自动发现、路径白名单越权拦截、SSRF URL 校验与依赖拓扑根因归约逻辑
