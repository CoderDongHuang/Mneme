# 接口契约

浏览器通过前端同源反向代理访问 `/api/v1`；直接调试网关可使用 `http://localhost:8080/api/v1`。认证接口设置 `mneme_session` HttpOnly Cookie，浏览器请求携带 Cookie；非浏览器客户端也可使用：

```http
Authorization: Bearer <jwt>
```

Java 普通响应采用 `{ "code": 200, "message": "success", "data": ... }`。

<a id="result-json-contract"></a>

## 普通 JSON 回执契约

`contracts/gateway-result.schema.json` 是普通 Result 外壳的共享来源；Java 实际序列化与浏览器使用同一组正反例核验，Python 生成 `frontend/src/api/generated/gateway-result.d.ts`，CI 以 `--check` 拒绝生成物漂移。成功码为 200，业务错误码为 400–599 的整数；`data` 必须存在，允许 null、false、0、空字符串及空数组，并原样解包。`message` 可省略或为字符串/null，允许增加不破坏现有字段的元数据。

<a id="gateway-route-contract"></a>

`python-agent/tests/test_gateway_route_contract.py` 从 Java 控制器的 `@RequestMapping` 与 HTTP 方法注解读取 Gateway 路由，再核对 `frontend/src/api/client.js` 的普通请求、流式请求、下载和通知入口。它覆盖路径存在性和 GET/POST/PUT/PATCH/DELETE 方法一致性，避免前端调用已删除、改名或方法不匹配的业务路由。业务响应字段、请求体、状态码和枚举仍由各自 DTO、Pydantic model 与专项契约测试维护，不能由路径和方法门禁代替。

HTTP 成功不代表回执有效。非法 JSON、缺失字段、错误字段类型及非 Result 外壳均显示“服务返回的数据格式异常，请刷新核实后再操作”，不回显原始响应正文、不宣称保存成功、不自动重发写入。服务器可能已提交；刷新读取真实数据后再决定后续操作。HTTP 401 或有效 Result 的 401 仍触发登录失效处理；非字符串错误详情不直接作为界面文案。流式握手的错误响应也遵守字符串消息保护。

仅 `/health`、`/health/config`、`/health/providers/check` 保留现有裸对象协议，按完整路径限定例外，拒绝 null、数组及伪 Result；文件/归档下载和 SSE 分别使用自己的契约。这一外壳校验不替代各业务 `data` 的字段、枚举与状态校验，完整 P3-06 仍未关闭。

`frontend/e2e/rest-result-real.spec.js` 在 localhost 桌面和手机创建隔离账号，真实读取/提交资料后明确破坏 HTTP 200 回执，检查错误显示、一次写入、重新读取真实结果及恢复后成功保存；另核对设置页与健康裸对象。账号通过正式删除流程清理，含注册超时后的定向核实；安全截图验收后清除。无数据库迁移或新依赖，运行镜像保留原环境、挂载、网络与端口，沿用唯一匹配回退组。

## 认证

- `POST /auth/register`：`{ "username", "password" }`
- `POST /auth/login`：`{ "username", "password" }`
- `POST /auth/logout`：撤销当前服务端会话并清除 Cookie。
- `POST /auth/password-reset/request`：按用户名和绑定邮箱请求 15 分钟有效的验证码。
- `POST /auth/password-reset/confirm`：凭验证码设置新密码并撤销旧会话。

通过 HttpOnly Cookie 建立会话，响应体只返回 `userId` 和 `username`；JWT 不返回给 JavaScript。

## 会话

`contracts/chat-session.schema.json` 集中定义会话对象/列表、历史消息与异步删除受理回执。Java 的 HTTP 序列化测试和浏览器共享 `chat-session.cases.json` 的 31 个正反例；现有 REST 生成器输出 `frontend/src/api/generated/chat-session.d.ts`，Python 契约门禁以 `--check` 检查漂移。会话列表读取复用该 schema，并保留重复 ID 拒绝规则；非法所有者字段类型或删除状态进入已有读取失败与重试流程。

