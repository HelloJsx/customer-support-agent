# API 文档索引

统一约定：

- 基础路径：`/api/v1`
- 请求头认证：`Authorization: Bearer <token>`（客户/员工登录获取）、`X-API-Key: <key>` 或内部服务 `X-Service-Key: <key>`
- 角色：`CUSTOMER` / `AGENT` / `ADMIN` / `SERVICE`
- 响应包裹：`{ "code": 0, "message": "ok", "data": ..., "traceId": "...", "timestamp": "..." }`
- 全局 Jackson 配置 `non_null`：值为 `null` 的字段不会出现在 JSON 中
- 成功时 HTTP 状态码为 `200`，业务码 `code=0`；创建工单/反馈案例使用 `message="created"`
- 时间均为 ISO-8601 UTC，例如 `2026-12-24T08:00:00Z`
- 错误响应：`{ "code": 40001, "message": "参数校验失败", "traceId": "...", "timestamp": "..." }`

## Apifox 接入

项目通过 springdoc 在运行时生成 OpenAPI 文档，Apifox 直接导入即可，无需额外的接口定义文件。

1. 本地启动应用（默认 `local` profile，H2 内存库，确定性模式）：`./mvnw spring-boot:run`
2. 在 Apifox 新建项目，选择「导入 → OpenAPI/Swagger」：
   - 导入 URL：`http://localhost:8080/v3/api-docs`
   - 若云端导入无法访问本机端口，先导出文件再导入：`curl -s http://localhost:8080/v3/api-docs -o openapi.json`
3. 新建环境 `local`，配置环境变量：

   | 变量 | 示例值 | 说明 |
   |---|---|---|
   | `baseUrl` | `http://localhost:8080` | 服务地址 |
   | `customerNo` | `CUST-001` | 演示客户号 |
   | `customerToken` | 登录后自动写入 | 客户 JWT |
   | `staffToken` | 登录后自动写入 | 员工（AGENT）JWT |
   | `adminToken` | 登录后自动写入 | 管理员（ADMIN）JWT |
   | `serviceKey` | 按需填写 | 内部服务 `X-Service-Key` |

4. 登录接口后置脚本写入 token：
   - `POST /api/v1/auth/customer/login` → 将 `data.accessToken` 写入 `customerToken`
   - `POST /api/v1/auth/staff/login` → 按账号将 `data.accessToken` 写入 `staffToken`（`staff-agent`）或 `adminToken`（`staff-admin`）

   Apifox 后置脚本示例：

   ```js
   const body = pm.response.json();
   if (body && body.data && body.data.accessToken) {
     pm.environment.set("customerToken", body.data.accessToken);
   }
   ```

5. 鉴权配置：
   - 客户接口（Chat、Orders、Tickets 查询、Approvals 查询、消费/意图类接口）：目录或接口鉴权选择 `Bearer Token`，值为 `{{customerToken}}`
   - 员工接口（Tickets 接管/回复/状态更新、Approvals 决策、Knowledge 文档管理、Operation Logs、Usage）：使用 `{{staffToken}}` 或 `{{adminToken}}`
   - Evaluation 与 Knowledge reindex：`ADMIN` 使用 `{{adminToken}}`，内部服务使用 `X-Service-Key: {{serviceKey}}`
   - 两个登录接口无需鉴权
6. 演示账号与数据（`local` profile，`DataSeeder` 初始化）：
   - 客户：`CUST-001`、`CUST-002`，密码 `demo123456`
   - 员工：`staff-agent`（AGENT）、`staff-admin`（ADMIN），密码 `demo123456`
   - 种子订单：`ORD-2026001`..`ORD-2026005`（CUST-001）、`ORD-2026010`（CUST-002）
7. 注意事项：
   - 聊天、退款审批、知识文档等写操作会修改本地内存库，联调前重启应用可恢复初始数据；写操作建议使用唯一数据
   - SSE 接口（`POST /api/v1/chat/stream`、`GET /api/v1/chat/{conversationId}/events`）仅支持手动调试
   - 共享 Apifox 项目中只填写本地演示凭证，不要填入 docker/生产密钥
   - 接口注解以代码为准；`/swagger-ui.html` 可用于核对最新 OpenAPI 输出

## 接口索引

