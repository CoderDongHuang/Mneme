# 升级、验收与回退

本页适用于当前 Beta 自部署版本。数据库版本以目标提交中 `java-gateway/src/main/resources/db/migration` 的 Flyway 文件与实际迁移历史为准，不以旧文档中的版本数量判断升级完成。

本次升级前固定 `MODEL_CONFIG_ENCRYPTION_KEY` 并保存到安全的部署密钥中。旧回答没有保存的引用不会补造。管理员网页整站恢复需按 [宿主机执行器](HOST_RECOVERY.md) 配置独立凭证、网络与进程守护；不能将容器内启动脚本当作可停止自身容器的执行器。

## 升级

1. 记录当前 Git 提交、容器镜像、配置版本，暂停写入并使用 `scripts/backup_restore.py` 备份 MySQL、Redis、Qdrant 和原文件；另外安全保存备份密钥。按 [备份与恢复](cloud-recovery.md) 完成可恢复性检查。
2. 阅读目标版本 Release Notes，检查 `.env.example` 中新增配置。先在隔离环境用备份副本演练升级和恢复。
3. 执行 `docker compose -f docker-compose.yml -f docker-compose.selfhost.yml up -d --build`。检查 Flyway 迁移成功、Java 和 Python 健康状态以及后台任务无持续失败。
4. 执行 `python scripts/check_runtime_mounts.py -f docker-compose.yml -f docker-compose.selfhost.yml`，其他覆盖文件按实际部署顺序追加 `-f`。门禁将有效 Compose 的挂载类型、宿主路径/卷名、目标和读写模式与运行容器的实际 Mounts 比对；非零退出必须先修复，不能继续业务验收。不要仅检查 HostConfig.Binds，它可以为 null 而结构化 Mounts 有效。
5. 验证注册、登录、退出、上传和重解析、引用回答、记忆确认、密码重置、账号删除与备份恢复。破坏性演练使用隔离的 CI 栈，不能针对用户的主数据运行。

2026-11-04 本地回归曾发现手工重建 Gateway/Agent 漏保留结构化挂载。已停写核对漏挂期间的数据，确认无新增业务记录，将 12 条经 MySQL 已删账号/完成任务核实的 tombstone 合回原 generation 库（保留原字段及最大 revision），恢复原 /data、Agent /app/data、只读测试目录及两个网络。门禁恢复前失败、恢复后通过，并检查健康及部署源码哈希。修复依据是原容器实际 Mounts；禁止用新空目录覆盖原数据，发现新旧数据冲突时必须先逐项对账。该门禁只覆盖挂载，不代替完整升级预检、备份和回退演练。

## 回退

账号汇总核验使用 V34 的 `account_deletion_task.cleanup_report`。升级前停止所有旧删除 worker，完成迁移后同时部署新版 Gateway 与 Agent，并检查管理员 Saga 清单。该迁移只新增列，但旧 worker 不理解最终 18 项核验与完成事务，不能因数据库结构兼容就让它接管新版未完成任务。回退时暂停这些任务，保留 SQL 文件清单与核验回执；用户快照已丢失的历史任务不能推定头像为零。

先停止写入并保留日志。仅在确认旧应用与已迁移数据库兼容时回退镜像；不要自动逆转 Flyway 迁移或清空任务表。若迁移不兼容，在隔离环境验证备份后恢复整个一致性数据集和对应版本密钥，再切回旧版本。V14 会使旧的无会话 ID JWT 失效，升级后用户需重新登录。

验收命令见 [测试说明](testing.md)，本地部署命令见 [自部署指南](SELF_HOSTING.md)。

## Embedding 与恢复保护

升级后非空的旧向量集合如没有 profile 元数据，或模型/维度变化，会拒绝新增和检索；列表、导出、删除仍可用。不要手工补写 profile 伪装兼容。先备份、停止服务，按 [Embedding 迁移](EMBEDDING_MIGRATION.md) dry-run，再显式重建并核对报告；恢复使用匹配模型与快照。

`backup_restore.py restore ARCHIVE --yes` 先验证解密、空间、schema 上限及新归档记录的实际 MySQL Flyway 历史（迁移名称/版本/CRC32），再持久保存 `pre-restore-*.tar.gz`。导入/目录替换失败会恢复旧 SQL 和存储目录；回滚失败保持应用服务停止。通过 `--report` 指定状态报告位置，恢复包包含敏感数据，需按备份策略保护及清理。强杀/断电不具备自动原子恢复保证，启动前检查报告并手动恢复 recovery_archive。旧归档缺少 schema 元数据时只能在匹配版本隔离演练，格式版本校验不能代替数据库兼容性校验。

