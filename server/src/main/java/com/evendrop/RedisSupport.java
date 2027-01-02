package com.evendrop;

import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;

import io.lettuce.core.ClientOptions.DisconnectedBehavior;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientOptionsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Nothing in Redis is the only copy. When Redis fails, callers get an empty answer and ask Postgres instead.
 */
@Component
public class RedisSupport {

    private static final Logger log = LoggerFactory.getLogger(RedisSupport.class);

    private final StringRedisTemplate redis;

    RedisSupport(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** Empty if Redis has no answer or can't be reached. */
    public <T> Optional<T> ask(Function<StringRedisTemplate, T> question) {
        try {
            return Optional.ofNullable(question.apply(redis));
        } catch (DataAccessException e) {
            log.debug("Redis is unavailable: {}", e.toString());
            return Optional.empty();
        }
    }

    public void tell(Consumer<StringRedisTemplate> command) {
        ask(r -> {
            command.accept(r);
            return null;
        });
    }

    @Configuration
    static class FailFast {

        /** While Redis is down, fail at once instead of making every request wait for it. */
        @Bean
        LettuceClientOptionsBuilderCustomizer rejectWhileDisconnected() {
            return options -> options.disconnectedBehavior(DisconnectedBehavior.REJECT_COMMANDS);
        }
    }
}
