# 宿主机整站备份与恢复

个人归档恢复只为当前用户新增副本；整站恢复覆盖整个部署。管理员网页现在同时提供 GitHub 隔离演练和宿主机实际恢复，两者是独立入口。默认未启用宿主机执行器，页面会显示配置说明。

个人 ZIP 归档对清单内每个原文件执行完整读取，SHA-256 与写入 ZIP 的字节同时计算。原文件缺失、无法读取、对象存储异常、资源限制或打包中断会使导出失败，操作记录为 failed；全部文件和清单写入成功才记 completed。S3 导出直接读取原对象。恢复预览继续识别旧归档中的缺失原文件，并显示缺失数量。

导出期间替换或删除原件时，清单哈希取自实际归档的字节。已打开且仍可读取的原件可以完成归档，读取前已被删除或读取过程中报错则导出失败。替换后的原件若被本次导出读取，其内容与哈希一并进入归档。

个人归档 HTTP 下载先完成临时 ZIP 再传输，预览与导入将压缩包及解压条目暂存于 JVM 临时目录，原文恢复按单文件读取。每个 Gateway 进程共享两项并发额度，覆盖下载传输、预览和导入；达到上限返回 429 与 Retry-After，调用方稍后重试。每项按 50 MiB 压缩包加 200 MiB 解压上限预留 250 MiB 磁盘预算，空间不足返回 507。资源在成功、异常与客户端断连后关闭清理。多进程分别计算额度，宿主机容量规划需包含各进程及 Servlet multipart 临时存储。Servlet 文件上限 50 MiB、请求上限 52 MiB，超限返回 413；业务原文上传仍按既有文件校验限制执行。

## 配置

执行器必须运行在 Docker 宿主机，拥有该项目目录和 Docker Compose 权限，不能放在恢复时会停止的网关容器中。使用 Python 3.10+，安装 `cryptography`、`python-dotenv`（也可使用项目锁文件）。在项目 `.env` 设置：

```dotenv
RECOVERY_WORKER_URL=http://host.docker.internal:8091
RECOVERY_WORKER_TOKEN=<独立随机密钥，至少32字符>
ADMIN_API_TOKEN=<另一独立随机密钥，至少32字符>
MODEL_CONFIG_ENCRYPTION_KEY=<稳定的独立随机密钥，至少32字符>
BACKUP_ENCRYPTION_KEY=<备份加密密钥>
BACKUP_SIGNING_KEY=<独立备份签名密钥>
BACKUP_KEY_VERSION=v1
BACKUP_REQUIRE_PROTECTION=true
```

不要使用示例占位符。`backup_restore.py` 自动读取项目 `.env`；保留这些秘密的独立安全副本。个人模型配置在 MySQL 中以 AES-GCM 加密并绑定用户 ID 与密钥版本。生产环境强制独立 MODEL_CONFIG_ENCRYPTION_KEY，仅开发环境允许空密钥回退 JWT_SECRET。轮换时保留所需旧版本密钥并完成受控迁移；备份恢复前会核验密钥版本覆盖。

Linux 给网关添加 `extra_hosts: ["host.docker.internal:host-gateway"]`（CI 覆盖文件已有）。Docker Desktop 支持该主机名。使用防火墙限制执行器只供 Docker 私有网络访问，勿将 8091 暴露到公网。

```bash
python scripts/recovery_worker.py --host 0.0.0.0 --port 8091 \
  --compose-file docker-compose.yml --compose-file docker-compose.selfhost.yml
```

默认监听 127.0.0.1；上例显式允许容器访问。生产环境请用宿主机服务管理器运行并设置自动启动，保留任务目录、日志和备份。更新配置后重建网关。用户账号必须为 active admin，同时输入管理员凭证，才能操作整站备份；宿主机另行验证独立恢复令牌。

## 操作与失败处理

