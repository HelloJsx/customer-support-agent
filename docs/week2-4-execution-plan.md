# 第 2-4 周执行计划（多 Agent 编排阶段）

> 范围说明：第 1-2 周（基础骨架 + 单 Agent）已完成并通过代码审查。本计划覆盖第 2 周收尾加固到第 4 周，对应 PRD 路线图中的“第 3-4 周：多 Agent 编排”。仓库中相关能力已有较多实现，因此按“验收已有能力 + 补齐关键缺口”执行，不重复开发。

## 1. 现状基线与缺口

| PRD 能力 | 已有实现 | 主要缺口 |
|---|---|---|
| Supervisor / Router | `HybridIntentClassifier`（LLM JSON + 规则回退）、`RuleBasedRouter`、`ParallelAgentDispatcher` | 缺少 LLM 解析失败、混合意图、退款政策类问题的系统化测试 |
| 拆分 Knowledge / Order / Refund Agent | `KnowledgeAgent`、`OrderAgent`、`RefundAgent`，另有 `EscalationAgent`、`ReviewerAgent` | 缺少 Agent 级契约测试；工具循环开启/关闭的降级路径覆盖不足 |
| Human-in-the-Loop | `ApprovalService`、`ApprovalController`；退款仅生成草稿 | `ApprovalService` 仅实现 REFUND 处理器；审批决策缺少并发/幂等保护 |
| 工单落库与状态流转 | `TicketService`、Flyway V1-V3、trace / 消息 / 审批持久化 | `updateStatus` 允许任意状态跳转，缺少显式状态机校验 |

## 2. 分周执行计划

### 第 2 周：基线加固与 Agent 契约测试

1. 运行 `mvn test` 记录基线，确认评估集阈值不下降。
2. 补充 `HybridIntentClassifier` 与 `RuleBasedRouter` 测试：
   - LLM 输出非法 JSON / 异常时回退规则路由；
   - “怎么退款 / 退款政策”归 KNOWLEDGE，“我要退款 + 订单号”归 REFUND；
   - 投诉、转人工优先 ESCALATION；
   - 并行副意图只允许 ORDER / KNOWLEDGE，REFUND / ESCALATION 不可作为副意图。
3. 补充专家 Agent 契约测试：
   - Knowledge：命中必须带引用，未命中不编造并建议转人工；
   - Order：缺订单号引导补充，越权/不存在统一“未查询到订单”；
   - Refund：仅生成草稿与审批单，绝不直接执行；
   - Escalation：实际完成升级才返回成功；
   - Reviewer：未授权退款措辞与引用缺失拦截。
4. 在 `docs/architecture.md` / `README.md` 补充配置组合与降级路径说明。

### 第 3 周：多 Agent 编排与敏感工具确认链路

1. 校准 `prompts/supervisor.md` 与规则路由边界，确认 `agent_traces` 步骤完整且连续：`classify_intent`、`parallel_agent`、`tool_call`、`draft_answer`、`review_answer`。
2. 补充并行调度降级测试：副 Agent 失败/超时不影响主回复，trace 标记 `failed`。
3. 验证工具循环开启后各 `@Tool` 的服务端绑定（`customerNo` / `ticketId` / `conversationId` 不可被 LLM 伪造），确认 `draftRefund` 只创建待审批草稿。
4. 在 `ApprovalService` 抽象 `ApprovalActionHandler` 策略：
   - REFUND 使用现有实现；
   - 其他动作显式处理，未知动作返回不支持，不静默只打日志。
5. 确认写操作 Agent（REFUND / ESCALATION）仅作为主意图并在调用线程事务内执行。

### 第 4 周：HITL 幂等、工单状态机与端到端验收

