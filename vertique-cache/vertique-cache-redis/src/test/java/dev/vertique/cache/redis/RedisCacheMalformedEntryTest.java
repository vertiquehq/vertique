// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.cache.redis;

import static dev.vertique.cache.redis.RedisTestFixtures.KEY;
import static dev.vertique.cache.redis.RedisTestFixtures.REDIS_CONFIG;
import static dev.vertique.cache.redis.RedisTestFixtures.await;
import static dev.vertique.cache.redis.RedisTestFixtures.cacheConfig;
import static dev.vertique.cache.redis.RedisTestFixtures.get;
import static dev.vertique.cache.redis.RedisTestFixtures.profiles;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.vertique.core.json.JsonCodecException;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Verifies that a malformed stored entry surfaces as the profile's value-free codec failure. */
class RedisCacheMalformedEntryTest {

    @Test
    @DisplayName("a malformed stored entry fails the read with JsonCodecException")
    void malformedEntryFailsWithJsonCodecException() {
        // Given a stored entry that is truncated JSON
        RedisTestFixtures.InMemoryRedisCommandClient commands = new RedisTestFixtures.InMemoryRedisCommandClient();
        String generationKey = RedisCacheKey.generation(KEY.region(), REDIS_CONFIG, cacheConfig());
        String entryKey = RedisCacheKey.entry(KEY, "generation-1", REDIS_CONFIG, cacheConfig());
        commands.values.put(generationKey, "generation-1");
        commands.values.put(entryKey, "{\"itemName\":");
        RedisCacheStore store =
                RedisTestFixtures.store(commands, cacheConfig(), profiles("system", new ObjectMapper()));

        // When the entry is read
        ExecutionException failure = assertThrows(ExecutionException.class, () -> await(get(store, KEY, Rec.class)));

        // Then the future fails with the value-free codec exception
        JsonCodecException codec = assertInstanceOf(JsonCodecException.class, failure.getCause());
        assertEquals("JSON decoding failed", codec.getMessage());
    }

    record Rec(String itemName) {}
}
