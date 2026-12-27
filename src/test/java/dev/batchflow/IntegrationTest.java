package dev.batchflow;

import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Runs against a real PostgreSQL and Redis in Docker: locking and scripts cannot be tested with fakes. */
@SpringBootTest(properties = {"batchflow.workers=0", "batchflow.fake-provider-latency=1ms"})
public abstract class IntegrationTest {
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    @ServiceConnection(name = "redis")
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static {
        POSTGRES.start(); // one of each, shared by all test classes
        REDIS.start();
    }

    @Autowired
    protected JdbcTemplate db;
    @Autowired
    protected StringRedisTemplate redis;

    @BeforeEach
    void emptyStores() {
        db.execute("TRUNCATE jobs, batches RESTART IDENTITY");
        redis.execute((RedisCallback<Void>) connection -> {
            connection.serverCommands().flushDb();
            return null;
        });
        // Skip the wait that follows an empty Redis; TokenLimiterTest covers it.
        redis.opsForHash().putAll("{batchflow:tokens}:meta", Map.of("open_at", "0", "sum", "0"));
    }
}
