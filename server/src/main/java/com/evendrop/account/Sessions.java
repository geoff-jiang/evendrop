package com.evendrop.account;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

import com.evendrop.RedisSupport;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.util.WebUtils;

/** Postgres holds every session. Redis keeps copies, so that most requests never ask Postgres who is calling. */
@Component
public class Sessions {

    public static final String COOKIE = "session";
    static final Duration LIFETIME = Duration.ofDays(7);
    private static final Duration CACHED_FOR = Duration.ofMinutes(10);
    private static final String SEEN = Sessions.class.getName();

    private final JdbcClient jdbc;
    private final RedisSupport redis;
    private final SecureRandom random = new SecureRandom();

    Sessions(JdbcClient jdbc, RedisSupport redis) {
        this.jdbc = jdbc;
        this.redis = redis;
    }

    /** Returns the new session's token. Only the browser keeps it. */
    public String start(UUID accountId) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        jdbc.sql("""
                insert into sessions (token_hash, account_id, expires_at)
                values (:hash, :account, now() + :seconds * interval '1 second')
                """)
                .param("hash", hash(token)).param("account", accountId).param("seconds", LIFETIME.toSeconds())
                .update();
        return token;
    }

    /** Who sent this request, looked up at most once per request. */
    public Optional<UUID> account(HttpServletRequest request) {
        if (request.getAttribute(SEEN) instanceof Optional<?> seen) {
            return seen.map(UUID.class::cast);
        }
        Cookie cookie = WebUtils.getCookie(request, COOKIE);
        Optional<UUID> account = cookie == null ? Optional.empty() : account(cookie.getValue());
        request.setAttribute(SEEN, account);
        return account;
    }

    private Optional<UUID> account(String token) {
        byte[] hash = hash(token);
        String key = cacheKey(hash);
        Optional<UUID> cached = redis.ask(r -> r.opsForValue().get(key)).map(UUID::fromString);
        if (cached.isPresent()) {
            return cached;
        }
        Optional<UUID> stored = jdbc.sql("select account_id from sessions where token_hash = :hash and expires_at > now()")
                .param("hash", hash)
                .query(UUID.class)
                .optional();
        stored.ifPresent(id -> redis.tell(r -> r.opsForValue().set(key, id.toString(), CACHED_FOR)));
        return stored;
    }

    void end(HttpServletRequest request) {
        Cookie cookie = WebUtils.getCookie(request, COOKIE);
        if (cookie != null) {
            byte[] hash = hash(cookie.getValue());
            jdbc.sql("delete from sessions where token_hash = :hash").param("hash", hash).update();
            redis.tell(r -> r.delete(cacheKey(hash)));
        }
    }

    private static String cacheKey(byte[] hash) {
        return "session:" + HexFormat.of().formatHex(hash);
    }

    private static byte[] hash(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
