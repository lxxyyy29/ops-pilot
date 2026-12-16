# 02: 多源深度下钻探针、4 语言堆栈解析器与只读脱敏沙箱

**What to build:**
交付跨本地与远端项目的通用只读深度取证工具包（SPI `ProjectProbePort` + 基础设施适配器 + 注册进 `ReadOnlyToolkitRegistry`）：支持从本地文件、Docker 容器日志与远端 HTTP 日志接口统一拉取日志，通过可插拔 4 语言堆栈解析器（Java 深度 + Python / Node.js / Go）精准锁定最底层根异常与业务代码 `文件:行号`，再从本地白名单目录或远端 Git 只读浅克隆沙箱中截取脱敏后的前后 25 行源码与相关配置段，并读取 Docker 容器 `ExitCode/OOMKilled` 状态与 Git 近期变更；同步在前端项目页展示容器运行态与结构化根异常预览。

**Blocked by:** 01

**Status:** ready-for-agent

- [ ] 定义并实现 `ProjectProbePort` 6 类只读探针：拓扑依赖归约、Docker 容器运行态与日志、统一多源日志与异常栈提取（本地/容器/远端 HTTP）、源码与配置最小窗口快照（本地路径/远端 Git 浅克隆沙箱）、Git 近期变更摘要、可选 Actuator/指标探查
- [ ] 实现可插拔 `StackTraceParser` SPI 与 4 语言内置解析器：Java（嵌套 `Caused by:` + 业务包首帧 + 过滤 Maven/Spring 噪音）、Python（Traceback 末帧）、Node.js（V8 栈过滤 `node_modules`）、Go（panic/goroutine 栈），兼容 UTF-16/UTF-8/GB18030 编码
- [ ] 严格执行最小精准上下文与安全护栏：源码读取仅返回报错行前后 25 行；硬拒绝 `.env* / *.key / *.pem / id_rsa`；统一正则脱敏所有密钥/密码/Token/认证头为 `***REDACTED***`；Docker 与 Git 命令严格使用参数数组并附带超时与输出上限；远端 HTTP 拉取执行防 SSRF 校验
- [ ] 探针工具注册进 `ReadOnlyToolkitRegistry`，调用自动经过双切面五层洋葱拦截链并写入 `EvidenceLedger`（生成真实 `[EV-x]`）
- [ ] 前端项目视图升级展示组件容器真实状态（`ExitCode / OOMKilled`）及去噪后的多语言根异常块与脱敏上下文预览
- [ ] 新增自动化测试覆盖 4 语言堆栈提取、Maven 噪音过滤、多编码解码、远端 HTTP 日志桩拉取、Git 沙箱路径穿越拦截、`.env` 黑名单与密钥脱敏
