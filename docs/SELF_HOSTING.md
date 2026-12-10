# Docker 自部署指南

本文面向从 GitHub 克隆 Mneme 后，在个人电脑运行完整系统的用户。无需购买服务器、域名、HTTPS 证书或 SMTP 服务。

仅想试用且没有模型账号时，先按 [隔离离线演示](DEMO.md) 启动；正式功能仍需供应商配置。设置页可独立测试和保存每位用户的对话模型与密钥；Embedding、OCR 和独立后台反思使用部署方配置。已有资料切换 Embedding 前必须阅读 [索引迁移](EMBEDDING_MIGRATION.md)。数据库升级以源码迁移文件及实际 Flyway 历史为准，不要只按历史发布说明的迁移数量判断升级完成；逐项核验源码迁移与 Flyway 历史，当前改动和限制见 [源码审查修复记录](CODE_REVIEW_REMEDIATION_20261031.md)。

升级前停止全部写入者，保留同一时间点的 MySQL、Qdrant、Agent data、文件/对象存储以及镜像和配置。尤其核对 [数据库角色](DATABASE_ROLES.md)、[任务租约](TASK_LEASES.md)、[索引解析代](INDEX_GENERATIONS.md)、[回答原子保存](CHAT_ANSWER_TERMINALS.md)和[候选记忆任务](MEMORY_RELIABILITY.md#pending-memory-outbox)各自的配套升级限制；不可混跑不认识这些机制的旧写入者。失败回退恢复整套匹配数据和镜像，不能删 Flyway 记录或只回退二进制。

请为 `MODEL_CONFIG_ENCRYPTION_KEY` 设置独立、稳定、至少 32 字符的随机密钥，通过密钥管理器单独保管，不放入备份包。生产模式缺失或复用 JWT 密钥时拒绝启动；仅非生产保留 JWT 回退。已有部署升级前必须将原模型加密密钥（曾回退时为原 JWT_SECRET）加入 `MODEL_CONFIG_PREVIOUS_KEYS` 的 `legacy-v1` 项，按 [模型密钥轮换](MODEL_KEY_ROTATION.md) 验证迁移，不能直接丢弃旧密钥。整站网页恢复需要另行启用 [宿主机执行器](HOST_RECOVERY.md)，个人 ZIP 恢复不需要执行器。

## 1. 运行组件

一次 Compose 启动会运行：

| 服务 | 作用 | 宿主机端口 |
|---|---|---:|
| frontend | React 静态站点与反向代理 | 3000 |
| java-gateway | 认证、会话、资料和流式网关 | 8080 |
| python-agent | Agent、RAG 与记忆 | 8001（仅本机） |
| mysql | 业务数据 | 3306（仅本机） |
| redis | 缓存和短期状态 | 6379（仅本机） |
| qdrant | 向量数据 | 不发布端口，仅 Python Agent 可通过内部网络访问 |
| mailpit | 本地密码重置邮箱 | 8025（仅本机） |

正常使用只需访问 <http://localhost:3000>。该地址仅在运行 Docker Compose 的这台电脑上有效，不是公网链接；公网访问需要按生产部署指南配置域名、HTTPS 和服务器。

时间存储统一使用 UTC，显示使用个人资料保存的语言和时区。自定义数据库/JVM 时区的已有部署升级前，请先阅读 [时间存储与显示](frontend.md#timezones)，核对历史时间来源，避免直接猜测并改写数据。

## 2. 配置与获取方式

复制配置模板：

```bash
cp .env.example .env
```

### 2.1 必须配置

```dotenv
DEEPSEEK_API_KEY=...
DASHSCOPE_API_KEY=...
MYSQL_ROOT_PASSWORD=...
MYSQL_GATEWAY_PASSWORD=...
MYSQL_AGENT_PASSWORD=...
MYSQL_MIGRATION_PASSWORD=...
JWT_SECRET=...
INTERNAL_SERVICE_TOKEN=...
INTERNAL_SERVICE_TOKEN_PREVIOUS=
```

`MYSQL_ROOT_PASSWORD` 仅供数据库管理和备份使用；另外三个密码分别供 Gateway DML、Python DML 和 Flyway 迁移使用，建议互不相同。首次安装和已有卷升级都会先运行一次 `mysql-users` 配置专用账号，再启动应用；已有部署请先阅读 [数据库角色与升级](DATABASE_ROLES.md)。本机直接运行程序时需分别设置 `SPRING_DATASOURCE_PASSWORD`、`MYSQL_PASSWORD`、`SPRING_FLYWAY_PASSWORD` 为相应角色密码。`JWT_SECRET` 和 `INTERNAL_SERVICE_TOKEN` 至少 32 字节且互不相同。`.env` 已被 Git 忽略，不要将真实密钥提交到仓库、Issue 或日志。

默认使用本地文件存储。接入 S3/MinIO 时配置 `STORAGE_BACKEND=s3`、`OBJECT_STORAGE_ENDPOINT`、`OBJECT_STORAGE_ACCESS_KEY`、`OBJECT_STORAGE_SECRET_KEY` 和 `OBJECT_STORAGE_BUCKET`。用户对象按租户前缀隔离，`TENANT_STORAGE_QUOTA_MB` 与 `TENANT_KNOWLEDGE_BASE_QUOTA` 控制配额。

配额按用户统一结算。跨知识库的上传、替换和归档导入共用数据库用户行锁，分配入口采用 READ COMMITTED 事务，并从用户资料库开始读取用量，避免不同账号的空范围间隙锁死锁。用量查询对资料库、文档和版本全部执行锁定当前读，已有外层 REPEATABLE READ 快照也能核对最新已提交用量。存储用量包含所有保留的文档历史版本及待删除版本；恢复现有版本不重复计费，删除完成后释放容量。知识库数量包含待删除知识库，批量导入也受数量限制。当前不自动淘汰历史版本，历史留存维护按独立策略处理，不能仅靠切换当前版本释放存储。

多实例部署可设置 `NOTIFICATION_REDIS_ENABLED=true`，任务通知会通过 Redis Pub/Sub 低延迟广播，同时保留数据库事件轮询作为断线补偿。单机源码开发默认关闭该开关，避免 Redis 未启动时产生无意义连接。

生产 Compose 默认启动 ClamAV，Gateway 等待扫描健康并强制启用内容扫描及 fail-closed。直接运行 Gateway 时，`MNEME_PRODUCTION=true` 同样要求下面两项配置，否则启动失败。

```dotenv
MALWARE_SCAN_ENABLED=true
MALWARE_SCAN_FAIL_CLOSED=true
CLAMAV_HOST=clamav
CLAMAV_PORT=3310
```

基础与 selfhost Compose 可通过 `security` profile 启动 ClamAV，命令为 `docker compose -f docker-compose.yml -f docker-compose.selfhost.yml --profile security up -d --build`。生产覆盖文件将其加入默认服务。扫描异常、超时、签名未就绪、临时空间不足及不完整响应均返回 503，发现恶意标记返回 400。每个 Gateway 同时扫描两项，超额返回 429 和 `Retry-After`。

生产扫描实例使用两条工作线程、四项队列、30 MiB 流/单文件、200 MiB 解压扫描上限及 5 秒扫描时间。超过扫描上限会触发拒绝。临时目录挂载 512 MiB tmpfs，容器限制 2 GiB 内存和两个 CPU，关闭并行签名重载以控制内存峰值，重载期间请求可按 503 重试。每进程扫描并发与扫描容器资源独立计算，多 Gateway 共用一个扫描器时还受其队列约束。官方签名保存在 `clamav-signatures` 卷并由镜像 freshclam 更新，首次下载的健康宽限为 20 分钟，公网启动应核对签名更新时间、ClamAV PONG 与实际上传拒绝回执。

本轮真实引擎验收使用本机隔离环境的 Debian ClamAV 1.4.6 和官方 daily/main/bytecode 签名，覆盖 EICAR 与上传故障。实际公网目标的镜像、网络、签名新鲜度和资源余量需在该部署读回核验。

在线轮换内部服务令牌时调用管理员轮换接口，并把新值持久化到部署密钥；滚动重启期间可将旧值暂存为 `INTERNAL_SERVICE_TOKEN_PREVIOUS`，全部实例切换后清空。

#### DeepSeek API Key

1. 打开 [DeepSeek 开放平台](https://platform.deepseek.com/) 并登录。
2. 在 API Keys 页面创建密钥。
3. 充值或确认账户有可用额度。
4. 填入 `DEEPSEEK_API_KEY`。

该 Key 用于意图识别、回答生成、记忆蒸馏和反思。

#### DashScope API Key

1. 打开 [阿里云百炼控制台](https://bailian.console.aliyun.com/)。
2. 开通模型服务并创建 API Key。
3. 确认 `text-embedding-v3` 可用。
4. 填入 `DASHSCOPE_API_KEY`。

该 Key 默认用于 Embedding，也用于 DeepSeek 失败后的 Qwen 备用模型。开启多模态后还会用于 Qwen-VL。

#### RAG 评测裁判模型

运行 `evaluate_rag.py --llm-sample-size N` 时，DeepSeek 主模型生成回答，独立的 DashScope Qwen 模型审查引用并评分。默认 `JUDGE_MODEL=qwen-plus`，`JUDGE_BASE_URL=https://dashscope.aliyuncs.com/compatible-mode/v1`。`JUDGE_API_KEY` 可单独填写，也可留空复用 `DASHSCOPE_API_KEY`。有真实模型样本时，如果缺少 DeepSeek 主模型或裁判 Key，评测会在入库和模型调用前失败。确定性向量模式只改变 Embedding，不会模拟真实 LLM 评分。

#### 本地安全密钥

PowerShell 生成 32 字节随机十六进制字符串：

```powershell
$bytes = New-Object byte[] 32
[Security.Cryptography.RandomNumberGenerator]::Fill($bytes)
[Convert]::ToHexString($bytes).ToLower()
```

分别执行两次，填入 `JWT_SECRET` 和 `INTERNAL_SERVICE_TOKEN`。数据库密码自行设置一个至少 16 位的随机密码。

### 2.2 文档解析配置

```dotenv
OCR_ENABLED=true
OCR_LANGUAGES=chi_sim+eng
PDF_MIN_TEXT_CHARS=80
MULTIMODAL_ENABLED=false
MULTIMODAL_MODEL=qwen3-vl-plus
MULTIMODAL_MAX_IMAGES=8
```

- Docker 镜像已经内置 Tesseract、简体中文和英文语言包，不需要额外安装 OCR。
- 文本少于 `PDF_MIN_TEXT_CHARS` 的页面自动执行 OCR。
- 多模态默认关闭。只有文档包含重要图表、流程图、图片或公式时才建议开启。
- `MULTIMODAL_MAX_IMAGES` 控制单个文档最多调用的图片数量，防止额度失控。

### 2.3 本地邮件

不需要申请 SMTP。Compose 内置 Mailpit，Java 自动向 `mailpit:1025` 发信。用户点击忘记密码后，到 <http://localhost:8025> 查看验证码。

## 3. 启动与初始化

```bash
docker compose -f docker-compose.yml -f docker-compose.selfhost.yml up -d --build
```

首次构建需要下载镜像和依赖。服务启动后：

1. 打开 <http://localhost:3000>。
2. 注册并登录。
3. 创建资料库。
4. 上传受支持的文档并等待状态变为“可检索”。
5. 回到对话页，选择资料库后提问。

## 4. 验证服务

```bash
docker compose -f docker-compose.yml -f docker-compose.selfhost.yml ps
docker compose -f docker-compose.yml -f docker-compose.selfhost.yml logs -f java-gateway python-agent
```

关键地址：

- 前端：<http://localhost:3000>
- Java 健康检查：<http://localhost:8080/api/v1/health>
- Python OpenAPI：<http://localhost:8001/docs>
- 本地邮件：<http://localhost:8025>

## 5. 文档格式与 OCR

当前支持 PDF、DOCX、PPTX、XLSX/XLSM、CSV、Markdown、TXT 和 HTML。原生文本 PDF 可直接解析，表格会单独提取。

扫描型 PDF 会逐页执行 Tesseract 中文/英文 OCR。原生 PDF 使用 PyMuPDF 按版面块排序，并过滤重复页眉页脚；pdfplumber 单独提取表格。

图表、公式、图片和流程图可通过 Qwen-VL 补充解析。设置 `MULTIMODAL_ENABLED=true` 后重新创建 Python 容器：

```bash
docker compose -f docker-compose.yml -f docker-compose.selfhost.yml up -d --force-recreate python-agent
```

多模态结果属于模型解释，重要数字、公式和合同条款仍应通过引用原文人工核验。

## 6. 数据与升级

发行版从构建镜像加载 Python 代码，不挂载源码。只修改宿主源码或重启容器不会升级；拉取修复后必须执行下方 `up -d --build`。本地开发可额外加入 `-f docker-compose.dev.yml`，启用源码挂载和自动 reload，该覆盖文件不得用于生产。

持久化目录：

```text
data/mysql
data/redis
data/qdrant
data/files
data/avatars
python-agent/data
```

升级前先执行备份脚本，再拉取代码并重建：

```bash
git pull
docker compose -f docker-compose.yml -f docker-compose.selfhost.yml up -d --build
```

数据库结构由 Flyway 自动迁移。跨大版本升级前应阅读 Release Notes 并保留可恢复备份。

SQLite 磁盘空间维护按 [删除核验：SQLite 停写维护](DELETION_VERIFICATION.md#sqlite-停写维护) 执行。先核验匹配恢复组并停止全部 Gateway/Agent 副本，再运行 `python scripts/maintain_sqlite.py --apply`；脚本从实际容器发现路径，执行独占锁、完整性、逻辑数据不变及 WAL 归零检查，最后由运维恢复服务并验收。不要在线直接删除 WAL 文件。MySQL 辅助后端只维护词法 SQLite，其他留存治理另行处理。

## 7. 常见问题

### 页面可以打开，但接口连接失败

检查 `java-gateway` 是否运行，并查看其日志。前端容器通过 Caddy 将 `/api/*` 转发给 Java。

### 文档一直处于解析中或解析失败

同时查看 Java 和 Python 日志；确认文件格式受支持、文件未损坏、模型 Key 有效，并确认 Qdrant 可用。

### 回答没有引用资料

确认文档状态为“可检索”、对话页选中了对应资料库，并尝试使用文档中的具体关键词提问。资料问答缺少支持证据或引用核验不通过时会明确提示证据不足；请补充资料或调整问题，不应将通用知识当作有文档依据的答案。

### 模型调用失败

检查 API Key、账户余额和网络访问。DeepSeek 不可用时，仅在 DashScope Key 有效且备用模型开启的情况下切换到 Qwen。

### 忘记密码没有收到邮件

打开 <http://localhost:8025> 查看 Mailpit。若没有邮件，执行：

```bash
docker compose -f docker-compose.yml -f docker-compose.selfhost.yml logs java-gateway mailpit
```

Mailpit 只在本机保存邮件，不会投递到真实邮箱。

## 8. 本地验收

```bash
# OCR 语言包
docker compose -f docker-compose.yml -f docker-compose.selfhost.yml exec python-agent tesseract --list-langs

# 离线 RAG 指标，不消耗模型额度
docker compose -f docker-compose.yml -f docker-compose.selfhost.yml exec -e MNEME_OFFLINE_EMBEDDINGS=true python-agent python scripts/evaluate_rag.py

# 真实模型全链路，会发送 test-fixtures/rag-fixture.txt 并消耗少量额度
cd frontend
MNEME_REAL_E2E=true MNEME_E2E_BASE_URL=http://127.0.0.1:3000 npm run test:e2e:real
```

Windows PowerShell 的真实 E2E：

```powershell
$env:MNEME_REAL_E2E='true'
$env:MNEME_E2E_BASE_URL='http://127.0.0.1:3000'
npm run test:e2e:real
```

## 9. 停止与清理

```bash
# 停止，保留数据
docker compose -f docker-compose.yml -f docker-compose.selfhost.yml down

# 查看磁盘使用
docker system df
```

删除 `data/` 会永久删除本地业务与向量数据，请先备份。
