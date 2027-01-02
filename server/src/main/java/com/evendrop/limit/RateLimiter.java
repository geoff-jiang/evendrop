package com.evendrop.limit;

import java.io.IOException;
import java.util.List;

import com.evendrop.EvendropProperties;
import com.evendrop.RedisSupport;
import com.evendrop.account.Sessions;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Gives every address and account a bucket of tokens that refills at a steady rate. A request takes one
 * token, and an empty bucket means 429. The buckets are in Redis, so all servers share them.
 */
@Configuration
class RateLimiter implements HandlerInterceptor, WebMvcConfigurer {

    /** Redis runs a script as one step, so two requests can't both take the last token. */
    private static final RedisScript<Long> TAKE_TOKEN = RedisScript.of("""
            local rate = tonumber(ARGV[1])
            local size = rate * 2
            local time = redis.call('TIME')
            local now = time[1] + time[2] / 1000000
            local bucket = redis.call('HMGET', KEYS[1], 'tokens', 'at')
            local tokens = tonumber(bucket[1]) or size
            tokens = math.min(size, tokens + (now - (tonumber(bucket[2]) or now)) * rate)
            local allowed = tokens >= 1
            if allowed then tokens = tokens - 1 end
            redis.call('HSET', KEYS[1], 'tokens', tokens, 'at', string.format('%.6f', now))
            redis.call('EXPIRE', KEYS[1], 60)
            return allowed and 1 or 0
            """, Long.class);

    private final RedisSupport redis;
    private final Sessions sessions;
    private final EvendropProperties.RateLimit limits;

    RateLimiter(RedisSupport redis, Sessions sessions, EvendropProperties properties) {
        this.redis = redis;
        this.sessions = sessions;
        this.limits = properties.rateLimit();
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // Stripe proves who it is with a signature, and losing its events would lose sales.
        registry.addInterceptor(this).addPathPatterns("/api/**").excludePathPatterns("/api/stripe/events");
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        if (allowed(request)) {
            return true;
        }
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setHeader("Retry-After", "1");
        response.setContentType("application/json");
        response.getWriter().write("{\"error\":\"too_many_requests\"}");
        return false;
    }

    private boolean allowed(HttpServletRequest request) {
        String address = request.getRemoteAddr();
        if (!take("address:" + address, limits.perAddress())) {
            return false;
        }
        if (request.getMethod().equals("POST")
                && (request.getRequestURI().equals("/api/session") || request.getRequestURI().equals("/api/accounts"))) {
            return take("sign-in:" + address, limits.signInPerAddress());
        }
        return sessions.account(request).map(id -> take("account:" + id, limits.perAccount())).orElse(true);
    }

    /** If Redis is down, requests go through. A sale without limits beats no sale. */
    private boolean take(String who, double rate) {
        return redis.ask(r -> r.execute(TAKE_TOKEN, List.of("limit:" + who), String.valueOf(rate)))
                .map(answer -> answer == 1).orElse(true);
    }
}
