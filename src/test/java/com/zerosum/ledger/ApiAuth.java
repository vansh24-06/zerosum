package com.zerosum.ledger;

import com.jayway.jsonpath.JsonPath;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Real sign-up and login through the HTTP API, so API tests carry genuine signed tokens. */
public final class ApiAuth {

    /** Created at startup from src/test/resources/config/application.yaml. */
    public static final String ADMIN = "admin";
    public static final String ADMIN_PASSWORD = "admin-test-password";

    private ApiAuth() {
    }

    public record TestUser(long id, String username, String token) {
        public RequestPostProcessor bearer() {
            return ApiAuth.bearer(token);
        }
    }

    public static TestUser newUser(MockMvc mvc) throws Exception {
        String username = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String password = "password-" + username;
        long id = register(mvc, username, password);
        return new TestUser(id, username, login(mvc, username, password));
    }

    public static long register(MockMvc mvc, String username, String password) throws Exception {
        String json = mvc.perform(post("/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(credentials(username, password)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(json, "$.id")).longValue();
    }

    public static String login(MockMvc mvc, String username, String password) throws Exception {
        String json = mvc.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(credentials(username, password)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(json, "$.accessToken");
    }

    public static RequestPostProcessor admin(MockMvc mvc) throws Exception {
        return bearer(login(mvc, ADMIN, ADMIN_PASSWORD));
    }

    /** Adds {@code Authorization: Bearer <token>} to a MockMvc request. */
    public static RequestPostProcessor bearer(String token) {
        return request -> {
            request.addHeader("Authorization", "Bearer " + token);
            return request;
        };
    }

    public static String credentials(String username, String password) {
        return """
                {"username": "%s", "password": "%s"}""".formatted(username, password);
    }
}
