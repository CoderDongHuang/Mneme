# 源码审查整改索引

更新于 2026-12-03。已复核根目录审查清单全部 27 个主项、83 条已勾选子项及 19 个 MN 拆分任务。P1 为 6 项、P2 为 14 项、P3 为 7 项，主项完成 27、未完成 0，发布收口已完成，共剩余 0。P1-01 原验收第 2 项已通过真实 QQ SMTP 和终端邮箱收件闭环，PR #171 最终 HEAD `c059300` 九项 CI 全部成功并合并。MN-017 已随 P3-06 完成，MN-018 已随 P3-01/P2-14/P3-04 完成。当前发布边界见 [项目状态](PROJECT_STATUS.md)。

本轮核对发布基线 main `bda3f64` 的实现与回归入口，并读取 #44—#171 共 128 个 PR 的 GitHub 合并记录及最终 HEAD 检查结果，均为九项成功。P3-05 的 Edge + Windows Narrator 人工验收依据为 2026-12-03 用户确认，PR #170 已于当天 12:48（Asia/Shanghai）合并。下表保留每个主项的闭环入口，具体子项与原验收条件见 [原审查清单](../Mneme-全面源码审查与优化清单-2026-10-30.md)。

发布收口的预检、匹配恢复及完整验收矩阵已完成，证据与协议演练边界见 [发布矩阵](rollout.md#release-acceptance-20261203)。

## 全部主项复核

| 主项 | 已核对的实现与回归入口 | 已合并验收证据 |
| --- | --- | --- |
| P1-01 已完成 | Compose 邮件参数、`PasswordResetDeliveryTest`、本地桌面邮件回归及真实 QQ SMTP 终端收件重置闭环均通过，PR #171 最终 HEAD 九项 CI 成功并合并 | [#44](https://github.com/CoderDongHuang/Mneme/pull/44)、[#62](https://github.com/CoderDongHuang/Mneme/pull/62)、[#171](https://github.com/CoderDongHuang/Mneme/pull/171) |
| P1-02 已完成 | Redis 密码、AOF 与健康检查，`scripts/verify_redis_durability.py` | [#46](https://github.com/CoderDongHuang/Mneme/pull/46) |
| P1-03 已完成 | `ModelConfigKeys`、密钥版本及轮换脚本，`ModelConfigRotationTest` | [#49](https://github.com/CoderDongHuang/Mneme/pull/49) |
| P1-04 已完成 | 记忆元数据日志和异常脱敏，`test_memory_log_privacy.py` | [#47](https://github.com/CoderDongHuang/Mneme/pull/47)、[#85](https://github.com/CoderDongHuang/Mneme/pull/85)、[#94](https://github.com/CoderDongHuang/Mneme/pull/94) |
| P1-05 已完成 | FTS 错误传播、删除清单及最终读回，`DeletionReadbackTest` 和五库停写维护 | [#48](https://github.com/CoderDongHuang/Mneme/pull/48)、[#103](https://github.com/CoderDongHuang/Mneme/pull/103)、[#104](https://github.com/CoderDongHuang/Mneme/pull/104)、[#105](https://github.com/CoderDongHuang/Mneme/pull/105) |
| P1-06 已完成 | 回答与持久后台记忆任务、停止及流关闭，`test_memory_completion.py`、真实记忆任务回归 | [#133](https://github.com/CoderDongHuang/Mneme/pull/133) |
| P2-01 已完成 | V27 owner lease、续约与 fencing，`TaskLeaseConcurrencyTest` 和取消交接回归 | [#58](https://github.com/CoderDongHuang/Mneme/pull/58)、[#82](https://github.com/CoderDongHuang/Mneme/pull/82)、[#84](https://github.com/CoderDongHuang/Mneme/pull/84)、[#124](https://github.com/CoderDongHuang/Mneme/pull/124) |
| P2-02 已完成 | `KnowledgeQuotaService` 用户锁及版本配额，`KnowledgeQuotaConcurrencyTest` | [#52](https://github.com/CoderDongHuang/Mneme/pull/52)、[#128](https://github.com/CoderDongHuang/Mneme/pull/128) |
| P2-03 已完成 | 生产 Compose 不可变镜像和数据挂载，`test_runtime_mounts.py` | [#54](https://github.com/CoderDongHuang/Mneme/pull/54) |
| P2-04 已完成 | 迁移与运行数据库角色配置，`DatabaseRolesTest` | [#59](https://github.com/CoderDongHuang/Mneme/pull/59) |
| P2-05 已完成 | `AuthSessionService` 活动节流和撤销，`AuthSessionActivityTest` | [#51](https://github.com/CoderDongHuang/Mneme/pull/51) |
| P2-06 已完成 | 上传取消、持久回执及批次隔离，`useUploadQueue.test.jsx` 和真实上传取消回归 | [#57](https://github.com/CoderDongHuang/Mneme/pull/57)、[#125](https://github.com/CoderDongHuang/Mneme/pull/125) |
| P2-07 已完成 | `utils/dates.js` 用户语言与时区，`dates.test.js` 和 `timezone.spec.js` | [#56](https://github.com/CoderDongHuang/Mneme/pull/56) |
| P2-08 已完成 | `AppShell` 显式导航分组与权限，`AppShell.test.jsx` | [#53](https://github.com/CoderDongHuang/Mneme/pull/53) |
| P2-09 已完成 | `index_reconciliation.py` 与词法修复，`test_index_reconciliation.py` | [#48](https://github.com/CoderDongHuang/Mneme/pull/48)、[#60](https://github.com/CoderDongHuang/Mneme/pull/60) |
| P2-10 已完成 | `index_publication.py` 和 generation 围栏，`test_index_generations.py`、`IndexGenerationConcurrencyTest` | [#64](https://github.com/CoderDongHuang/Mneme/pull/64) |
| P2-11 已完成 | ASGI 流生命周期指标，`test_http_lifecycle_metrics.py` | [#55](https://github.com/CoderDongHuang/Mneme/pull/55) |
| P2-12 已完成 | 版本/对象/备份/检查点留存、历史与回执容量、旧残片和 SQLite/WAL，`test_retention_host.py`、真实 S3 及维护回归 | [#134](https://github.com/CoderDongHuang/Mneme/pull/134)、[#135](https://github.com/CoderDongHuang/Mneme/pull/135)、[#136](https://github.com/CoderDongHuang/Mneme/pull/136)、[#137](https://github.com/CoderDongHuang/Mneme/pull/137)、[#138](https://github.com/CoderDongHuang/Mneme/pull/138)、[#167](https://github.com/CoderDongHuang/Mneme/pull/167) |
| P2-13 已完成 | `EmailVerificationService` 与重置前邮箱验证，`EmailVerificationTest` | [#62](https://github.com/CoderDongHuang/Mneme/pull/62) |
| P2-14 已完成 | 前端 feature hooks、Java 文件/配额/版本/Saga、Python 全阶段模块，ADR 0001 与现有分项回归 | [#166](https://github.com/CoderDongHuang/Mneme/pull/166) |
| P3-01 已完成 | 样式入口及旧 `redesign.css` 引用清理，前端构建和页面回归 | [#63](https://github.com/CoderDongHuang/Mneme/pull/63) |
| P3-02 已完成 | `utils/dates.js`、`utils/formatters.js` 及对应单测、真实格式器回归 | [#56](https://github.com/CoderDongHuang/Mneme/pull/56)、[#63](https://github.com/CoderDongHuang/Mneme/pull/63) |
| P3-03 已完成 | 全页面读取/草稿/未知回执矩阵、`useIndependentRead` 和对应真实状态回归 | [#159](https://github.com/CoderDongHuang/Mneme/pull/159)、[#164](https://github.com/CoderDongHuang/Mneme/pull/164) |
| P3-04 已完成 | 共享页面组件、`StatusBadge` 及活动主题 token，既有页面与无障碍回归 | [#165](https://github.com/CoderDongHuang/Mneme/pull/165) |
| P3-05 已完成 | `components/ui.jsx` 共享弹窗、六流程焦点与播报、`p3-05-keyboard.spec.js` 和用户人工读屏确认 | [#170](https://github.com/CoderDongHuang/Mneme/pull/170) |
| P3-06 已完成 | `contracts/` 共享 schema、正反例、生成类型和 Gateway 路径门禁，三服务契约测试 | [#99](https://github.com/CoderDongHuang/Mneme/pull/99)、[#110](https://github.com/CoderDongHuang/Mneme/pull/110)、[#158](https://github.com/CoderDongHuang/Mneme/pull/158)、[#160](https://github.com/CoderDongHuang/Mneme/pull/160)、[#163](https://github.com/CoderDongHuang/Mneme/pull/163) |
| P3-07 已完成 | `InfrastructureDiagnosticsService` 配置与真实业务诊断，`InfrastructureDiagnosticsIntegrationTest` | [#98](https://github.com/CoderDongHuang/Mneme/pull/98)、[#107](https://github.com/CoderDongHuang/Mneme/pull/107) |

## 已合并批次

以下 PR 保存对应变更、验证及 CI 历史；删除本地历史日志不代表重新运行测试。

| PR | 内容 |
| --- | --- |
| [#44](https://github.com/CoderDongHuang/Mneme/pull/44) | SMTP 配置 |
| [#46](https://github.com/CoderDongHuang/Mneme/pull/46) | Redis 认证与 AOF |
| [#47](https://github.com/CoderDongHuang/Mneme/pull/47) | 记忆日志隐私 |
| [#48](https://github.com/CoderDongHuang/Mneme/pull/48) | FTS 失败传播 |
| [#49](https://github.com/CoderDongHuang/Mneme/pull/49) | 模型密钥轮换 |
| [#50](https://github.com/CoderDongHuang/Mneme/pull/50) | 上游流关闭 |
| [#51](https://github.com/CoderDongHuang/Mneme/pull/51) | 会话写入节流 |
| [#52](https://github.com/CoderDongHuang/Mneme/pull/52) | 原子配额 |
| [#53](https://github.com/CoderDongHuang/Mneme/pull/53) | 导航数据化 |
| [#54](https://github.com/CoderDongHuang/Mneme/pull/54) | 不可变镜像 |
| [#55](https://github.com/CoderDongHuang/Mneme/pull/55) | 流式指标 |
| [#56](https://github.com/CoderDongHuang/Mneme/pull/56) | 时区与格式 |
| [#57](https://github.com/CoderDongHuang/Mneme/pull/57) | 上传取消 |
| [#58](https://github.com/CoderDongHuang/Mneme/pull/58) | 删除任务租约 |
| [#59](https://github.com/CoderDongHuang/Mneme/pull/59) | 数据库最小权限 |
| [#60](https://github.com/CoderDongHuang/Mneme/pull/60) | 索引修复 |
| [#61](https://github.com/CoderDongHuang/Mneme/pull/61) | 文档与知识库删除核验 |
| [#62](https://github.com/CoderDongHuang/Mneme/pull/62) | 邮箱验证 |
| [#63](https://github.com/CoderDongHuang/Mneme/pull/63) | 样式与格式 |
| [#64](https://github.com/CoderDongHuang/Mneme/pull/64) | 索引 generation |
| [#65](https://github.com/CoderDongHuang/Mneme/pull/65) | 任务状态 |
| [#66](https://github.com/CoderDongHuang/Mneme/pull/66) | 回答原子持久化 |
| [#67](https://github.com/CoderDongHuang/Mneme/pull/67) | 停止与断连 |
| [#68](https://github.com/CoderDongHuang/Mneme/pull/68) | 资料并发隔离 |
| [#69](https://github.com/CoderDongHuang/Mneme/pull/69) | 资料页状态 |
| [#70](https://github.com/CoderDongHuang/Mneme/pull/70) | 引用契约 |
| [#71](https://github.com/CoderDongHuang/Mneme/pull/71) | 会话清理读回 |
| [#72](https://github.com/CoderDongHuang/Mneme/pull/72) | 记忆页状态 |
| [#73](https://github.com/CoderDongHuang/Mneme/pull/73) | 隐私页状态 |
| [#74](https://github.com/CoderDongHuang/Mneme/pull/74) | 复习页状态 |
| [#75](https://github.com/CoderDongHuang/Mneme/pull/75) | 候选 outbox |
| [#76](https://github.com/CoderDongHuang/Mneme/pull/76) | 测验页状态 |
| [#77](https://github.com/CoderDongHuang/Mneme/pull/77) | embedding 超时 |
| [#78](https://github.com/CoderDongHuang/Mneme/pull/78) | 输入快照 |
| [#79](https://github.com/CoderDongHuang/Mneme/pull/79) | 文档核对 |
| [#80](https://github.com/CoderDongHuang/Mneme/pull/80) | 运维页状态 |
| [#81](https://github.com/CoderDongHuang/Mneme/pull/81) | 设置页状态 |
| [#82](https://github.com/CoderDongHuang/Mneme/pull/82) | 反思 owner |
| [#83](https://github.com/CoderDongHuang/Mneme/pull/83) | 反思计数 |
| [#84](https://github.com/CoderDongHuang/Mneme/pull/84) | 反思账号清理 |
| [#85](https://github.com/CoderDongHuang/Mneme/pull/85) | 供应商日志隐私 |
| [#86](https://github.com/CoderDongHuang/Mneme/pull/86) | 反思结果校验 |
| [#87](https://github.com/CoderDongHuang/Mneme/pull/87) | 演练页状态 |
| [#88](https://github.com/CoderDongHuang/Mneme/pull/88) | 整站恢复状态 |
| [#89](https://github.com/CoderDongHuang/Mneme/pull/89) | 个人恢复请求作用域 |
| [#90](https://github.com/CoderDongHuang/Mneme/pull/90) | Trace 围栏 |
| [#91](https://github.com/CoderDongHuang/Mneme/pull/91) | manifest 围栏 |
| [#92](https://github.com/CoderDongHuang/Mneme/pull/92) | 长期记忆围栏 |
| [#93](https://github.com/CoderDongHuang/Mneme/pull/93) | 缓存围栏 |
| [#94](https://github.com/CoderDongHuang/Mneme/pull/94) | Redis 日志隐私 |
| [#95](https://github.com/CoderDongHuang/Mneme/pull/95) | 会话记忆账号围栏 |
| [#96](https://github.com/CoderDongHuang/Mneme/pull/96) | 单会话删除 |
| [#97](https://github.com/CoderDongHuang/Mneme/pull/97) | 持久反思回执 |
| [#98](https://github.com/CoderDongHuang/Mneme/pull/98) | 基础设施业务诊断 |
| [#99](https://github.com/CoderDongHuang/Mneme/pull/99) | 三端共享 SSE 契约；恢复后桌面和手机真实回归均通过 |
| [#100](https://github.com/CoderDongHuang/Mneme/pull/100) | 文档精简、历史材料清理与权威进度整理；9 项 CI 全通过 |
| [#101](https://github.com/CoderDongHuang/Mneme/pull/101) | 长期记忆读取失败安全处理；9 项 CI 全通过 |
| [#102](https://github.com/CoderDongHuang/Mneme/pull/102) | 分析页窗口、读取与反馈状态；9 项 CI 全通过 |
| [#103](https://github.com/CoderDongHuang/Mneme/pull/103) | 账号当前/历史文件与缓存核验、运行挂载门禁；9 项 CI 全通过 |
| [#104](https://github.com/CoderDongHuang/Mneme/pull/104) | 账号 18 项最终核验、限流预算隔离与记忆提交回执；9 项 CI 全通过 |

| [#105](https://github.com/CoderDongHuang/Mneme/pull/105) | SQLite 五库停写维护与限流测试有界清理；当前 HEAD 的 9 项 CI 全通过，P1-05 关闭 |

| [#106](https://github.com/CoderDongHuang/Mneme/pull/106) | 蒸馏结果严格校验；当前 HEAD 的 9 项 CI 全通过，不关闭完整 P1-06 |
| [#107](https://github.com/CoderDongHuang/Mneme/pull/107) | 诊断锁在发送响应前释放及停止测试清理；当前 HEAD 的 9 项 CI 全通过 |
| [#108](https://github.com/CoderDongHuang/Mneme/pull/108) | 文档解析模块边界；当前 HEAD 的 9 项 CI 全通过，不关闭完整 P2-14 |
| [#109](https://github.com/CoderDongHuang/Mneme/pull/109) | 任务中心读取与提交回执边界；当前 HEAD 的 9 项 CI 全通过，不关闭完整 P3-03/P2-14 |

| [#110](https://github.com/CoderDongHuang/Mneme/pull/110) | 普通 Result 共享契约与 null 回执；当前 HEAD 的 9 项 CI 全通过并合并 |
| [#111](https://github.com/CoderDongHuang/Mneme/pull/111) | 知识库独立读取、慢刷新筛选及预览归属保护；最终 HEAD bb58858 的 9 项 CI 全通过并合并 |

## 本地材料保留原则

每项以原审查条件、实现、测试及合并证据联合验收。详细运行证据保存在 PR/CI，本地保留恢复工作所需补丁、源码哈希、必要夹具及唯一完整匹配回退组。批次验收后清理临时日志和重复截图，保护正式数据及用户参考文件。
