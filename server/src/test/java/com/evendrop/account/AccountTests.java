package com.evendrop.account;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;

import com.evendrop.TestServices;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

@Import(TestServices.class)
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class AccountTests {

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;

    private final String email = UUID.randomUUID() + "@example.com";
    private RestClient app;

    @BeforeEach
    void connect() {
        app = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { }).build();
    }

    @Test
    void signingUpSignsYouIn() {
        ResponseEntity<Map> created = post("/api/accounts", email, "correct horse");
        String cookie = created.getHeaders().getFirst("Set-Cookie");

        assertThat(created.getStatusCode().value()).isEqualTo(201);
        assertThat(cookie).contains("HttpOnly").contains("SameSite=Lax");
        assertThat(session(HttpMethod.GET, cookie).getBody()).isEqualTo(created.getBody());
        assertThat(jdbc.sql("select password_hash from accounts where email = :email").param("email", email)
                .query(String.class).single()).startsWith("$argon2id$").doesNotContain("correct horse");
    }

    @Test
    void oneAccountPerEmailWhateverTheCase() {
        post("/api/accounts", email, "correct horse");

        assertThat(post("/api/accounts", email.toUpperCase(), "another one").getStatusCode().value()).isEqualTo(409);
    }

    @Test
    void theWrongPasswordIsRefused() {
        post("/api/accounts", email, "correct horse");

        assertThat(post("/api/session", email, "wrong horse").getStatusCode().value()).isEqualTo(401);
        assertThat(post("/api/session", "nobody-" + email, "wrong horse").getStatusCode().value()).isEqualTo(401);
        assertThat(post("/api/session", email, "correct horse").getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void signingOutEndsTheSessionEverywhere() {
        String cookie = post("/api/accounts", email, "correct horse").getHeaders().getFirst("Set-Cookie");
        session(HttpMethod.GET, cookie); // now Redis has a copy too

        session(HttpMethod.DELETE, cookie);

        assertThat(session(HttpMethod.GET, cookie).getStatusCode().value()).isEqualTo(401);
    }

    private ResponseEntity<Map> post(String path, String email, String password) {
        return app.post().uri(path).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("email", email, "password", password))
                .retrieve().toEntity(Map.class);
    }

    private ResponseEntity<Map> session(HttpMethod method, String cookie) {
        return app.method(method).uri("/api/session").header("Cookie", cookie.split(";")[0])
                .retrieve().toEntity(Map.class);
    }
}
