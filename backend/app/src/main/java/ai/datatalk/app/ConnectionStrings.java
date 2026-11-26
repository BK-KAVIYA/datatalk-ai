package ai.datatalk.app;

import ai.datatalk.shared.ConnectionConfig.DatabaseType;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Parses a MySQL or MongoDB connection string into the structured fields a connection stores.
 * The password may be embedded in the string or supplied separately; it is never kept in the string.
 */
final class ConnectionStrings {
    private ConnectionStrings() {}

    record Parsed(DatabaseType type, String host, Integer port, String database, String username,
                  String password, String tlsMode, String authDatabase, String replicaSet) {}

    static Parsed parse(String value) {
        String text = value.strip();
        String lower = text.toLowerCase(Locale.ROOT);
        DatabaseType type;
        String rest;
        if (lower.startsWith("mongodb+srv://")) {
            throw invalid("mongodb+srv:// strings are not supported. Use a standard mongodb:// string with a single host.");
        } else if (lower.startsWith("mongodb://")) {
            type = DatabaseType.MONGODB;
            rest = text.substring("mongodb://".length());
        } else if (lower.startsWith("jdbc:mysql://")) {
            type = DatabaseType.MYSQL;
            rest = text.substring("jdbc:mysql://".length());
        } else if (lower.startsWith("mysql://")) {
            type = DatabaseType.MYSQL;
            rest = text.substring("mysql://".length());
        } else {
            throw invalid("Start the connection string with mysql:// or mongodb://.");
        }

        String query = null;
        int queryStart = rest.indexOf('?');
        if (queryStart >= 0) {
            query = rest.substring(queryStart + 1);
            rest = rest.substring(0, queryStart);
        }
        // The user information can contain '/', so find the host part after the last '@' first.
        int at = rest.lastIndexOf('@');
        String userInfo = at >= 0 ? rest.substring(0, at) : null;
        String location = at >= 0 ? rest.substring(at + 1) : rest;
        int slash = location.indexOf('/');
        String hostPort = slash >= 0 ? location.substring(0, slash) : location;
        String path = slash >= 0 ? location.substring(slash + 1) : "";

        String username = null;
        String password = null;
        if (userInfo != null && !userInfo.isEmpty()) {
            int colon = userInfo.indexOf(':');
            username = decode(colon >= 0 ? userInfo.substring(0, colon) : userInfo);
            password = colon >= 0 ? decode(userInfo.substring(colon + 1)) : null;
        }

        if (hostPort.contains(",")) {
            throw invalid("Connection strings with several hosts are not supported. Use one host.");
        }
        String host;
        Integer port = null;
        String portText = null;
        if (hostPort.startsWith("[")) {
            int close = hostPort.indexOf(']');
            if (close < 0) {
                throw invalid("The host in the connection string is invalid.");
            }
            host = hostPort.substring(1, close);
            if (hostPort.length() > close + 1) {
                if (hostPort.charAt(close + 1) != ':') {
                    throw invalid("The host in the connection string is invalid.");
                }
                portText = hostPort.substring(close + 2);
            }
        } else {
            int colon = hostPort.indexOf(':');
            host = colon >= 0 ? hostPort.substring(0, colon) : hostPort;
            portText = colon >= 0 ? hostPort.substring(colon + 1) : null;
        }
        if (host.isBlank()) {
            throw invalid("Add a host to the connection string.");
        }
        if (portText != null && !portText.isEmpty()) {
            if (!portText.matches("\\d{1,5}") || Integer.parseInt(portText) < 1 || Integer.parseInt(portText) > 65535) {
                throw invalid("The port in the connection string must be a number from 1 to 65535.");
            }
            port = Integer.parseInt(portText);
        }

        String database = decode(path.replaceAll("/+$", ""));
        if (database.contains("/")) {
            throw invalid("The database name in the connection string is invalid.");
        }

        Map<String, String> options = options(query);
        String tlsMode;
        String authDatabase = null;
        String replicaSet = null;
        if (type == DatabaseType.MYSQL) {
            tlsMode = mysqlTls(options);
        } else {
            tlsMode = mongoTls(options);
            authDatabase = blankToNull(options.get("authsource"));
            replicaSet = blankToNull(options.get("replicaset"));
        }
        return new Parsed(type, host, port, blankToNull(database), blankToNull(username), password,
            tlsMode, authDatabase, replicaSet);
    }

    private static String mysqlTls(Map<String, String> options) {
        String mode = firstPresent(options, "ssl-mode", "sslmode");
        if (mode != null) {
            String normalized = mode.strip().toUpperCase(Locale.ROOT).replace('-', '_');
            return switch (normalized) {
                case "DISABLED", "PREFERRED", "REQUIRED", "VERIFY_CA", "VERIFY_IDENTITY" -> normalized;
                default -> throw invalid("Use ssl-mode DISABLED, PREFERRED, REQUIRED, VERIFY_CA, or VERIFY_IDENTITY.");
            };
        }
        String useSsl = firstPresent(options, "usessl", "ssl");
        if (useSsl != null) {
            return bool(useSsl, "useSSL") ? "REQUIRED" : "DISABLED";
        }
        return null;
    }

    private static String mongoTls(Map<String, String> options) {
        String tls = firstPresent(options, "tls", "ssl");
        if (tls == null) {
            // A mongodb:// string without tls=true connects without TLS.
            return "DISABLED";
        }
        if (!bool(tls, "tls")) {
            return "DISABLED";
        }
        String insecure = firstPresent(options, "tlsallowinvalidhostnames", "tlsinsecure");
        if (insecure != null && bool(insecure, "tlsAllowInvalidHostnames")) {
            throw invalid("Connections that skip TLS hostname checks are not supported.");
        }
        return "VERIFY_IDENTITY";
    }

    private static Map<String, String> options(String query) {
        Map<String, String> options = new HashMap<>();
        if (query == null || query.isBlank()) {
            return options;
        }
        for (String option : query.split("[&;]")) {
            if (option.isBlank()) {
                continue;
            }
            int equals = option.indexOf('=');
            String key = decode(equals >= 0 ? option.substring(0, equals) : option).toLowerCase(Locale.ROOT);
            String value = equals >= 0 ? decode(option.substring(equals + 1)) : "";
            options.put(key, value);
        }
        return options;
    }

    private static String firstPresent(Map<String, String> options, String... keys) {
        for (String key : keys) {
            if (options.containsKey(key)) {
                return options.get(key);
            }
        }
        return null;
    }

    private static boolean bool(String value, String name) {
        return switch (value.strip().toLowerCase(Locale.ROOT)) {
            case "true", "1", "yes" -> true;
            case "false", "0", "no" -> false;
            default -> throw invalid("Set " + name + " to true or false.");
        };
    }

    /** Percent-decodes without treating '+' as a space, because '+' is common in passwords. */
    private static String decode(String value) {
        if (value.indexOf('%') < 0) {
            return value;
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character == '%' && index + 2 < value.length()
                && Character.digit(value.charAt(index + 1), 16) >= 0 && Character.digit(value.charAt(index + 2), 16) >= 0) {
                bytes.write(Integer.parseInt(value.substring(index + 1, index + 3), 16));
                index += 2;
            } else {
                int codePoint = value.codePointAt(index);
                bytes.writeBytes(new String(Character.toChars(codePoint)).getBytes(StandardCharsets.UTF_8));
                index += Character.charCount(codePoint) - 1;
            }
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static ApiException invalid(String message) {
        return ApiException.badRequest("INVALID_CONNECTION_STRING", message);
    }
}
