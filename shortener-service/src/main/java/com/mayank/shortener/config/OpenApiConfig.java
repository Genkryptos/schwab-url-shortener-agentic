package com.mayank.shortener.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.info.License;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * OpenAPI document metadata. Per-endpoint request/response examples and the error
 * schema are declared on the controllers; springdoc serves the spec at
 * {@code /v3/api-docs} and Swagger UI at {@code /swagger-ui.html}.
 */
@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI shortenerOpenApi() {
        return new OpenAPI().info(new Info()
                .title("URL Shortener API")
                .version("v1")
                .description("Create short URLs, redirect, fetch click stats, and delete. "
                        + "All errors share a single contract: "
                        + "{timestamp, status, errorCode, message, path}.")
                .license(new License().name("MIT")));
    }
}
