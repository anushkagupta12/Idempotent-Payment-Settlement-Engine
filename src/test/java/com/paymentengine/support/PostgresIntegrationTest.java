package com.paymentengine.support;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;

/**
 * Boots the full application against a REAL PostgreSQL binary (no Docker needed). Redis and Kafka are
 * replaced by the in-JVM lock provider and disabled background jobs; everything that decides
 * correctness (Flyway schema, JPA @Version, ON CONFLICT claims, constraints) runs on real Postgres.
 */
@SpringBootTest(properties = {
        "app.lock.redisson.enabled=false",
        "app.background.enabled=false",
        "app.kafka.create-topics=false",
        "payment.gateway.simulated-failure-rate=0.0",
        "spring.kafka.producer.properties.max.block.ms=500"
})
public abstract class PostgresIntegrationTest {

    private static final EmbeddedPostgres POSTGRES;

    static {
        try {
            POSTGRES = EmbeddedPostgres.builder().start();
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try { POSTGRES.close(); } catch (IOException ignored) { }
            }));
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl("postgres", "postgres"));
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "postgres");
    }

    @Autowired
    protected JdbcTemplate jdbc;

    /** Fresh, known state before every test. */
    @BeforeEach
    void resetDatabase() {
        jdbc.update("DELETE FROM ledger_entries");
        jdbc.update("DELETE FROM outbox_events");
        jdbc.update("DELETE FROM payment_transactions");
        jdbc.update("DELETE FROM idempotency_keys");
        jdbc.update("DELETE FROM accounts");
        jdbc.update("INSERT INTO accounts (id, owner, balance_cents) VALUES ('ACC-123','alice',100000)");
        jdbc.update("INSERT INTO accounts (id, owner, balance_cents) VALUES ('ACC-456','bob',50000)");
    }

    protected long balance(String accountId) {
        return jdbc.queryForObject("SELECT balance_cents FROM accounts WHERE id = ?", Long.class, accountId);
    }

    protected long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }
}
