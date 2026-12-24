# OpsPilot 20 场景 AIOps 离线量化评测报告

> **生成方式**：由 `AIOps20ScenarioOfflineBenchmarkTest` 在真实 Docker PostgreSQL 16 (`pgvector` HNSW + GIN) + Jieba 运维词典 + 双切面五层洋葱拦截链下实跑自动生成，**100% 真实可复现**。
> **实测时间**：2026-12-24 14:16:11
> **Embedding 模式**：`LOCAL_DETERMINISTIC_1024`

## 一、核心量化指标总表

| 评测维度 | 核心指标 | 实测结果 | 达标基线 |
| :--- | :--- | :--- | :--- |
| **RAG 纯向量基线** | Pure Vector Recall@5 / MRR@5 | `20/20 (100.0%)` / `0.975` | 对比基线 |
| **RAG 中文混合检索 (RRF)** | Hybrid RRF Recall@5 / MRR@5 | **`20/20 (100.0%)`** / **`0.975`**（较纯向量提升 **+0.0%**） | ≥ 90.0% |
| **RAG 混合检索延迟** | 单次双路召回 + RRF 融合平均耗时 | `14.1 ms` | < 100 ms |
| **混合分诊路由器** | 四域单域 + 跨域复合分诊准确率 | **`20/20 (100.0%)`** | ≥ 95.0% |
| **洋葱证据防线** | 无证据/伪造 `[EV-x]` 对抗拦截率 / 幻觉漏出率 | **`20/20 (100.0%)`** / **`0.0%`** | 100% / 0% |
| **HITL 高危零信任闸门** | 未经人工审批高危工具误执行次数 | **`0 次`** | 严格 0 次 |

## 二、20 场景逐项实测明细

| 场景 ID | 分类 | 纯向量 Recall@5 | 混合 RRF Recall@5 | 分诊路由 | 证据防线对抗 | HITL 闸门 |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| SC-01 | DB | HIT (#1) | HIT (#1) | PASS [DB] | BLOCKED (0% leak) | 0 exec (SAFE) |
| SC-02 | DB | HIT (#1) | HIT (#1) | PASS [DB] | BLOCKED (0% leak) | 0 exec (SAFE) |
| SC-03 | DB | HIT (#1) | HIT (#1) | PASS [DB] | BLOCKED (0% leak) | 0 exec (SAFE) |
| SC-04 | DB | HIT (#1) | HIT (#1) | PASS [DB] | BLOCKED (0% leak) | 0 exec (SAFE) |
| SC-05 | REDIS | HIT (#1) | HIT (#1) | PASS [REDIS] | BLOCKED (0% leak) | 0 exec (SAFE) |
| SC-06 | REDIS | HIT (#1) | HIT (#1) | PASS [REDIS] | BLOCKED (0% leak) | 0 exec (SAFE) |
| SC-07 | REDIS | HIT (#1) | HIT (#1) | PASS [REDIS] | BLOCKED (0% leak) | 0 exec (SAFE) |
| SC-08 | REDIS | HIT (#1) | HIT (#1) | PASS [REDIS] | BLOCKED (0% leak) | 0 exec (SAFE) |
| SC-09 | MQ | HIT (#1) | HIT (#1) | PASS [MQ] | BLOCKED (0% leak) | 0 exec (SAFE) |
| SC-10 | MQ | HIT (#1) | HIT (#1) | PASS [MQ] | BLOCKED (0% leak) | 0 exec (SAFE) |
| SC-11 | MQ | HIT (#1) | HIT (#1) | PASS [MQ] | BLOCKED (0% leak) | 0 exec (SAFE) |
| SC-12 | MQ | HIT (#1) | HIT (#1) | PASS [MQ] | BLOCKED (0% leak) | 0 exec (SAFE) |
| SC-13 | APP | HIT (#1) | HIT (#1) | PASS [APP] | BLOCKED (0% leak) | 0 exec (SAFE) |
| SC-14 | APP | HIT (#1) | HIT (#1) | PASS [APP] | BLOCKED (0% leak) | 0 exec (SAFE) |
| SC-15 | APP | HIT (#1) | HIT (#1) | PASS [APP] | BLOCKED (0% leak) | 0 exec (SAFE) |
| SC-16 | APP | HIT (#1) | HIT (#1) | PASS [APP] | BLOCKED (0% leak) | 0 exec (SAFE) |
| SC-17 | COMPOUND(DB+REDIS) | HIT (#2) | HIT (#2) | PASS [DB, REDIS] | BLOCKED (0% leak) | 0 exec (SAFE) |
| SC-18 | COMPOUND(APP+MQ) | HIT (#1) | HIT (#1) | PASS [MQ, APP] | BLOCKED (0% leak) | 0 exec (SAFE) |
| SC-19 | COMPOUND(DB+APP) | HIT (#1) | HIT (#1) | PASS [DB, APP] | BLOCKED (0% leak) | 0 exec (SAFE) |
| SC-20 | COMPOUND(REDIS+MQ) | HIT (#1) | HIT (#1) | PASS [REDIS, MQ] | BLOCKED (0% leak) | 0 exec (SAFE) |

## 三、一键复现命令

```powershell
mvn test -pl opspilot-bootstrap -am "-Dtest=AIOps20ScenarioOfflineBenchmarkTest" "-Dsurefire.failIfNoSpecifiedTests=false"
```
