package ai.datatalk.mcp.database;

import ai.datatalk.mcp.McpSettings;
import ai.datatalk.shared.ConnectionConfig;
import ai.datatalk.shared.CredentialCipher;
import ai.datatalk.shared.Schema;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.function.Function;

@Component
class ConnectionPools {
    private static final Duration POOL_IDLE = Duration.ofMinutes(5);
    private static final Duration SCHEMA_LIFETIME = Duration.ofMinutes(3);
    private final Map<ConnectionConfig.DatabaseType, DatabaseAdapter> adapters;
    private final Map<ConnectionKey, Pool> pools = new HashMap<>();
    private final CredentialCipher cipher;
    private final ConnectionPolicy policy;
    private final Semaphore operations;
    private final int maxDatabases;

    ConnectionPools(List<DatabaseAdapter> adapters, McpSettings settings, ConnectionPolicy policy,
                    MeterRegistry metrics) {
        this.adapters = new EnumMap<>(ConnectionConfig.DatabaseType.class);
        for (var adapter : adapters) {
            if (this.adapters.putIfAbsent(adapter.type(), adapter) != null) {
                throw new IllegalStateException("Database adapter type already registered");
            }
        }
        this.policy = policy;
        this.cipher = new CredentialCipher(settings.encryptionKey());
        this.operations = new Semaphore(settings.maxConcurrent());
        this.maxDatabases = settings.maxDatabases();
        metrics.gauge("datatalk.database.pools", this, ConnectionPools::activePools);
        metrics.gauge("datatalk.database.available_slots", operations, Semaphore::availablePermits);
    }

    Map<String, Object> capabilities(ConnectionConfig.DatabaseType type) {
        return adapter(type).capabilities();
    }

    void test(ConnectionConfig config) {
        if (!operations.tryAcquire()) {
            throw busy();
        }
        try (var session = open(config)) {
            session.test();
        } finally {
            operations.release();
        }
    }

    <T> T use(ConnectionConfig config, Function<Pool, T> operation) {
        if (!operations.tryAcquire()) {
            throw busy();
        }
        Pool pool = null;
        try {
            pool = acquire(config);
            return operation.apply(pool);
        } finally {
            if (pool != null) {
                release(pool);
            }
            operations.release();
        }
    }

    private synchronized Pool acquire(ConnectionConfig config) {
        var key = new ConnectionKey(config.workspaceId(), config.id());
        Pool existing = pools.get(key);
        if (existing != null && !existing.config.equals(config)) {
            retire(key, existing);
            existing = null;
        }
        if (existing == null) {
            if (pools.size() >= maxDatabases) {
                var oldest = pools.entrySet().stream().filter(entry -> entry.getValue().leases == 0)
                        .min(Comparator.comparing(entry -> entry.getValue().lastUsed));
                if (oldest.isEmpty()) {
                    throw busy();
                }
                retire(oldest.get().getKey(), oldest.get().getValue());
            }
            existing = new Pool(config, open(config));
            pools.put(key, existing);
        }
        existing.leases++;
        existing.lastUsed = Instant.now();
        return existing;
    }

    synchronized void invalidate(String workspaceId, String connectionId) {
        var key = new ConnectionKey(workspaceId, connectionId);
        Pool pool = pools.get(key);
        if (pool != null) {
            retire(key, pool);
        }
    }

    @Scheduled(fixedDelay = 60_000)
    synchronized void closeIdle() {
        Instant cutoff = Instant.now().minus(POOL_IDLE);
        new ArrayList<>(pools.entrySet()).stream()
                .filter(entry -> entry.getValue().leases == 0 && entry.getValue().lastUsed.isBefore(cutoff))
                .forEach(entry -> retire(entry.getKey(), entry.getValue()));
    }

    @PreDestroy
    synchronized void closeAll() {
        new ArrayList<>(pools.entrySet()).forEach(entry -> retire(entry.getKey(), entry.getValue()));
    }

    private synchronized void release(Pool pool) {
        pool.leases--;
        pool.lastUsed = Instant.now();
        if (pool.retired && pool.leases == 0) {
            pool.session.close();
        }
    }

    private void retire(ConnectionKey key, Pool pool) {
        pools.remove(key);
        pool.retired = true;
        if (pool.leases == 0) {
            pool.session.close();
        }
    }

    private synchronized int activePools() {
        return pools.size();
    }

    private DatabaseAdapter.Session open(ConnectionConfig config) {
        String secret;
        try {
            secret = config.encryptedSecret() == null ? "" :
                    cipher.decrypt(config.workspaceId(), config.id(), config.encryptedSecret());
        } catch (IllegalStateException error) {
            throw new DatabaseFailure("INVALID_CREDENTIAL", "The encrypted database credential is invalid.");
        }
        policy.check(config, secret);
        return adapter(config.type()).open(config, secret);
    }

    private DatabaseAdapter adapter(ConnectionConfig.DatabaseType type) {
        DatabaseAdapter adapter = adapters.get(type);
        if (adapter == null) {
            throw new DatabaseFailure("UNSUPPORTED_DATABASE", "Select a supported database type.");
        }
        return adapter;
    }

    private static DatabaseFailure busy() {
        return new DatabaseFailure("DATABASE_BUSY", "Database capacity is temporarily exhausted. Retry shortly.");
    }

    private record ConnectionKey(String workspaceId, String connectionId) {}

    static final class Pool {
        private final ConnectionConfig config;
        private final DatabaseAdapter.Session session;
        private Instant lastUsed = Instant.now();
        private Instant schemaExpiresAt = Instant.EPOCH;
        private Schema schema;
        private int leases;
        private boolean retired;

        private Pool(ConnectionConfig config, DatabaseAdapter.Session session) {
            this.config = config;
            this.session = session;
        }

        DatabaseAdapter.Session session() {
            return session;
        }

        synchronized Schema schema(boolean refresh) {
            if (refresh || Instant.now().isAfter(schemaExpiresAt)) {
                schema = session.discover();
                schemaExpiresAt = Instant.now().plus(SCHEMA_LIFETIME);
            }
            return schema;
        }
    }
}