1. 在“备份与恢复 → 管理员整站灾备”创建备份，输入 `BACKUP SITE`。备份期间停止相关服务，完成后启动。
2. 选择备份并验证清单、哈希、备份格式及 Flyway 兼容性，查看覆盖和保留范围。
3. 核对 SHA-256 后输入 `RESTORE SITE`。服务会停止；页面暂时断开属预期，恢复后重新登录并刷新任务历史。
4. 恢复前先创建并验证检查点；应用失败时回滚。回滚失败则保持服务停止，操作员检查 `backups/jobs/*.log` 和 `.report` 后处理，不能直接重开流量。
5. 验证登录、原文、向量检索、问答与引用后再恢复对外流量。任务成功表示恢复脚本通过，不等于任意业务数据都已人工验收。

覆盖范围包含 MySQL、Redis、文件、头像、Qdrant、对象存储本地卷及 Agent 数据；`.env`、部署配置、加密密钥与备份归档保留。使用远端对象存储或异地 KMS 的生产恢复仍须遵循其专门部署流程，见 [灾备说明](cloud-recovery.md)。保留期清理不由网页自动执行。

执行器同一时刻只接受一个操作；只接受固定动作和备份目录内的普通归档，拒绝外部路径、符号链接、任意命令和预览后变更的摘要。服务重启后未完成任务标为 interrupted，不自动重放危险操作。

## 备份归档留存

`python scripts/maintain_backups.py` 默认只读预览，使用与整站备份、恢复及宿主维护相同的锁。只处理指定目录顶层 `mneme-YYYYMMDD-HHMMSS.tar.gz` 普通单链接文件；检查点、任务目录和未知文件保留，拒绝受管文件的符号链接、硬链接和目录联接。

```bash
python scripts/maintain_backups.py --directory backups --keep 3 --days 30 \
  --protect mneme-20261106-120000.tar.gz \
  --compose-file docker-compose.yml --compose-file docker-compose.selfhost.yml
# 核对预览后，使用相同参数追加 --apply；protect 替换为实际匹配当前发布的回退归档名。
```

`--protect` 至少指定一份已有回退归档，可重复；`--keep` 至少为 2，默认保留最新 3 份。只有归档清单创建时间和文件修改时间均超过 `--days`、且不属于最新 N 份或保护列表的归档才是候选。复制到本机的旧备份按其新修改时间继续保留。规则不会补建缺失备份，应先完成整站备份和对应恢复演练。

删除前验证所有受管归档的清单和哈希，并实际解密所有保留归档、验证明文哈希、Flyway 兼容性和部署模型密钥版本覆盖；密钥不可用、归档损坏或兼容性检查失败时不开始删除。不落盘展开明文备份。执行前重新检查完整盘点、目录身份和归档摘要，删除每个候选前再次验证。执行时禁止其他进程或其他检出目录修改这些备份；共享锁仅协调当前检出中的工具。

I/O 失败返回固定错误及非零退出码，已经删除的过期候选不会自动重建；修复权限或存储后重新预览并执行，保留归档始终受保护，重复执行不重复回收。输出仅含数量和字节数。此工具不删除恢复检查点，不替代远端存储生命周期、旧未知临时残片、会话回执或 WAL 维护；不会由网页自动执行。

## 离线文档与对象留存

`python scripts/maintain_retention.py` 默认只读，输出候选版本、任务、对象、缓存与字节数。工具使用指定 Gateway 容器的实际镜像、数据库配置、网络与文件挂载，不启动应用、迁移或调度器。必须先部署包含 `com.mneme.maintenance.RetentionMain` 的新镜像。

策略 JSON（`--policy` 指定）默认保留最新 10 版；仅同时超出最新数量且超过 30 天的版本可回收。当前文档原件、未移除任务 payload 的 `file_path/file_paths` 和 `pinned_locations` 引用始终保留；最高版本号保留以保证后续上传编号递增。仅回收超过 30 天、非文档当前解析任务的 completed/cancelled 任务，失败任务保留供重试。无引用原件有 24 小时宽限；缓存默认 24 小时或 1 GiB 容量阈值。数量、天数和小时须为正整数，缓存字节可为零。

```json
{"versions":10,"version_days":30,"task_days":30,"orphan_hours":24,"cache_hours":24,"cache_bytes":1073741824,"pinned_locations":[]}
```

完整备份包含原件副本时，无需为其钉住在线对象。仅保存引用的外部归档必须把仍需恢复的位置放入 `pinned_locations`；工具不会猜测外部依赖。未知文件名和链接不作为清理候选，损坏/中断清单会阻止执行。全量盘点需要与当前对象数相应的内存和时间，大库先在隔离副本评估。

