// SPDX-FileCopyrightText: 2027 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.auth.jwt;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.auth.authentication.TokenCredentials;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

/** Independent RSA issuer for key selection and rotation tests. Only the public key goes on the wire. */
record JwksFixture(String id, KeyPair pair) {
    static JwksFixture create(String id) throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return new JwksFixture(id, generator.generateKeyPair());
    }

    static String document(JsonObject... keys) {
        return new JsonObject().put("keys", new JsonArray(List.of(keys))).encode();
    }

    JsonObject key() {
        RSAPublicKey rsa = (RSAPublicKey) pair.getPublic();
        return new JsonObject()
                .put("kid", id)
                .put("kty", "RSA")
                .put("use", "sig")
                .put("alg", "RS256")
                .put("n", unsigned(rsa.getModulus()))
                .put("e", unsigned(rsa.getPublicExponent()));
    }

    TokenCredentials token() throws GeneralSecurityException {
        return token("https://issuer.example", "orders", 300);
    }

    TokenCredentials token(String issuer, String audience, long lifetimeSeconds) throws GeneralSecurityException {
        JsonObject header = new JsonObject().put("alg", "RS256").put("kid", id);
        JsonObject claims = new JsonObject()
                .put("sub", "shopper")
                .put("iss", issuer)
                .put("aud", audience)
                .put("exp", JwtAuthTestSupport.secondsFromNow(lifetimeSeconds));
        String input = encode(header.encode().getBytes(UTF_8)) + "."
                + encode(claims.encode().getBytes(UTF_8));
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(pair.getPrivate());
        signature.update(input.getBytes(UTF_8));
        return new TokenCredentials(input + "." + encode(signature.sign()));
    }

    private static String unsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        return encode(bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes);
    }

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