会话兼容旧记录缺省或为 null 的标题、日期和所有者字段，存在的 ID 必须为浏览器安全范围内的正整数。历史消息保留 `sourcesJson` 字符串载荷和旧记录的可空字段，引用 JSON 的解析仍由原历史读取逻辑处理。归档导入允许旧消息状态字符串，契约据此保留兼容性；当前处理状态包括 processing/completed/failed/stopped。删除回执固定 `accepted=true`、非空 `task_id` 与任务状态枚举，重放可返回原任务的 completed/failed 等状态。

- `POST /sessions`：创建会话。
- `GET /sessions`：按更新时间倒序查询。
- `GET /sessions/{id}/messages`：读取消息。
- `DELETE /sessions/{id}`：隔离归属会话并持久化清理任务，返回 `{accepted: true, task_id, status}`，不代表清理已完成。相同请求返回同一任务回执；在任务中心查看 `session_delete` 终态并重试失败。Agent 缓存核验和 SQL 消息、待确认记忆清理全部通过后任务才为 `completed`，详见 [单会话删除](DELETION_PROTOCOLS.md#single-session-deletion-fence)。

## 对话

- `POST /chat`：同步 JSON 回答。
- `POST /chat/stream`：SSE 流式回答。

请求字段：`session_id`、`message`、`knowledge_base_ids`；可选 `selected_document_ids`（最多 1000 个）、`tags`（最多 20 个，每个 1–80 字，AND 语义）、`date_from`/`date_to`（YYYY-MM-DD，1000–9998 年，按文档导入时间，结束日包含）。空文档选择表示不额外限制文档；无可访问匹配文档时严格返回空范围。`user_id` 和内部 `document_ids` 由网关计算，客户端提交内部字段不能绕过权限。日期起止颠倒或格式错误返回 400。

SSE 事件：

- `meta`：意图和引用片段。
- `token`：`{ "content": "..." }`。
- `memory`：待确认记忆。
- `done`：完成。
- `error`：错误信息。

完整回答与后台 `memory_completion` 任务同事务保存后，`memory` 返回空 pending 和 `status=queued`，随后才发送 `done`。后台失败不改变已完成回答；在任务中心修复配置后重试记忆任务，无需重新生成。内部完成输入与事件不向浏览器暴露，也不接受浏览器注入的 `conversation_history`。详见 [后台记忆协议](MEMORY_RELIABILITY.md#durable-memory-completion)。

内部 Agent 端点 `POST /api/v1/chat/memory/complete` 仅供受内部认证保护的 Gateway 调用，载荷为冻结的用户、会话、投递编号、reference_time、最多 41 条 history 和 answer。请求上限 8 MiB；成功返回 completed、相同 delivery_id 与 pending_memories。普通聊天仍为 64 KiB。工作器按当前用户配置调用，密钥不存入任务。

## 资料库

`contracts/knowledge-base.schema.json` 集中定义资料库对象、列表与删除受理回执。Java 实际 HTTP 序列化和浏览器共用 `knowledge-base.cases.json` 的正反例，现有 REST 生成器输出 `frontend/src/api/generated/knowledge-base.d.ts`，由 `--check` 门禁拒绝漂移。知识库、对话、工作台和测验的共享资料库列表校验复用 schema，并保留唯一 ID 与名称非空白规则。

<a id="profile-contract"></a>

`contracts/profile.schema.json` 集中定义个人资料、登录会话、邮箱验证回执、账号删除受理回执及资料安全请求字段。Java ProfileController 的实际 HTTP 序列化和浏览器共用 `profile.cases.json` 的正反例，REST 生成器输出 `frontend/src/api/generated/profile.d.ts`，由 `--check` 门禁拒绝漂移。资料页继续保留账号归属、用户名非空、角色和会话 ID 规则，兼容旧的字符串 userId、可空资料字段及省略头像字段。损坏资料、会话列表、邮件回执或删除回执均进入现有读取失败与显式重试保护，不把 HTTP 200 的非法 data 当作成功。

资料库必含安全范围内的正整数 `id` 和非空字符串 `name`。旧记录的 `userId`、说明、集合标识、状态和日期可省略或为 null；存在的所有者 ID 同样须为安全正整数，其他字段须为字符串。归档导入支持旧状态字符串，契约保留该兼容性。错误字段进入原读取失败与独立 GET 重试流程。

创建请求使用 `name`、可选 `description`，Java 按已有规则去除首尾空白并返回保存后的资料库实体。删除接口沿用 `{deleted: true}` 回执，表示清理任务已受理，最终结果由任务中心的 `knowledge_base_delete` 任务记录确认。

- `POST /knowledge/base`
- `GET /knowledge/base/list`
- `DELETE /knowledge/base/{id}`
- `POST /knowledge/document/upload`：multipart，字段 `kbId`、`file`。
- `GET /knowledge/base/{id}/documents`
- `GET /knowledge/document/{id}/status`
- `DELETE /knowledge/document/{id}`：异步删除原文件和该文档的全部向量片段。
- `POST /knowledge/document/{id}/reparse`：复用原文件重新解析，保留文档 ID，完成后替换旧片段。
- `POST /knowledge/document/{id}/replace`：上传替换文件，创建新版本并复用文档 ID 重建索引。
- `GET /knowledge/document/{id}/versions`：列出文件版本、SHA-256、大小和当前版本状态。
- `POST /knowledge/document/{id}/versions/{version}/restore`：恢复指定原文件版本并重建索引。

文档状态：`parsing -> ready | partial | failed`；删除时为 `deleting`，删除任务失败时为 `delete_failed`。`partial` 表示有可检索内容但部分页/能力不可用，应查看 `parseReport`，不能当成完整成功。报告含 parser_version、content_sha256、indexed_at、页/片段统计与逐页 warnings，不保证复杂版式解析正确。

来源额外返回 `retrieval_ranks`（召回通道到名次）、`content_sha256`、`indexed_at`、`parser_version`。排序分数不是答案可信概率；打开原文仍由网关校验权限和删除状态。资料 QA 在 token 展示前核验引用与声明，因此首 token 可能比闲聊慢；失败返回拒答正文。

## 供应商配置检测

`POST /health/providers/check` 必须登录，转发到 Python 内部保护接口。返回部署级 Chat/Embedding/Rerank/OCR 的脱敏 profile、状态、延迟与缓存信息（60 秒缓存），可能执行少量合成请求并产生费用。状态区分 missing_credentials、authentication_failed、quota_or_rate_limit、model_unsupported、timeout、runtime_missing、disabled、ok；不回传密钥，也不能代替业务验收。个人交互模型使用下列独立配置；共享索引和后台服务仍由部署方管理。

## 测验

- `GET /workspace/quizzes` 与 `POST /workspace/quizzes/generate`：读取测验及从资料库按主题生成。题目只公开类型、题干、选项和提示，不返回标准答案、评分要点或内部依据。
- 生成时检索、模型调用及题目校验在数据库事务外完成。保存使用短事务锁定并重验活动账号与归属资料库，删除期间返回的迟到结果被拒绝，保存失败整体回滚。每次生成请求创建独立题集，重复作答提交继续使用 `request_id` 幂等。
- 测验公开 `generation`，包含 `source`（`model`、`local_fallback`、`unknown`）、`degraded` 和 `error_code`。旧记录来源为 `unknown`，降级状态为 null。新回退题的原因限定为 `timeout`、`service_unavailable`、`invalid_json`、`invalid_questions`、`model_error`、`demo_mode` 或 `processing_disabled`。V35 的 `generation_json` 保存该元数据并随个人归档恢复，错误类别采用有限枚举。
- `GET/PUT /workspace/quizzes/{id}/draft`、`GET /workspace/quizzes/{id}/attempts`、`POST /workspace/quizzes/{id}/submit` 和 `POST /workspace/quizzes/{id}/reports`：保存个人草稿、读取作答历史、提交答案并记录题目反馈。重复提交使用同一 `request_id` 幂等核对，成功回执含分数和逐题反馈。

## 复习卡与学习计划

- `GET /workspace/reviews` 与 `POST /workspace/reviews/{id}`：读取复习卡列表并提交整数评分；成功回执返回更新后的卡片。卡片核心字段为 `id`、`prompt`、`answer`、`due_at` 和 `review_count`，兼容省略的历史可选字段。
- `GET /workspace/plans` 与 `POST /workspace/plans`：读取计划列表并创建计划。创建请求包含 `title`、`goal`，可选 `target_date` 和最多 100 张带问题/答案的卡片；成功回执返回已保存计划。

## 个人偏好与模型

- `GET/PUT /settings/preferences`：当前登录用户的 `language`（zh-CN/en）、IANA `timezone`（1–80 个字符）、布尔 `notifications`、`theme`（system/light/dark）。PUT 允许部分字段，未提供字段采用既有默认值；成功响应始终返回完整偏好对象。
- `GET/PUT /settings/models`：`provider`（deepseek/dashscope/openai）、`model`、`enabled`、写入时的 `apiKey`。成功读取和保存回执返回 `provider`、`model`、`enabled`、`hasKey`、`keyMask` 与固定服务商 `baseUrl`，不返回 `apiKey`；同服务商密钥留空保留旧值，`clearKey=true` 显式清除。切换服务商不能沿用旧密钥。
- `POST /settings/models/test`：相同配置请求，实际调用模型但不保存；可能产生费用，成功回执含 `status`、`model`、`provider` 和非负毫秒 `latency_ms`。固定服务商地址不接受任意 URL。
- 模型配置 AES-GCM 加密并绑定用户 ID；只通过受内部令牌保护的请求上下文传入 Python，不放入全局共享模型客户端。账号删除级联清理设置。

## 学习交互补充

- `PATCH /sessions/{id}`：重命名当前用户会话；历史消息保留真实来源信息。
- 测验生成/列表响应隐藏答案与解释；`POST /workspace/quizzes/{id}/submit` 服务端评分后返回解释，支持 `request_id` 防止相同提交产生重复学习记录。
- `GET/PUT /workspace/quizzes/{id}/draft`：`answers` 数组与 `current_question`，仅本人题集可读写。
- `GET /workspace/quizzes/{id}/attempts`：已提交记录；`POST /workspace/quizzes/{id}/reports`：题目问题反馈。
- `PATCH /workspace/memories/{id}`：编辑/确认/归档等操作同步派生检索；不以不存在的置信度充当事实保证。

## 个人和整站恢复

- `POST /workspace/import/archive/preview`：multipart `archive` ZIP 与 `scope`（all/knowledge/conversations/learning），验证后返回 SHA-256、版本、时间、数量、缺失原文和同名资料库冲突。个人 ZIP 未加密。
- `POST /workspace/import/archive`：同一文件、scope 和预览的 `sha256`；新增副本，不覆盖现有数据，文件索引异步重建。旧客户端可省略摘要，仍执行完整归档校验。
- `GET /admin/recovery/site`：宿主机归档及任务历史；`POST .../preview`：`archive`；`POST .../jobs`：`action`（backup/restore）、`confirmation`（BACKUP SITE/RESTORE SITE），恢复另需归档名及预览摘要。
- 整站接口独立检查 active admin + `X-Admin-Token`；宿主机另验恢复令牌，网关不挂载 Docker socket。配置及真实恢复说明见 [宿主机恢复](HOST_RECOVERY.md)。现有 `/admin/recovery` GitHub 演练接口继续保留。

## 记忆

- `GET /memory`：读取画像。
- `POST /memory/write`：手动补充。
- `POST /memory/confirm`：确认或忽略蒸馏记忆。
- `GET /workspace/memories`：返回 `{memories: [...]}` 记忆列表。
- `PATCH /workspace/memories/{id}`：返回 `{status: "updated", memory: {...}}`，包含已保存记录。
- `POST /workspace/memories/{id}/restore`：返回 `{status: "restored", version, memory: {...}}`。
- `DELETE /workspace/memories/{id}`：返回 `{status: "deleted", id}`。

以上写接口直接返回 Agent 的提交回执，不依赖提交后的列表刷新；前端按记录 ID 更新或移除对应条目，版本读取失败单独提示。用户归属由 Gateway 的认证上下文覆盖，客户端提供的 `user_id` 不生效。Agent 内部按来源 IP 为推理、交互服务、固定清理/核验路由分别保留限流预算，每类均遵守配置限额，用户 ID 和请求头不能扩张预算。

## 学习工作台与迁移

- `GET /workspace/documents/{id}/tags` 与 `PUT /workspace/documents/{id}/tags`：读写当前用户文档标签，请求体为字符串数组；空数组清空。
- `GET /workspace/retrieval/debug?kbId=...&query=...&topK=...`：支持重复查询参数 `documentIds`/`tags` 及 `dateFrom`/`dateTo`，权限和筛选语义与聊天相同。
- `GET /workspace/documents/{id}/preview`、`GET /workspace/documents/{id}/file`、`GET /workspace/documents/{id}/pages/{page}`：可传 `sha256`（64 位十六进制）精确选择版本；页图为 PNG。无 hash 选择当前文件；未知版本返回 400。历史版本缺解析报告明确提示，不返回当前报告冒充历史。
- 解析报告的 `pages` 含文字层、页尺寸、文本、正文/表格块与 OCR 区域（坐标、文字、0–1 置信度），`chunks` 是有界摘要；达到体积预算标记 `preview_truncated`。Excel 报告用 `formula_calculation: "cached_values_only"` 和 `formula_count` 声明公式处理边界；`formula_cache_missing`、`formula_cache_error` 和 `formula_cache_invalid` 警告包含计数及至多 10 个工作表/单元格/公式示例。Excel 公式只保留原表达式和文件中实际保存的缓存值，不执行公式计算，缺失或无效缓存会使文档状态为 `partial`。复杂 OCR 结果需核对原图。
- `POST /workspace/tasks/{taskId}/cancel`：等待中或运行中入库任务协作取消；请求成功不等于已完成清理，轮询任务到 `cancelled`。`POST /workspace/tasks/{taskId}/retry` 重试取消任务返回新的 task_id；活动任务拒绝并发替换/重解析/删除/恢复。
- `GET /workspace/metrics`：读取当前学习指标，并写入当天用户快照；响应同时包含近 30 天 `history`。
- `GET /workspace/metrics/history?days=30`：读取 7 至 365 天按用户隔离的指标趋势。
- `GET /workspace/outcomes?limit=50`：读取由真实测验得分和复习评分生成的学习效果事件；`metrics.learning_effect` 使用最近 90 天内最新 10000 条观测，按时间及 ID 升序计算分数变化、保留率和复习间隔校准建议，返回 `window_days`、`sample_limit` 和 `sample_limited` 说明统计范围。当天快照通过数据库 `updated_at` 最多每 5 分钟刷新一次，首次读取当天创建快照，多进程共享节流；响应当前指标仍按实时数据计算。
- 工作区 JSON/ZIP 导出和导入包含 `learning_outcomes`，迁移后保留校准历史；旧版不含该字段的导出仍可导入。
- `GET /workspace/export/archive`：导出关系数据、文档清单和受限原文件归档。
- `POST /workspace/import/archive`：校验 ZIP 路径、容量、清单和 SHA-256，恢复原文件并自动排队重建索引。
- `GET /notifications/stream`：任务通知 SSE；多实例可使用 Redis Pub/Sub，数据库事件表负责历史和断线补偿。

## 管理接口

- `GET /admin/secrets/internal-token`：管理员查看内部服务令牌指纹与轮换状态。
- `POST /admin/secrets/internal-token/rotate`：管理员先更新 Python 接受令牌，再无停机切换 Java 出站令牌；请求体为 `new_token`。

Python 内部接口 `POST /api/v1/agent/tools/{tool}/approve` 同时要求内部服务令牌与 `X-Admin-Api-Token`，为指定用户签发有时限的高风险工具审批令牌。工具执行仍会独立检查 scope、共享日配额和隔离级别；审批令牌不能替代这些检查。

<a id="citation-contract"></a>
## 跨端引用契约

`python-agent/app/models/chat.py` 的 Source 为同步与 SSE 引用模型，通过同一 citation_sources 边界生成。运行 `python python-agent/scripts/export_chat_contract.py` 导出 schema、示例和前端类型；加 `--check` 检测漂移，不手改生成文件。Python、Java、浏览器共同消费示例，检查空值、字段完整性和逐字节帧。
坐标为 [left, top, right, bottom] 四个 0–1 有限数，顺序有效，否则降为 null，保留正文和其他来源字段。兼容旧 CSV 坐标；空片段不改变引用编号。`citation-contract-real.spec.js` 验证真实 PDF、持久引用、重放及旧坐标，故障注入仅限该测试账号。

<a id="stream-contract"></a>
## SSE 契约维护

规范来自 `python-agent/app/models/chat_stream.py`。用锁定的 Python 3.11 / Pydantic 环境运行 `python python-agent/scripts/export_stream_contract.py`（或 `--check`），生成 contracts schema、Java classpath 副本与前端类型。新增 schema 约束必须先更新各端有界验证器及跨语言用例，不手改生成文件。
公开事件为 start/meta/token/memory/done/error/stopped；Agent 只发送 meta/token/memory/done/error，执行权和停止回执由 Gateway 产生。成功 done 必须带非负答案长度或 ok:true。引用页码/排名满足 Java 32 位整数范围，generation/长度满足 JS 安全整数；1.0 可作整数，布尔和数字字符串不可以。
Agent 序列化前、Gateway 累积/保存/转发前、浏览器回调前均验证。未知事件、坏 JSON、无效 payload 不得忽略后又判成功；固定 INVALID_CHAT_EVENT 不带原 payload/解析异常。Gateway 保存合法部分及失败状态并关闭上游；浏览器取消并释放 reader。持久化后 done、代次围栏及主动停止仍独立验证。
跨端用例 `contracts/chat-stream.cases.json` 必须按原始 JSON 读取，保留自有 __proto__ 键。真实 `chat-contract-real.spec.js` 需要真实 E2E 和显式故障开关，限定合成账号，finally 恢复模块原字节并删账号，日志不得含私密 canary。前端构建上下文需包含 contracts。前端、Java Gateway、Python Agent 三个服务匹配部署，停旧写入者；回退恢复匹配数据、镜像和配置。
PR #99 已合并，SSE/引用契约的历史回归证据保存在该 PR。2026-12-03 复核时，P3-06 REST 业务契约已随 #160、163 完成，P1-06 持久后台记忆任务已随 #133 完成，P2-12 留存治理已随 #167 完成。共享 schema 与生成类型入口见本页各业务章节，当前发布验收进度见 [项目状态](PROJECT_STATUS.md)。

<a id="upload-cancellation"></a>
## 上传取消与回执

每次上传使用独立 UUID 与 AbortController，回执、文档、版本、解析任务在同一事务提交，提交/取消共用用户行锁。取消先取得锁会持久化 cancelled，拒绝迟到上传；提交先完成则返回 submitted 及文档/任务，后续到任务中心取消解析。响应丢失以同一编号核实，核实失败显示待确认，不自动重传。同编号重放返回原文档，主动重试用新编号；账号及原知识库范围不可变。
切库不改变批次目标；离页或换账号取消等待项，已发请求仍属旧账号，不向新页面回调。刷新后未决项显示待确认，核实可确认提交或建立取消回执。Servlet 清理 multipart 临时文件，复制/事务失败清除部分业务文件；已提交文件不因断网删除。
回执不含正文/文件名，随账号级联删除；已取消编号不能复用。代理必须允许独立取消请求，旧无编号客户端不支持本协议。验证迟到请求、并发/事务失败、租户隔离、真实限速中止与响应丢失后的读回。
