package com.evendrop.queue;

import java.time.Duration;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.evendrop.RedisSupport;
import org.springframework.data.redis.core.DefaultTypedTuple;
import org.springframework.data.redis.core.ZSetOperations.TypedTuple;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * A copy of who is waiting, in a Redis sorted set that can tell a position without counting rows. It is
 * rebuilt from Postgres every 30 seconds, and within a second of being lost.
 */
@Component
class LiveQueue {

    /** Starting a new set with one late arrival would show them at the front. */
    private static final RedisScript<Long> ADD_IF_BUILT = RedisScript.of("""
            if redis.call('EXISTS', KEYS[1]) == 0 then return 0 end
            return redis.call('ZADD', KEYS[1], ARGV[1], ARGV[2])
            """, Long.class);
    private static final Duration REBUILD_AFTER = Duration.ofSeconds(30);

    private final RedisSupport redis;
    private final EntryRepository entries;

    LiveQueue(RedisSupport redis, EntryRepository entries) {
        this.redis = redis;
        this.entries = entries;
    }

    /** 1 for the front of the queue, or empty if Redis doesn't know. */
    OptionalLong position(UUID dropId, UUID accountId) {
        return redis.ask(r -> r.opsForZSet().rank(key(dropId), accountId.toString()))
                .map(ahead -> OptionalLong.of(ahead + 1)).orElse(OptionalLong.empty());
    }

    void add(UUID dropId, UUID accountId, long place) {
        redis.tell(r -> r.execute(ADD_IF_BUILT, List.of(key(dropId)), String.valueOf(place), accountId.toString()));
    }

    void remove(UUID dropId, List<UUID> accountIds) {
        if (!accountIds.isEmpty()) {
            redis.tell(r -> r.opsForZSet().remove(key(dropId), accountIds.stream().map(UUID::toString).toArray()));
        }
    }

    /** The marker expires, or disappears along with everything else. Whichever server sets it again does the work. */
    void rebuildIfNeeded(UUID dropId) {
        String marker = key(dropId) + ":built";
        boolean mine = redis.ask(r -> r.opsForValue().setIfAbsent(marker, "1", REBUILD_AFTER)).orElse(false);
        if (mine) {
            try {
                rebuild(dropId);
            } catch (RuntimeException e) {
                redis.tell(r -> r.delete(marker));
                throw e;
            }
        }
    }

    private void rebuild(UUID dropId) {
        Set<TypedTuple<String>> waiting = entries.waiting(dropId).stream()
                .map(entry -> new DefaultTypedTuple<>(entry.accountId().toString(), (double) entry.place()))
                .collect(Collectors.toSet());
        String fresh = key(dropId) + ":fresh";
        redis.tell(r -> {
            r.delete(fresh);
            if (waiting.isEmpty()) {
                r.delete(key(dropId));
            } else {
                r.opsForZSet().add(fresh, waiting);
                r.rename(fresh, key(dropId)); // readers see the old queue or the new one, never half of it
            }
        });
    }

    void forget(UUID dropId) {
        redis.tell(r -> r.delete(List.of(key(dropId), key(dropId) + ":built")));
    }

    private static String key(UUID dropId) {
        return "queue:" + dropId;
    }
}
