# A20 v6 本地复核准备交付

2026-12-25 A20 主项已关闭。v7 八道整改答案经独立复核严格通过 8/8，C209 限定词冲突已由确定性否决修复。原始外部 Qwen 记录继续保留，并在提示词修复后对 C209 做了单题原始重跑，Qwen 返回 `supported=false`。新响应见 `private/evaluation_preparation/v6-formal-20261224/fixed_v3/c209_qwen_original_rerun_v2.json`，旧失败记录仍保留在校准报告中。

**更新**　原 80 题盲审已裁定，见[逐题复核](private/evaluation_preparation/v6-reviewed-20261223-qa/independent_review_adjudication.md)。新增 24 题已单独回收和冻结，见[本地记录](private/evaluation_preparation/v7-real-user-20261224/frozen1/冻结后测评.md)。[初次抽测](private/evaluation_preparation/v6-formal-20261224/抽测与分句修复.md)使用原授权的 12 份登记摘录。同一范围已完成[两轮全量复测](private/evaluation_preparation/v6-formal-20261224/full_split/全量复测结果.md)。该批[独立复审裁定](private/evaluation_preparation/v6-formal-20261224/full_split/独立复审裁定.md)已完成。另见[新版两轮正式复测](private/evaluation_preparation/v6-formal-20261224/fixed_v3/两轮正式复测.md)，新版 42 条已完成独立复核，合并裁定见 `fixed_v3/新版42条独立复核裁定.md`。v7 本地答案独立盲审也已完成，见[v7 独立盲审裁定](private/evaluation_preparation/v7-real-user-20261224/frozen1/v7_answer_blind_adjudication.md)。


## 2026-12-25 继续验收

已回收并验证 [v7 答案独立盲审工作簿](../../outputs/01a2a3a6-ad93-75c1-b85f-b4faa2ad095a/A20_v7_答案独立盲审.xlsx)。复核者声明未参与本批编题、初标或答案生成，用户确认其与此前复核者不是同一人。逐题裁定见[v7 独立盲审裁定](private/evaluation_preparation/v7-real-user-20261224/frozen1/v7_answer_blind_adjudication.md)。18 道可答题中 10 道同时满足正确、完整和证据支持，6 道不可答题均正确拒答，严格总体通过 16/24。v7 内容只在本地处理，本地 Qwen2-beta-7B 结果是诊断证据，不能替代外部生产模型质量结论。

联合裁判原批次重跑 15 条固定样本，预留费用 1.734 美元，C209 的原始 Qwen 响应曾误判为支持。修复提示词后仅重跑 C209 一次，保守预留 0.093736 美元，累计保守预留 33.914462 美元，仍在 34 美元上限内。新原始响应返回 `supported=false`，`c209_regression.py` 同时确认旧失败记录、确定性限定词 veto 和新 Qwen 通过结果均保留。旧失败记录仍在[校准重跑与最终决策对照](private/evaluation_preparation/v6-formal-20261224/fixed_v3/校准重跑与最终决策对照.md)。新响应中的 reason 字段出现供应商返回的乱码，但 JSON 结构和 `supported=false` 布尔值有效。v7 八道失败题已生成 [质量整改候选](private/evaluation_preparation/v7-real-user-20261224/frozen1/remediation_v8/report.json)，本地确定性引用检查为 8/8。随后完成 [v7 整改独立复核裁定](private/evaluation_preparation/v7-real-user-20261224/frozen1/remediation_v8/v7_remediation_independent_adjudication.md)，八题严格通过 8/8。A20 测评和质量整改已完成，主项关闭。

## 历史准备过程

2026-12-23 三题修订回件已验收，只有三处复核状态变化。新版80题在同一语料上完成断网检索对照，正例完整覆盖从41/46升至46/46，93组证据全部命中。无答案题21/34空召回，v6_009恢复为空并通过两项离线拒答检查。196项定向测试及Ruff通过。未重跑付费问答，独立复核与正式裁定仍开放。详见[新版测评与下一步](D:/PythonAgent-project/Mneme/evaluation/a20_v6_review/private/evaluation_preparation/v6-reviewed-20261223/三题复核与新版测评.md)。以下保留早期准备记录。

2026-12-19。本批包含资料校订选段、AI修订及独立复核材料。原始独立盲审模板人工字段保持留空。已接收用户声明完成的AI辅助人工回件，最新结果见[回件接收与后续检查](private/review_returns/received_349ee11bb17fcc98/复核接收与后续检查.md)。独立盲审、正式裁定及冻结尚未完成，已启动外部模型诊断。

## 本批范围

候选语料包含v5的7份原文和5份新校订摘录，共12份。原v5快照和E盘原件未修改。新语料是明确选段，未宣称整份课件、DOC或扫描件已完成全面排版及OCR验收。
网络扫描讲义28页仍排除，重复调度扫描件只留作旧OCR格式回归。数据库第四题答案、DNS的NS value表述、数据结构错误或符号缺失答案未作为题目依据。处理理由见source_corrections.csv。

