package com.evendrop.account;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
class AccountController {

    record Credentials(@NotBlank @Email @Size(max = 254) String email, @NotBlank @Size(min = 8, max = 128) String password) {
    }

    private record Stored(UUID id, String passwordHash) {
    }

    private final JdbcClient jdbc;
    private final Sessions sessions;
    // OWASP's recommended Argon2id settings: 16-byte salt, 32-byte hash, 1 thread, 19 MiB, 2 passes.
    private final PasswordEncoder passwords = new Argon2PasswordEncoder(16, 32, 1, 19_456, 2);
    private final String nobody = passwords.encode("nobody's password");

    AccountController(JdbcClient jdbc, Sessions sessions) {
        this.jdbc = jdbc;
        this.sessions = sessions;
    }

    @PostMapping("/accounts")
    ResponseEntity<?> signUp(@Valid @RequestBody Credentials request, HttpServletRequest http) {
        UUID id = UUID.randomUUID();
        int added = jdbc.sql("""
                insert into accounts (id, email, password_hash) values (:id, :email, :hash)
                on conflict do nothing
                """)
                .param("id", id).param("email", request.email()).param("hash", passwords.encode(request.password()))
                .update();
        if (added == 0) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "email_taken"));
        }
        return signedIn(HttpStatus.CREATED, id, http);
    }

    @PostMapping("/session")
    ResponseEntity<?> signIn(@Valid @RequestBody Credentials request, HttpServletRequest http) {
        Optional<Stored> account = jdbc.sql("select id, password_hash from accounts where lower(email) = lower(:email)")
                .param("email", request.email())
                .query(Stored.class)
                .optional();
        // Do the same work for unknown emails, so the response time doesn't show which ones exist.
        boolean matches = passwords.matches(request.password(), account.map(Stored::passwordHash).orElse(nobody));
        if (account.isEmpty() || !matches) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "wrong_email_or_password"));
        }
        return signedIn(HttpStatus.OK, account.get().id(), http);
    }

    @DeleteMapping("/session")
    ResponseEntity<Void> signOut(HttpServletRequest http) {
        sessions.end(http);
        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, cookie("", http).maxAge(0).build().toString())
                .build();
    }

    @GetMapping("/session")
    Map<String, UUID> whoAmI(@SignedIn UUID accountId) {
        return Map.of("accountId", accountId);
    }

    private ResponseEntity<?> signedIn(HttpStatus status, UUID accountId, HttpServletRequest http) {
        String cookie = cookie(sessions.start(accountId), http).maxAge(Sessions.LIFETIME).build().toString();
        return ResponseEntity.status(status)
                .header(HttpHeaders.SET_COOKIE, cookie)
                .body(Map.of("accountId", accountId));
    }

    /** Scripts can't read the cookie, and other sites can't make a browser send it with a POST. */
    private static ResponseCookie.ResponseCookieBuilder cookie(String value, HttpServletRequest http) {
        return ResponseCookie.from(Sessions.COOKIE, value)
                .httpOnly(true).secure(http.isSecure()).sameSite("Lax").path("/");
    }
}