本地执行流程（先预览并核对空间；备份还会暂存一份未压缩数据）：

```powershell
python scripts/maintain_retention.py --container mneme-java-gateway-1
python scripts/backup_restore.py --compose-file docker-compose.yml --compose-file docker-compose.selfhost.yml backup --output-dir backups --keep-stopped
# 将下方路径替换为上一条实际输出的归档；若有引用型备份，同时传 --policy 实际策略文件。
python scripts/maintain_retention.py --container mneme-java-gateway-1 --recovery-archive backups/mneme-YYYYMMDD-HHMMSS.tar.gz --apply
```

`--keep-stopped` 在成功和失败时都保持应用写入者停止，备份失败必须先查明原因。执行前工具重新核验归档格式/哈希/迁移版本、当前 SQL 和所有托管原件；有其他 Gateway、Agent 或共享目录写入者、备份过期/缺原件时拒绝删除。禁止在此期间手工写库。每次执行重新生成计划；执行改变 SQL 后再次执行必须重新备份，旧归档不能授权删除。SQL 元数据事务先提交，再删除对象；文件删除失败时留下可重新盘点的孤儿，不报告成功。

结束后按原部署配置先恢复 Redis/Qdrant/对象存储，再 Agent、最后 Gateway，核验健康、旧版预览及新上传；使用已有容器可依次 `docker start`，避免用不匹配的 Compose 配置重建。若需要回退，走上文完整恢复流程，保留本次匹配备份，不能只回滚 SQL。

S3 执行使用原件恢复包。先停止全部 Gateway、Agent 副本及共享对象存储写入者，再依次执行下列命令。`--capture-recovery` 从实际部署下载全部受管原件，同时保存当前 SQL、Flyway 和模型密钥版本元数据，复用既有加密、签名及密钥版本策略。归档需要额外的原件暂存空间。普通本地完整备份继续使用上面的入口。

```powershell
python scripts/maintain_retention.py --container mneme-java-gateway-1 --capture-recovery backups/retention-originals.tar.gz
python scripts/maintain_retention.py --container mneme-java-gateway-1 --recovery-archive backups/retention-originals.tar.gz --apply
# 如需从该包补回缺失原件，保持写入者停止。
python scripts/maintain_retention.py --container mneme-java-gateway-1 --restore-objects backups/retention-originals.tar.gz
```

原件恢复包标记为 `retention-originals`，适用于本地和 S3。执行清理时实际解密并核验全部原件的 SHA-256、当前 SQL 和部署目标身份，重验完整盘点。远端删除前核对 ETag、大小及时间，删除后独立读取确认。SQL 提交后对象删除失败会留下可盘点孤儿，重新备份后可重跑清理。

`--restore-objects` 采用缺失补齐。先验证全部归档内容和所有已有对象，已有对象必须与归档 SHA-256 一致，再补回缺失对象并逐个读回验证。中断后可重跑。包中的 SQL 用于清理前覆盖核验，需要恢复匹配的业务元数据时按整站恢复流程处理配套快照。整站恢复入口会识别此类包并提示使用原件恢复入口。维持原部署的 endpoint、bucket 与存储根路径，完成后核验原文、引用和新上传。

