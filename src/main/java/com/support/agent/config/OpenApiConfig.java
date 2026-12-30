package com.support.agent.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Contact;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.tags.Tag;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OpenApiConfig {

    private static final String API_DESCRIPTION = """
            多 Agent 智能客服 / 工单系统 API。

            ## 统一约定
            - 基础路径：`/api/v1`
            - 响应包裹：`{ "code": 0, "message": "ok", "data": ..., "traceId": "...", "timestamp": "..." }`
            - 成功时 HTTP 200、业务码 `code=0`；创建工单和反馈案例时 `message="created"`
            - 全局 Jackson `non_null`：值为 `null` 的字段不会出现在 JSON 中
            - 时间均为 ISO-8601 UTC，例如 `2026-12-24T08:00:00Z`

            ## 认证方式
            - `Authorization: Bearer <accessToken>`：客户/员工通过登录接口获取 JWT（`local` profile 演示账号：客户 `CUST-001`/`CUST-002`，员工 `staff-agent`/`staff-admin`，密码 `demo123456`）
            - `X-API-Key: <key>`：静态 API Key（`CUSTOMER` 角色不会由 API Key 授予）
            - `X-Service-Key: <key>`：内部服务调用
            - 客户接口的 `customerNo` 仅从已认证的客户 token 解析；员工/服务调用需显式传入 `customerNo`

            ## 通用错误码
            | HTTP | 业务 code | 说明 |
            |---|---|---|
            | 400 | 40000 | 请求参数不合法 |
            | 400 | 40001 | 参数校验失败 |
            | 401 | 40100 | 未认证或凭证无效 |
            | 403 | 40300 | 无权访问该资源 |
            | 404 | 40400 | 资源不存在 |
            | 409 | 40900 | 当前状态不允许该操作 |
            | 409 | 40901 | 该操作需要人工审批 |
            | 429 | 42900 | 对话请求过于频繁 |
            | 429 | 42901 | 对话并发数超限 |
            | 503 | 50300 | AI 服务暂不可用 |
            | 500 | 50000 | 系统内部错误 |
            """;

    @Bean
    public OpenAPI customerSupportOpenApi() {
        return new OpenAPI()
                .info(new Info()
                        .title("Customer Support Agent API")
                        .version("0.1.0")
                        .description(API_DESCRIPTION)
                        .contact(new Contact().name("Platform Team")))
                .tags(List.of(
                        new Tag().name("Auth").description("客户与员工登录"),
                        new Tag().name("Chat").description("多轮对话入口"),
                        new Tag().name("Tickets").description("工单查询与人工处理"),
                        new Tag().name("Approvals").description("敏感操作人工审批"),
                        new Tag().name("Orders").description("订单与物流查询（演示业务数据）"),
                        new Tag().name("Knowledge").description("知识库检索、文档运营与向量索引"),
                        new Tag().name("Operation Logs").description("操作审计日志"),
                        new Tag().name("Evaluation").description("评估集回归与线上失败案例回流"),
                        new Tag().name("Usage").description("Token 消耗与成本统计")))
                .components(new Components()
                        .addSecuritySchemes("bearerAuth", new SecurityScheme()
                                .type(SecurityScheme.Type.HTTP)
                                .scheme("bearer")
                                .bearerFormat("JWT")
                                .description("客户/员工登录后获取的 JWT accessToken"))
                        .addSecuritySchemes("apiKey", new SecurityScheme()
                                .type(SecurityScheme.Type.APIKEY)
                                .in(SecurityScheme.In.HEADER)
                                .name("X-API-Key")
                                .description("静态 API Key（不授予 CUSTOMER 角色）"))
                        .addSecuritySchemes("serviceKey", new SecurityScheme()
                                .type(SecurityScheme.Type.APIKEY)
                                .in(SecurityScheme.In.HEADER)
                                .name("X-Service-Key")
                                .description("内部服务调用凭证")))
                .addSecurityItem(new SecurityRequirement().addList("bearerAuth"))
                .addSecurityItem(new SecurityRequirement().addList("apiKey"))
                .addSecurityItem(new SecurityRequirement().addList("serviceKey"));
    }
}
