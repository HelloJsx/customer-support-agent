# @Tool 接入 LangChain4j 工具循环 — 执行计划

> 目标:让 `OrderTool` / `RefundTool` / `TicketTool` 的 `@Tool` 注解真正进入 LangChain4j tool-calling 循环(LLM 自主决定调用哪个工具、传什么参数),同时不破坏确定性模式、评测体系、审批守卫和 `agent_traces` 审计。

## 范围

本次执行 **Phase 0 / 1 / 2**(OrderAgent 工具循环 + 测试)。Phase 3(Refund/Escalation 接入)与 Phase 4(LLM 调用移出事务)不在本次范围,仅记录在文末。

## 总体策略:双模共存

```
chat() 请求
  ├─ 路由 (HybridIntentClassifier / RuleBasedRouter)              ← 不动
  ├─ dispatch(intent)
  │    ├─ toolLoopEnabled && ChatModel 可用 → agentic 工具循环      ← 新增(本次仅 ORDER)
  │    │      失败 / 超轮次 / 无模型 ↓ 降级
  │    └─ 现有确定性 Agent 路径                                    ← 原样保留,作为 fallback
  ├─ ReviewerAgent                                                 ← 不动
  └─ 持久化 + trace(现有循环消费 draft.toolsUsed())                ← 不动
```

硬约束:

1. `AI_ENABLED=false` 为默认,评测(`EvaluationAcceptanceTest`)依赖确定性路径 —— 工具循环必须增量开关、默认关闭。
2. 客户数据查询必须按 `customerNo` 过滤;LLM 传入的 `customerNo` 不可信任 —— 服务端闭包绑定。
3. 每次真实工具执行通过 `toolsUsed` 进入 `agent_traces`(`tool_call` 步骤)。
4. 评测 `expectedTool` 按 `toolName(...)` 前缀匹配 —— 工具名与 `toolsUsed` 格式保持 `name(firstArg)`。
5. LLM 失败/超时/超轮次必须降级到现有确定性答案。

## 技术选型:手写工具循环(而非 AiServices)

使用 `ChatModel.chat(ChatRequest)` 携带 `ToolSpecification` + `DefaultToolExecutor` 自行驱动 `AiMessage.toolExecutionRequests() → 执行 → ToolExecutionResultMessage 回填 → 再调模型`。理由:trace、审批后处理、降级都要求对每一步确定性控制;会话 history 已由 `ConversationMemoryService` 管理。无需新增依赖。

---

## Phase 0 — 基础设施(上下文绑定工具 + 执行收集器)

| 项 | 文件 | 内容 |
|---|---|---|
| P0.1 | `tool/OrderTool.java` | 重构为 `bindTo(customerNo)` 返回 `BoundOrderTool` 闭包内部类;`@Tool` 方法(`queryOrder`/`queryLogistics`/`listCustomerOrders`)不再接受 `customerNo` 参数,由服务端绑定注入,LLM 无法伪造他人编号。工具名保持不变。 |
| P0.2 | `agent/loop/ToolInvocationCollector.java` | 每请求收集真实工具调用 `ToolInvocation(name, argsSummary, resultSummary, latencyMs)`;`toolsUsed()` 格式化为 `name(firstArg)`(如 `queryOrder(ORD-2026001)`、`listCustomerOrders()`),供 `AgentOrchestrator` 现有 trace 循环消费。 |

## Phase 1 — OrderAgent 接入工具循环

| 项 | 文件 | 内容 |
|---|---|---|
| P1.1 | `config/AgentProperties.java`、`application.yml` | 新增 `app.agent.tool-loop-enabled`(默认 `false`)、`app.agent.max-tool-rounds`(默认 `4`)。 |
| P1.2 | `agent/loop/ToolLoopService.java` | 注入 `ObjectProvider<ChatModel>`(与 `LlmClient` 同模式,`AI_ENABLED=false` 时 `isAvailable()=false`);拼装 `SystemMessage + history + UserMessage`;循环携带 `ToolSpecification` 调模型、执行工具、回填结果;工具异常序列化为结果字符串交回模型;任何异常/无结果/超轮次返回 `Optional.empty()` 供降级。返回 `ToolLoopResult(answer, invocations)`。 |
| P1.3 | `agent/OrderAgent.java` | `handle()` 前置分支:`agentProperties.isToolLoopEnabled() && toolLoopService.isAvailable()` 时以 `orderTool.bindTo(context.getCustomerNo())` 跑工具循环,成功则用真实 `toolsUsed` 构造 `AgentResponse`;失败落回下方现有确定性逻辑(原样保留)。 |
| P1.4 | `prompts/order-agentic.md` | 工具使用指令(何时调 `queryOrder`/`queryLogistics`/`listCustomerOrders`、禁止编造数据、不泄露他人订单)。 |
| — | `AgentOrchestrator.java` | 无需改动:现有 `for (String tool : draft.toolsUsed())` 自动记录 `tool_call` trace,stepNo 连续。 |

## Phase 2 — 测试与验收

| 项 | 文件 | 内容 |
|---|---|---|
| P2.1 | `src/test/.../agent/loop/ScriptedToolLoopChatModel.java` | 队列式脚本化 `ChatModel` stub:依次返回 `AiMessage`(含 `ToolExecutionRequest` 或最终文本)或抛异常模拟失败;记录收到的 `ChatRequest` 以便断言。 |
| P2.2 | `src/test/.../agent/loop/ToolLoopIntegrationTest.java` | `@SpringBootTest(properties = "app.agent.tool-loop-enabled=true")` + stub `ChatModel` bean + `@MockitoBean LlmClient`(隔离 supervisor/降级路径)。用例:工具循环查询订单与物流 + trace;无单号触发 `listCustomerOrders`;提示注入(`CUST-001` 请求 `ORD-2026010` 返回未找到且不泄露);模型异常降级;超 `max-tool-rounds` 降级。 |
| P2.3 | 回归 | `mvn test` 全绿;`EvaluationAcceptanceTest` 25 case 原阈值不动(`AI_ENABLED=false`,`tool-loop-enabled` 默认 false)。 |

## 验收标准

1. `mvn test` 全绿,评测阈值原样通过;
2. `AI_ENABLED=false`(默认)行为与改造前一致;
3. 开启工具循环时:有单号消息走真实 `queryOrder`/`queryLogistics`;无单号消息触发 `listCustomerOrders`;提示注入不泄露他人订单;LLM 异常/超轮次降级到确定性答案;trace 含真实 `tool_call` 步骤。

## 后续(不在本次范围)

- **Phase 3(可选)**:`RefundTool`/`TicketTool` 同样改为闭包绑定;`BoundRefundTool.draftRefund` 内部先服务端调 `checkEligibility` 二次校验;审批字段(`requiresApproval`/`approvalNo`/`refundNo`)由代码从工具结果提取,独立开关 `app.agent.refund-tool-loop-enabled` 默认 false。
- **Phase 4(可选)**:工具循环多轮 LLM 往返移出 `AgentOrchestrator.chat()` 的 `@Transactional`,避免长事务;需评估 `AgentTraceService.record` 独立提交对审计一致性的影响。
