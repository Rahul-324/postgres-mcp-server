package com.example.postgresmcp.config;

import java.util.List;
import java.util.Locale;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Settings under {@code mcp.postgres}.
 *
 * @param allowedSchemas schemas the MCP client may see and query through the catalog tools
 *                       (comma-separated in {@code ALLOWED_SCHEMAS}; defaults to {@code public})
 */
@ConfigurationProperties(prefix = "mcp.postgres")
public record PostgresMcpProperties(List<String> allowedSchemas) {

    public static final String DEFAULT_SCHEMA = "public";

    public PostgresMcpProperties {
        allowedSchemas = (allowedSchemas == null || allowedSchemas.isEmpty())
                ? List.of(DEFAULT_SCHEMA)
                : allowedSchemas.stream().map(String::strip).filter(s -> !s.isEmpty()).distinct().toList();
    }

    /**
     * Returns the schema to use ({@code public} when blank) if it is on the allowlist.
     *
     * @throws IllegalArgumentException with an actionable message when the schema is not allowed
     */
    public String requireAllowedSchema(String schema) {
        String resolved = (schema == null || schema.isBlank()) ? DEFAULT_SCHEMA : schema.strip();
        if (!allowedSchemas.contains(resolved)) {
            throw new IllegalArgumentException("Schema '" + resolved + "' is not allowed. Allowed schemas: "
                    + allowedSchemas + ". Call list_schemas to see them" +
                    (allowedSchemas.contains(resolved.toLowerCase(Locale.ROOT))
                            ? " (schema names are case-sensitive; did you mean '" + resolved.toLowerCase(Locale.ROOT) + "'?)."
                            : "."));
        }
        return resolved;
    }
}
