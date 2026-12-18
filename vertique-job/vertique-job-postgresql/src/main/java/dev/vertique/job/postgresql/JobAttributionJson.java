// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import dev.vertique.job.JobAttribution;
import dev.vertique.security.PrincipalType;
import dev.vertique.security.authz.PrincipalKey;
import io.vertx.core.json.JsonObject;
import jakarta.annotation.Nullable;

/** The persisted attribution shape is independent of application JSON configuration. */
final class JobAttributionJson {

    private JobAttributionJson() {}

    static @Nullable JsonObject encode(@Nullable JobAttribution attribution) {
        if (attribution == null) {
            return null;
        }
        JsonObject json = new JsonObject().put("kind", attribution.kind().name());
        if (attribution.actor() != null) {
            json.put("actor", principal(attribution.actor()));
        }
        if (attribution.subject() != null) {
            json.put("subject", principal(attribution.subject()));
        }
        return json;
    }

    static @Nullable JobAttribution decode(@Nullable JsonObject json) {
        if (json == null) {
            return null;
        }
        return new JobAttribution(
                JobAttribution.Kind.valueOf(json.getString("kind")),
                key(json.getJsonObject("actor")),
                key(json.getJsonObject("subject")));
    }

    private static JsonObject principal(PrincipalKey key) {
        return new JsonObject().put("type", key.type().name()).put("id", key.id());
    }

    private static @Nullable PrincipalKey key(@Nullable JsonObject json) {
        return json == null
                ? null
                : new PrincipalKey(PrincipalType.valueOf(json.getString("type")), json.getString("id"));
    }
}