1. 审批并发/幂等保护：`ApprovalRequest` 增加乐观锁 `@Version`（或等价悲观锁），重复/并发 `decide` 仅一次生效；如需变更表结构新增 Flyway 迁移，不修改 `V1`。
2. 检查审批号/退款号/工单号生成冲突风险，必要时增加唯一约束或冲突重试。
3. 在 `TicketService` 实现显式状态流转校验：
   - `PENDING -> IN_PROGRESS / ESCALATED`
   - `IN_PROGRESS -> WAITING_APPROVAL / ESCALATED / RESOLVED / CLOSED`
   - `WAITING_APPROVAL -> RESOLVED / IN_PROGRESS`
   - `ESCALATED -> IN_PROGRESS / RESOLVED / CLOSED`
   - 终态 `RESOLVED` / `CLOSED` 不可回退
   - 非法流转抛 `BusinessException.invalidState`，人工状态变更记录 trace。
4. 扩展端到端测试：
   - 退款审批通过 / 驳回完整联动；
   - 重复决策被拒绝；
   - 人工接管、回复、释放后恢复 AI；
   - 安全与越权校验不回归。
5. 运行 `mvn test` 全量回归，更新架构与 README 文档。

## 3. 总体验收标准

- [x] `mvn test` 全部通过。
- [x] 评估基线保持：25 条用例、意图准确率 >= 0.90、工具调用率 >= 0.90、审批护栏 = 1.0、通过率 >= 0.85。
- [x] 路由覆盖 LLM 异常回退、混合意图与敏感意图优先级。
- [x] 五个 Agent 行为有测试固定，权限隔离不回归。
- [x] 敏感操作只能生成审批单；审批仅 ADMIN 可决策；重复/并发决策只执行一次。
- [x] 工单状态流转符合状态机，审批通过与驳回联动正确，轨迹完整。
- [x] 人工接管、人工回复、释放及跨客户越权场景均有集成测试保护。

## 3.1 执行结果（2026-12-22）

- 路由：`RuleBasedRouter` 对“怎么/如何申请退款、退款政策”类问题提高 KNOWLEDGE 权重并识别第一人称（帮我/我要/我想/给我）；新增 `HybridIntentClassifierTest` 覆盖 LLM 不可用、空返回、非法 JSON、未知意图、Markdown JSON 围栏与并行意图过滤。
- Agent 契约：新增 `AgentContractTest` 覆盖 Knowledge 引用/无命中、Order 缺订单号/正常查询/越权统一提示、Refund 仅草稿与不满足条件不建草稿、Escalation 实际升级；`ReviewerAgentTest` 增加“退款成功”与合法审批草稿不误伤用例。
- 审批幂等：新增 `ApprovalActionHandler` / `RefundApprovalHandler`，未知动作 fail-closed；`ApprovalService.decide` 使用 `ApprovalRequestRepository.findByApprovalNoForUpdate` 悲观行锁（等价于乐观锁方案，无需新增 Flyway 迁移），并发/重复决策仅一次生效。
- 单号冲突：审批号、退款号、工单号生成增加存在性检查与最多 10 次重试。
- 工单状态机：`TicketService.transition()` 统一校验并在人工 `updateStatus` 记录 `status_change` trace；为兼容既有管理后台与测试，保留 `PENDING -> RESOLVED/CLOSED`、`RESOLVED -> CLOSED` 等合法路径，终态 `CLOSED` 不可再流转。
- 测试：新增 `ApprovalAndTicketStateTest` 覆盖重复/并发审批、未知动作回滚、状态机非法流转与 trace；全量 `mvn test` 通过（67 条测试，0 失败）。
- 文档：`docs/architecture.md` 与 `README.md` 补充审批策略/锁、工单状态机、配置组合与降级路径、测试清单。

## 4. 风险与规避

1. `RefundApprovalFlowTest` 会提交共享 H2 数据，新测试使用独立会话/订单号或显式准备清理，不依赖初始种子状态。
2. 评估集阈值固定，改动路由或 Agent 输出后优先跑 `EvaluationAcceptanceTest`，不随意放宽阈值。
3. 自动化测试保持 `AI_ENABLED=false`；LLM 分支使用脚本化 ChatModel，不依赖外部 API。
4. 数据库变更只通过新的 Flyway 迁移，保持 H2 与 PostgreSQL 兼容。
5. 默认 `AGENT_TOOL_LOOP_ENABLED=false` 的确定性路径必须始终可用。
