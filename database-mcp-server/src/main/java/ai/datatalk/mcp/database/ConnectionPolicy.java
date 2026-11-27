package ai.datatalk.mcp.database;

import ai.datatalk.mcp.McpSettings;
import ai.datatalk.shared.ConnectionConfig;
import com.mongodb.ConnectionString;
import org.springframework.stereotype.Component;

import java.net.IDN;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

@Component
class ConnectionPolicy {
    // Explicit host allowlisting lets deployments reach their private database subnets.
    private final Set<String> hosts;

    ConnectionPolicy(McpSettings settings) {
        this.hosts = Arrays.stream(java.util.Objects.toString(settings.allowedHosts(), "").split(","))
                .map(String::strip)
                .filter(value -> !value.isEmpty())
                .map(ConnectionPolicy::normalize)
                .collect(Collectors.toUnmodifiableSet());
    }

    void check(ConnectionConfig config, String secret) {
        if (config.type() == null || config.database() == null ||
                !config.database().matches("[\\p{L}\\p{N}_-]{1,63}")) {
            throw new DatabaseFailure("INVALID_CONNECTION", "Specify a valid database name and type.");
        }
        if (config.type() == ConnectionConfig.DatabaseType.MONGODB && config.host() == null) {
            checkMongoUri(secret);
            return;
        }
        if (config.host() == null || config.port() < 1 || config.port() > 65535) {
            throw new DatabaseFailure("INVALID_CONNECTION", "Specify a valid database hostname and port.");
        }
        checkHost(config.host());
    }

    private void checkMongoUri(String secret) {
        try {
            if (secret == null || !secret.startsWith("mongodb://")) {
                throw new IllegalArgumentException();
            }
            var uri = new ConnectionString(secret);
            int optionsStart = secret.indexOf('?');
            if (optionsStart >= 0) {
                for (String option : secret.substring(optionsStart + 1).split("[&;]")) {
                    String name = option.split("=", 2)[0].toLowerCase(Locale.ROOT);
                    if (!Set.of("authsource", "ssl", "tls", "replicaset", "directconnection").contains(name)) {
                        throw new IllegalArgumentException();
                    }
                }
            }
            if (uri.getHosts().size() != 1 || Boolean.TRUE.equals(uri.getSslInvalidHostnameAllowed())) {
                throw new IllegalArgumentException();
            }
            for (String address : uri.getHosts()) {
                var parts = address.split(":", -1);
                if (parts.length > 2) {
                    throw new IllegalArgumentException();
                }
                checkHost(parts[0]);
            }
        } catch (IllegalArgumentException error) {
            throw new DatabaseFailure("INVALID_CONNECTION", "The MongoDB URI is invalid or uses unsupported options.");
        }
    }

    private void checkHost(String value) {
        final String host;
        try {
            host = normalize(value);
        } catch (IllegalArgumentException error) {
            throw new DatabaseFailure("INVALID_CONNECTION", "Specify a valid database hostname.");
        }
        if (!hosts.contains(host) && isLoopback(host)) {
            // Inside a container, loopback is the container itself; approving it could never reach the user's database.
            throw new DatabaseFailure("DATABASE_HOST_LOOPBACK", "'" + host + "' refers to the DataTalk server itself, "
                    + "not your computer. For a database running on the same machine as DataTalk, use the host "
                    + "'host.docker.internal' (and, for a MongoDB replica set, 'directConnection=true' instead of 'replicaSet').");
        }
        if (!hosts.contains(host)) {
            // Only administrators reach connection tests, and the host is the value they just entered.
            throw new DatabaseFailure("DATABASE_HOST_FORBIDDEN", "The host '" + host + "' is not approved. "
                    + "Add it to DATABASE_ALLOWED_HOSTS in .env and restart the database MCP service.");
        }
    }

    private static boolean isLoopback(String host) {
        return host.equals("localhost") || host.endsWith(".localhost") || host.startsWith("127.")
                || host.equals("::1") || host.equals("[::1]") || host.equals("0.0.0.0");
    }

    private static String normalize(String value) {
        String host = IDN.toASCII(value, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
        if (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        if (host.isBlank() || host.length() > 253) {
            throw new IllegalArgumentException();
        }
        return host;
    }
}
