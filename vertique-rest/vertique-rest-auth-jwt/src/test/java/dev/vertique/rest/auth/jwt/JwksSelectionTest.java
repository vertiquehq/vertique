// SPDX-FileCopyrightText: 2027 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.auth.jwt;

import static dev.vertique.rest.auth.jwt.JwksFixture.document;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.auth.jwt.JWTAuth;
import io.vertx.junit5.VertxExtension;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/** Verifies the explicit factory's selection policy using real signed tokens and local JWKS files. */
@ExtendWith(VertxExtension.class)
class JwksSelectionTest {
    private static JwksFixture signing;
    private static JwksFixture other;

    @BeforeAll
    static void keys() throws GeneralSecurityException {
        signing = JwksFixture.create("signing");
        other = JwksFixture.create("other");
    }

    @Test
    @DisplayName("An RSA-OAEP encryption key does not prevent verification with the adjacent RS256 key")
    void mixedKeySet(Vertx vertx, @TempDir Path directory) throws Exception {
        JsonObject verifier = signing.key().put("key_ops", new JsonArray().add("verify"));
        verifier.remove("use");
        Path file = Files.writeString(
                directory.resolve("mixed.json"),
                document(other.key().put("use", "enc").put("alg", "RSA-OAEP"), verifier));
        JWTAuth auth = JwtAuthFactory.fromJwks(vertx, file.toString());
        assertEquals(
                "shopper",
                auth.authenticate(signing.token())
                        .toCompletionStage()
                        .toCompletableFuture()
                        .get(5, TimeUnit.SECONDS)
                        .principal()
                        .getString("sub"));
    }

    @Test
    @DisplayName("A signing-capable key excluded by its use or operations cannot authenticate even in a valid set")
    void excludedKeysNeverVerify(Vertx vertx, @TempDir Path directory) throws Exception {
        Path file = directory.resolve("keys.json");
        for (JsonObject excluded : List.of(
                other.key().put("use", "enc"),
                other.key().put("key_ops", new JsonArray().add("sign")),
                other.key().put("key_ops", new JsonArray()))) {
            Files.writeString(file, document(signing.key(), excluded));
            JWTAuth auth = JwtAuthFactory.fromJwks(vertx, file.toString());
            auth.authenticate(signing.token())
                    .toCompletionStage()
                    .toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);
            var rejected = auth.authenticate(other.token()).toCompletionStage().toCompletableFuture();
            assertThrows(ExecutionException.class, () -> rejected.get(5, TimeUnit.SECONDS));

            Files.writeString(file, document(excluded));
            assertThrows(IllegalArgumentException.class, () -> JwtAuthFactory.fromJwks(vertx, file.toString()));
        }
    }

    @Test
    @DisplayName("A nonempty key set with no usable public key fails at construction")
    void noUsableVerifier(Vertx vertx, @TempDir Path directory) throws Exception {
        Path file = directory.resolve("invalid.json");
        for (JsonObject key : List.of(
                signing.key().put("alg", "RSA-OAEP"),
                signing.key().put("kty", "unsupported"),
                signing.key().put("n", "!!!"),
                signing.key().put("use", "enc").put("alg", "RSA-OAEP"))) {
            Files.writeString(file, document(key));
            assertThrows(IllegalArgumentException.class, () -> JwtAuthFactory.fromJwks(vertx, file.toString()));
        }
    }
}
