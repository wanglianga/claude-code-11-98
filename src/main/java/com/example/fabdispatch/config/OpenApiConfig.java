package com.example.fabdispatch.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI fabDispatchOpenApi() {
        return new OpenAPI()
                .info(new Info()
                        .title("晶圆批次派工与开炉执行服务 API")
                        .version("1.0.0")
                        .description("试排 → 确认 → 设备领取 → 开工回执 → 完工回执 的全边界接口；"
                                + "含质量处置、维护窗、占用/履历/订单进度/异常待办查询。"
                                + "先调 /api/auth/login 取 token，点 Authorize 输入 Bearer token。"))
                .components(new Components().addSecuritySchemes("bearer-jwt",
                        new SecurityScheme()
                                .type(SecurityScheme.Type.HTTP)
                                .scheme("bearer")
                                .bearerFormat("opaque-token")))
                .addSecurityItem(new SecurityRequirement().addList("bearer-jwt"));
    }
}