| 模块 | 方法 | 路径 | 文档 |
|---|---|---|---|
| Auth | `POST` | `/api/v1/auth/customer/login` | — |
| Auth | `POST` | `/api/v1/auth/staff/login` | — |
| Auth | `GET` | `/api/v1/auth/staff/me` | — |
| Chat | `POST` | `/api/v1/chat` | [chat-chatAPI.md](chat-chatAPI.md) |
| Chat | `POST` | `/api/v1/chat/stream` | [chat-streamAPI.md](chat-streamAPI.md) |
| Chat | `GET` | `/api/v1/chat/{conversationId}/messages` | [chat-messagesAPI.md](chat-messagesAPI.md) |
| Chat | `GET` | `/api/v1/chat/{conversationId}/events` | — |
| Chat | `DELETE` | `/api/v1/chat/{conversationId}/memory` | [chat-clearMemoryAPI.md](chat-clearMemoryAPI.md) |
| Tickets | `GET` | `/api/v1/tickets` | [tickets-listAPI.md](tickets-listAPI.md) |
| Tickets | `GET` | `/api/v1/tickets/my` | — |
| Tickets | `GET` | `/api/v1/tickets/stats` | [tickets-statsAPI.md](tickets-statsAPI.md) |
| Tickets | `GET` | `/api/v1/tickets/{ticketNo}` | [tickets-detailAPI.md](tickets-detailAPI.md) |
| Tickets | `GET` | `/api/v1/tickets/my/{ticketNo}` | — |
| Tickets | `POST` | `/api/v1/tickets` | [tickets-createAPI.md](tickets-createAPI.md) |
| Tickets | `PATCH` | `/api/v1/tickets/{ticketNo}/status` | [tickets-updateStatusAPI.md](tickets-updateStatusAPI.md) |
| Tickets | `GET` | `/api/v1/tickets/{ticketNo}/traces` | [tickets-tracesAPI.md](tickets-tracesAPI.md) |
| Tickets | `POST` | `/api/v1/tickets/{ticketNo}/takeover` | [tickets-takeoverAPI.md](tickets-takeoverAPI.md) |
| Tickets | `POST` | `/api/v1/tickets/{ticketNo}/messages` | [tickets-humanReplyAPI.md](tickets-humanReplyAPI.md) |
| Tickets | `POST` | `/api/v1/tickets/{ticketNo}/release` | [tickets-releaseAPI.md](tickets-releaseAPI.md) |
| Tickets | `POST` | `/api/v1/tickets/{ticketNo}/force-release` | — |
| Orders | `GET` | `/api/v1/orders/{orderNo}` | [orders-getOrderAPI.md](orders-getOrderAPI.md) |
| Orders | `GET` | `/api/v1/orders/{orderNo}/logistics` | [orders-logisticsAPI.md](orders-logisticsAPI.md) |
| Orders | `GET` | `/api/v1/customers/{customerNo}/orders` | [orders-customerOrdersAPI.md](orders-customerOrdersAPI.md) |
| Approvals | `GET` | `/api/v1/approvals` | [approvals-listAPI.md](approvals-listAPI.md) |
| Approvals | `GET` | `/api/v1/approvals/my` | — |
| Approvals | `GET` | `/api/v1/approvals/{approvalNo}` | [approvals-detailAPI.md](approvals-detailAPI.md) |
| Approvals | `GET` | `/api/v1/approvals/my/{approvalNo}` | — |
| Approvals | `POST` | `/api/v1/approvals/{approvalNo}/decision` | [approvals-decideAPI.md](approvals-decideAPI.md) |
| Knowledge | `POST` | `/api/v1/knowledge/search` | [knowledge-searchAPI.md](knowledge-searchAPI.md) |
| Knowledge | `GET` | `/api/v1/knowledge/documents` | — |
| Knowledge | `GET` | `/api/v1/knowledge/documents/{docKey}` | — |
| Knowledge | `POST` | `/api/v1/knowledge/documents` | — |
| Knowledge | `PUT` | `/api/v1/knowledge/documents/{docKey}` | — |
| Knowledge | `POST` | `/api/v1/knowledge/documents/{docKey}/publish` | — |
| Knowledge | `POST` | `/api/v1/knowledge/documents/{docKey}/archive` | — |
| Knowledge | `POST` | `/api/v1/knowledge/documents/{docKey}/preview` | — |
| Knowledge | `POST` | `/api/v1/knowledge/reindex` | [knowledge-reindexAPI.md](knowledge-reindexAPI.md) |
| Operation Logs | `GET` | `/api/v1/operation-logs` | — |
| Evaluation | `POST` | `/api/v1/evaluation/run` | [evaluation-runAPI.md](evaluation-runAPI.md) |
| Evaluation | `GET` | `/api/v1/evaluation/cases` | — |
| Evaluation | `POST` | `/api/v1/evaluation/cases/from-ticket/{ticketNo}` | — |
| Evaluation | `POST` | `/api/v1/evaluation/cases/from-conversation/{conversationId}` | — |
| Evaluation | `DELETE` | `/api/v1/evaluation/cases/{caseId}` | — |
| Usage | `GET` | `/api/v1/usage/summary` | [usage-summaryAPI.md](usage-summaryAPI.md) |

## 通用错误码

| HTTP | 业务 code | 说明 |
|---|---|---|
| `400` | `40000` | 请求参数不合法 |
| `400` | `40001` | 参数校验失败 |
| `401` | `40100` | 未认证或凭证无效 |
| `403` | `40300` | 无权访问该资源 |
| `404` | `40400` | 资源不存在 |
| `409` | `40900` | 当前状态不允许该操作 |
| `409` | `40901` | 该操作需要人工审批 |
| `429` | `42900` | 对话请求过于频繁 |
| `429` | `42901` | 对话并发数超限 |
| `503` | `50300` | AI 服务暂不可用 |
| `500` | `50000` | 系统内部错误 |