<a id="release-acceptance-20261203"></a>

## 2026-12-03 发布验收矩阵

发布基线为 main `bda3f64`。生产 HTTPS 演练使用 `157a6c9` 对应的三个版本化镜像，基础 Compose、生产覆盖与独立验收端口/数据目录共同运行。后续邮件配置与发布补修的组合验证由发布 PR 最终 HEAD 九项 CI 执行，合并门禁要求九项全部成功。完整主项与发布收口均剩余 0。

| 验收面 | 结果与可复核入口 |
| --- | --- |
| 镜像与迁移 | 三个版本化生产镜像构建通过，`verify_immutable_images.py --production` 通过；实际数据库 Flyway 名称、版本和 CRC32 随备份及恢复校验。 |
| 挂载与生产入口 | Gateway/Agent 实际 Mounts 与有效 Compose 一致；实际 Caddy 本地 CA 受信任，HTTPS 与生产安全 Cookie 开启。 |
| 身份与邮件 | 注册、登录、会话撤销及权限隔离由完整栈回归覆盖；真实 QQ SMTP 587 强制 STARTTLS，独立终端邮箱收到验证和重置邮件，旧密码拒绝、新密码成功、验证码一次性使用及 QA 跨存储删除通过。证据见 [#171](https://github.com/CoderDongHuang/Mneme/pull/171)。 |
| 文档与回答 | 完整栈覆盖上传取消、多格式/OCR、解析取消重试、重解析 generation、索引修复、引用原文、SSE 完成/停止/断流、历史读回及后台记忆。 |
| 数据隔离与恢复 | 完整栈覆盖配额、日志隐私围栏、个人归档、管理员宿主机鉴权与实际整站恢复、跨存储删除故障/限流/重启及持久清零报告。 |
| 电脑页面与键盘 | 96 组电脑页面矩阵覆盖 1024/1440px、中英文及明暗主题；键盘/无障碍回归及六条 Edge + Windows Narrator 人工流程已验收，人工结论依据 2026-12-03 用户确认。证据见 [#170](https://github.com/CoderDongHuang/Mneme/pull/170)。 |
| 匹配备份与回退 | 隔离生产栈完成加密、签名、一致性备份，删除账号后实际恢复 MySQL、Redis、Qdrant、原文件与 Python 状态，恢复后登录、文档和带引用 RAG 通过。报告 RPO 104.632 秒、RTO 43.125 秒。 |
| 月度实际灾备 | `f9a5727` 的隔离灾备工作流全部成功，恢复后业务核验通过，报告 RPO 52.749 秒、RTO 20.673 秒。证据见 [运行 47054529285](https://github.com/CoderDongHuang/Mneme/actions/runs/47054529285)。 |
| 运维与密钥 | 同次月度运行通过指标趋势门禁、Alertmanager 告警/恢复通知、接收故障检测、静默与抑制；旧备份密钥恢复、新密钥归档及退役旧密钥拒绝均通过。 |
| 异地复制接口协议 | 同次月度运行通过复制、远端读回、取回和全部摘要核验、信封加密及隔离解密。使用工作流现有本地适配器，报告 `data_mode=controlled-synthetic`、`cloud_verified=false`；真实云部署采用 [云恢复指南](cloud-recovery.md) 的配置与验收条件。 |
| 本地组合回归与最终门禁 | 前端 1002 项、常规桌面浏览器 45 项、真实演示与邮件 2 项、脚本 11 项、ESLint/Ruff、构建和体积门禁通过；真实 Redis 有密码与无密码的不存在/存在键均验证为 0/1。发布 PR 留存最终 HEAD 九项 CI 和合并记录。 |

演练修复了月度工作流遗漏 runner 所有的 Redis 数据目录、生产删除核验缺少认证及无密码配置下空认证响应干扰、演示横幅懒加载样式与账户区重叠。恢复/删除演练使用独立项目和数据目录，QA 账号经正式接口清理，完成后移除短期 SMTP 配置、Cookie、验证码及隔离演练数据。