## 文件入口

复核者请直接阅读 [人工复核交接](人工复核交接.md)，其中逐项列明绝对路径、阅读范围、填写要求和回件方式。该说明没有编题方标签，candidate和private仅供协调人。

本次续办补充 [回件接收说明与下一项验收条件](private/CONTINUATION.md)。回件工具41项合成测试和Ruff通过，证据摘要见private/continuation_validation.json。本地接收工具只检查结构、声明和引文位置，保存原始回件及裁定队列，不生成正式人工标签。已接收用户声明完成的AI辅助人工回件，独立复核仍待完成。旧默认行为的语料范围问题已复现并保留记录。现已实现显式完整语料模式，新增40项定向测试、相关80项既有测试及Ruff通过，新题dev、holdout和旧题回归三次本地CLI均入库同摘要的12份语料，题量分别为20、20和40。三次使用本地确定性离线嵌入，质量门禁skipped，未调用外部模型，不能据此认定真实模型质量达标。证据在private/full_corpus_cli_smoke/summary.json。

- candidate/questions.csv含40道全新初标题，24道yes、16道no。按新资料组暂分dev20道、holdout20道，各12道yes和8道no。操作系统两份材料同组，数据结构同题两种遍历同组，数据库同题子问同组。
- candidate/questions_known_regression.csv保留40道已知旧题用于扩展语料复核，暂为22道yes、18道no。新DNS资料使q019从no初改为yes，原冻结版仍是no。
- old_question_corpus_audit.csv记录全部40道旧题的范围复查，未用关键词命中与否替代人工语义审查。
- a20-v6-blind-review.zip是可交付的本地盲审包，含80道混排随机编号、12份语料、5份原始资料、来源摘要及填写说明。表格没有初标、标准答案和划分。
- private中保留编号映射、初标对应、裁定空表与构建器，仅供协调人。请勿把private或candidate目录作为盲审包发送给复核者。
- validation.json与validation_details.json保存本地检查范围及结果。通过只代表文件、契约和证据位置检查，不能认定标签正确或模型质量达标。

## 本地验证结果

80道题的编号、数量和CSV加载契约通过，46道初标可回答题的证据锚点均可在实际解析及切片结果中定位。盲审包CRC、全文摘要、空白人工字段和随机编号映射检查通过。WPL通过频率乘码长与最小权合并两种核算，两种遍历序列及数据库两题候选码枚举与选段一致。
首次整模块导入评测器因当前环境缺少mysql-connector-python而失败。后续直接执行现有CSV加载和相关性判断函数的未改动AST，结合真实解析器和切片器完成本地验证。没有安装依赖、初始化业务数据库、生成向量或调用模型。这一初次结果不代表完整入口运行通过。本轮通过现有smoke独立SQLite配置跑通完整CLI，没有安装mysql依赖或访问业务数据库。新增实现后的材料校验另存private/after_full_corpus_validation/，原validation.json、validation_details.json及provenance.json保留历史内容。

## 原页视觉检查范围

数据库扫描PDF六页均已对照页图，采用前三题的选定内容，第四题答案排除。DNS采用第4、6、7、11、13、14、15、17页，均已查看页图。操作系统主课件采用第48、53、57、67、72页，习题课件采用第1、2、14、15页，均已查看转换后的幻灯片。数据结构采用题目与答案的第1、8、9、10、13、16、17页范围，其中第13页参数由DOCX正文读取，其他所列页已查看转换后PDF图像。原DOC的完整视觉排版与转换忠实性仍需独立复核，不能依据文字对照认为图形保真已完成。

## 划分和授权边界

dev及holdout均为待复核的预划分。所有新题均由编写方看过，旧题全部是已知回归，语义主题与新题有重叠。本批不把原holdout重新称作未见测试集，也不声称证明真实用户泛化。
独立复核和分歧裁定已完成。新版 42 条变化展示的独立标签与 113 条历史一致展示的沿用标签已分别保存。v7 本地答案语义盲审已完成，结果见冻结目录中的 JSON 和 Markdown 裁定。正式评测须同时指定--corpus-documents和--corpus-manifest，分别绑定完整登记表和原始字节摘要清单。显式模式已经完成本地入库验证，未指定时保留旧的按参与题目fixture收集资料行为。v7 内容只在本地处理，外部生产模型质量与长期泛化仍不能由本地 Qwen2-beta-7B 诊断替代。
历史记录中的 5 美元上限只适用于早期批次。当前累计上限为 34 美元，正式 v6 两轮和 15 条校准重跑的保守预留合计 33.820726 美元。v7 新资料、题目、证据和回答始终只在本地处理。API 密钥仅从已有本地配置运行时读取，不复制到交付材料。

用户提供的A09定向验收为14 passed in 2.61s，属于用户运行回执，本批未重复跑同一组测试。A09仍开放，A20主项已关闭。按根目录31项清单，完整主项剩余26项。