对象、备份、上传临时文件与 SQLite 分别使用本文对应维护入口，共享宿主维护锁。会话历史、计数和反思投递容量及后台过期规则见 [记忆可靠性](MEMORY_RELIABILITY.md#session-history-delivery)。OCR 使用内存管道，旧残片按下一节的审核清单处理。

## 上传临时文件回收

`python scripts/maintain_uploads.py` 默认只读计划，报告候选文件数、字节数、近期保留数和未知项数，不输出文件名或正文。默认保留 24 小时，可用正整数 `--hours` 调整。必须先部署包含 `app.storage.upload_maintenance` 的 Agent 镜像；工具从实际容器读取镜像、挂载与 `UPLOAD_DIR`，要求目录在可写持久挂载中。

```powershell
python scripts/maintain_uploads.py --container mneme-python-agent-1
# 停止全部 Gateway、Agent 副本及其他共享目录写入者，再执行：
python scripts/maintain_uploads.py --container mneme-python-agent-1 --hours 24 --apply
# 按原部署顺序恢复 Agent、Gateway，并核验健康、现有原文与新上传。
```

工具只扫描 `UPLOAD_DIR/.mneme-staging` 的直接子文件，回收严格匹配受管名称、超过保留期的普通文件；保留近期文件、未知文件和子目录，不递归。链接、硬链接、Windows junction、盘点后变更或目录错误会使执行失败。执行前验证全部候选，再逐文件重验；部分文件删除后遇到故障则报告失败，可重新计划并重跑。执行使用宿主维护锁、实际镜像和挂载，并拒绝运行中的同项目写入者或共享目录容器；禁止维护期间手工启动服务或写入目录。

该目录专供可丢弃的异步上传副本，不能放原件或引用型备份。此工具不删除业务版本和持久任务原件，无须用整站备份证明这些临时副本的可丢弃性；业务原件留存仍遵循上一节的备份门禁。保留期本身需要结合停写和归属审核使用。

旧上传/OCR 残片采用审核清单。先根据旧部署、任务记录和文件摘要确认归属，逐项记录相对路径与 SHA-256，无法确认的文件继续保留。将实际旧目录以可写持久卷挂载到待维护 Agent，使用 `--legacy-root` 指定容器中的目录。恢复目录须预先创建，独立于源目录并有足够空间。

```json
[{"path":"old-ocr/page-1.png","sha256":"<实际64位小写SHA-256>"}]
```

```powershell
python scripts/maintain_uploads.py --container mneme-python-agent-1 --legacy-root /data/legacy-temp --legacy-manifest reviewed-legacy.json --recovery-dir backups/legacy-originals
# 停止全部 Gateway、Agent 与共享挂载写入者，核对计划后追加 --apply。
python scripts/maintain_uploads.py --container mneme-python-agent-1 --legacy-root /data/legacy-temp --legacy-manifest reviewed-legacy.json --recovery-dir backups/legacy-originals --apply
```

工具验证整份清单，保留近期文件。执行时先复制全部候选到摘要命名的恢复文件，fsync 后逐个重验源文件与副本，再移除源文件。清单外文件继续保留，链接、硬链接、路径越界和内容变化会拒绝执行。部分失败后可重跑，已经移除的源文件必须有正确恢复副本。恢复时按清单路径从对应摘要副本复制回原目录，并核对 SHA-256。恢复副本应按运维备份策略加密保存及到期审核。

## SQLite 与 WAL 维护

`python scripts/maintain_sqlite.py --container mneme-python-agent-1` 读取实际 Agent 后端、镜像及挂载并输出计划。保留匹配的已验证恢复组，停止全部 Gateway、Agent 及共享目录写入者后追加 `--apply`。工具持有与备份、恢复及其他维护相同的宿主锁。SQLite 辅助后端维护 generations、memory_versions、traces、privacy 和 lexical，MySQL 辅助后端维护本地 lexical。

worker 在数据库关闭业务写入后运行 `quick_check`、逻辑内容指纹核对、`wal_checkpoint(TRUNCATE)`、FTS optimize/完整性检查及 VACUUM，结束后重读逻辑内容。WAL 由 SQLite 正规检查点处理。忙读者、缺失库、链接或部分失败返回失败，修复原因后可重跑。测试覆盖真实崩溃 WAL、忙读者、FTS、部分失败和共享锁；完成后按原依赖顺序重启并核验业务。

## 整站恢复验收

仅在可丢弃、使用独立卷/目录的测试栈运行：

```bash
python scripts/verify_site_recovery.py --confirm-disposable-stack \
  --compose-file docker-compose.yml --compose-file docker-compose.selfhost.yml
```

需要网关配置上述 URL 与令牌；测试会创建账号、入库、备份、删除测试账号，再恢复整站。报告位于 `backups/worker-acceptance/acceptance.json`。本机已在独立 `mneme-review-recovery` 栈验证权限、摘要拒绝、跨存储删除、恢复后登录/原文/向量/带引用问答及回滚检查点。不要对正在使用的数据库运行这一破坏性验收脚本。
