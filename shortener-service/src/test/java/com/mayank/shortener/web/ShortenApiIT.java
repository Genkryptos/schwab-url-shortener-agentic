package com.mayank.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mayank.shortener.domain.ManagementToken;
import com.mayank.shortener.domain.Url;
import com.mayank.shortener.repository.UrlEntity;
import com.mayank.shortener.repository.UrlRepository;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Integration tests for the HTTP API against a real PostgreSQL. Exercises the
 * full web → service → repository → DB path.
 */
@SpringBootTest(properties = {
        "spring.autoconfigure.exclude="
                + "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,"
                + "org.springframework.boot.autoconfigure.data.redis.RedisReactiveAutoConfiguration",
        // These tests issue many POSTs and aren't about rate limiting; disable it
        // so the shared per-IP bucket doesn't bleed across cases (covered in RateLimitIT).
        "shortener.rate-limit.enabled=false"})
@AutoConfigureMockMvc
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class ShortenApiIT {

    private static final String MGMT_HEADER = "X-Management-Token";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UrlRepository repository;

    @Autowired
    private com.mayank.shortener.repository.UrlWriter writer;

    @BeforeEach
    void cleanUp() {
        repository.deleteAll();
    }

    @Test
    void happyPath_createsShortUrlReturns201() throws Exception {
        mockMvc.perform(post("/api/v1/shorten")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/page\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.shortCode").isNotEmpty())
                .andExpect(jsonPath("$.originalUrl").value("https://example.com/page"))
                .andExpect(jsonPath("$.shortUrl").value(org.hamcrest.Matchers.startsWith("http://localhost:8080/")));
    }

    @Test
    void idempotentCreate_returnsSameCode_andNoDuplicateRow() throws Exception {
        String body = "{\"url\":\"https://example.com/dup\"}";

        String firstCode = createAndReadCode(body, status().isCreated());
        // Second identical create: idempotent hit → 200 with the same code.
        String secondCode = createAndReadCode(body, status().isOk());

        assertThat(secondCode).isEqualTo(firstCode);
        assertThat(repository.count()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://localhost/admin",
            "http://127.0.0.1/",
            "http://10.0.0.1/",
            "http://172.16.0.1/",
            "http://192.168.1.1/",
            "http://169.254.169.254/latest/meta-data",
            "http://[::1]/",
            "http://service.internal/",
    })
    void rejectsEachSsrfClass_with400UnsafeUrl(String url) throws Exception {
        mockMvc.perform(post("/api/v1/shorten")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new CreateShortUrlRequest(url, null, null))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("UNSAFE_URL"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://example.com", "file:///etc/passwd", "javascript:alert(1)"})
    void rejectsNonHttpSchemes_with400InvalidUrl(String url) throws Exception {
        mockMvc.perform(post("/api/v1/shorten")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new CreateShortUrlRequest(url, null, null))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("INVALID_URL"));
    }

    @Test
    void redirect_issues302WithLocation() throws Exception {
        String code = createAndReadCode("{\"url\":\"https://example.com/target\"}", status().isCreated());

        mockMvc.perform(get("/" + code))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "https://example.com/target"));
    }

    @Test
    void unknownCode_returns404() throws Exception {
        mockMvc.perform(get("/doesnotexist"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("NOT_FOUND"));
    }

    @Test
    void softDelete_withToken_stopsRedirecting_withGone() throws Exception {
        JsonNode created = createJson("{\"url\":\"https://example.com/delete-me\"}");
        String code = created.get("shortCode").asText();
        String token = created.get("managementToken").asText();
        mockMvc.perform(get("/" + code)).andExpect(status().isFound());

        mockMvc.perform(delete("/api/v1/urls/" + code).header(MGMT_HEADER, token))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/" + code))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.errorCode").value("GONE"));
    }

    @Test
    void create_returnsManagementToken_onCreate_omittedOnIdempotentHit() throws Exception {
        String body = "{\"url\":\"https://example.com/token-once\"}";
        mockMvc.perform(post("/api/v1/shorten").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.managementToken").isNotEmpty());
        // Idempotent hit returns the existing row and must NOT leak a token.
        mockMvc.perform(post("/api/v1/shorten").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.managementToken").doesNotExist());
    }

    @Test
    void delete_withoutToken_returns401_andLinkStaysActive() throws Exception {
        String code = createJson("{\"url\":\"https://example.com/keep\"}").get("shortCode").asText();

        mockMvc.perform(delete("/api/v1/urls/" + code))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.errorCode").value("UNAUTHORIZED"));

        mockMvc.perform(get("/" + code)).andExpect(status().isFound()); // still active
    }

    @Test
    void delete_withWrongToken_returns403_andLinkStaysActive() throws Exception {
        String code = createJson("{\"url\":\"https://example.com/keep2\"}").get("shortCode").asText();

        mockMvc.perform(delete("/api/v1/urls/" + code).header(MGMT_HEADER, "not-the-real-token"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("FORBIDDEN"));

        mockMvc.perform(get("/" + code)).andExpect(status().isFound()); // still active
    }

    @Test
    void stats_requireManagementToken() throws Exception {
        JsonNode created = createJson("{\"url\":\"https://example.com/stats-gated\"}");
        String code = created.get("shortCode").asText();
        String token = created.get("managementToken").asText();

        mockMvc.perform(get("/api/v1/urls/" + code + "/stats"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/urls/" + code + "/stats").header(MGMT_HEADER, "wrong"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/urls/" + code + "/stats").header(MGMT_HEADER, token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.clickCount").value(0));
    }

    @Test
    void managementToken_storedAsHashOnly_andNeverLogged(CapturedOutput output) throws Exception {
        JsonNode created = createJson("{\"url\":\"https://example.com/secret\"}");
        String code = created.get("shortCode").asText();
        String token = created.get("managementToken").asText();

        UrlEntity row = repository.findByShortCode(code).orElseThrow();
        // only the hash is stored — never the plaintext
        assertThat(row.getManagementTokenHash()).isNotNull().isNotEqualTo(token)
                .isEqualTo(ManagementToken.hash(token));
        // plaintext never reaches the logs
        assertThat(output.getAll()).doesNotContain(token);
    }

    @Test
    void deleteUnknownCode_returns404() throws Exception {
        mockMvc.perform(delete("/api/v1/urls/missing7"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("NOT_FOUND"));
    }

    @Test
    void expiredCode_returns410_distinctFrom404() throws Exception {
        Instant past = Instant.now().minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS);
        Url expired = Url.reconstitute(null, "https://example.com/old", "expired1",
                past.minus(1, ChronoUnit.DAYS), past, true, 0L);
        writer.insert(UrlEntity.fromDomain(expired));

        mockMvc.perform(get("/expired1"))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.errorCode").value("GONE"));
    }

    @Test
    void inactiveCode_returns410() throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Url inactive = Url.reconstitute(null, "https://example.com/disabled", "disabled1", now, null, false, 0L);
        writer.insert(UrlEntity.fromDomain(inactive));

        mockMvc.perform(get("/disabled1"))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.errorCode").value("GONE"));
    }

    @Test
    void errorContract_hasStableShape_andNoStackTrace() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/shorten")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"http://127.0.0.1/\"}"))
                .andExpect(status().isBadRequest())
                .andReturn();

        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        assertThat(body.hasNonNull("timestamp")).isTrue();
        assertThat(body.get("status").asInt()).isEqualTo(400);
        assertThat(body.get("errorCode").asText()).isEqualTo("UNSAFE_URL");
        assertThat(body.hasNonNull("message")).isTrue();
        assertThat(body.get("path").asText()).isEqualTo("/api/v1/shorten");
        // Exactly the five contract fields — nothing leaked (no stack trace/exception type).
        assertThat(body.fieldNames()).toIterable()
                .containsExactlyInAnyOrder("timestamp", "status", "errorCode", "message", "path");
    }

    private String createAndReadCode(String requestBody,
                                     org.springframework.test.web.servlet.ResultMatcher expectedStatus)
            throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/shorten")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody))
                .andExpect(expectedStatus)
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("shortCode").asText();
    }

    /** Create (expecting 201) and return the full response JSON, including the management token. */
    private JsonNode createJson(String requestBody) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/shorten")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }
}
