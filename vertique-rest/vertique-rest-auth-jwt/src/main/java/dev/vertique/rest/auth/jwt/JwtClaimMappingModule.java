// SPDX-FileCopyrightText: 2027 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.auth.jwt;

import dagger.Module;
import dagger.Provides;
import dev.vertique.core.VertxConfig;
import dev.vertique.core.config.ConfigParser;
import dev.vertique.core.config.JsonConfigPaths;
import dev.vertique.core.exception.ConfigurationException;
import dev.vertique.rest.security.SecurityClaimMapper;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Singleton;
import java.util.Set;

/**
 * Opt-in replacement for the REST security pipeline's default {@link SecurityClaimMapper}.
 * Include alongside {@link JwtAuthModule} when the application uses the same claim conventions
 * for all authenticated principals. Do not bind a second mapper.
 *
 * <p>Each of {@code jwt.claims.roles}, {@code groups}, {@code scopes} and {@code permissions}
 * selects one dotted path through object members. Only scopes accept a space-delimited string.
 * Set {@code roleSource} or {@code groupSource} to label the corresponding authorities.
 * The keys of {@code attributes} are literal output names, and the values are paths to strings.
 * Omitted mappings yield no grants or attributes.
 */
@Module
public abstract class JwtClaimMappingModule {
    private static final Set<String> FIELDS =
            Set.of("roles", "groups", "scopes", "permissions", "roleSource", "groupSource");

    @Provides
    @Singleton
    static SecurityClaimMapper mapper(@VertxConfig JsonObject config, ConfigParser parser) {
        JsonObject section = JsonConfigPaths.navigateObject(config, "jwt", "claims");
        // The shared config parser normally coerces scalars and ignores unknown keys. Neither
        // is appropriate when a configuration entry chooses which claim can grant access.
        for (String key : section.fieldNames()) {
            if ("attributes".equals(key)) {
                JsonObject attributes = JsonConfigPaths.navigateObject(config, "jwt", "claims", "attributes");
                for (String name : attributes.fieldNames()) {
                    if (name.isBlank() || !(attributes.getValue(name) instanceof String)) {
                        throw new ConfigurationException("jwt.claims.attributes requires named string paths");
                    }
                }
            } else if (!FIELDS.contains(key) || !(section.getValue(key) instanceof String)) {
                throw new ConfigurationException("jwt.claims." + key + " must be a supported string setting");
            }
        }
        return parser.parse(section, JwtClaimMappingConfig.class).mapper();
    }
}
