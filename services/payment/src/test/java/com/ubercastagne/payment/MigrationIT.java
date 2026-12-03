package com.ubercastagne.payment;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The Flyway migrations of the payment service, from an empty database and between versions. */
class MigrationIT {

    @Test
    void allMigrationsApplyOnAnEmptyDatabaseAndValidate() {
        DataSource dataSource = TestDatabase.empty();

        var result = TestDatabase.flyway(dataSource, null).migrate();

        assertThat(result.success).isTrue();
        assertThat(TestDatabase.flyway(dataSource, null).info().applied()).extracting(MigrationInfo::getVersion)
                .extracting(Object::toString).containsExactly("1", "2", "3", "4", "5");
        TestDatabase.flyway(dataSource, null).validate();
    }

    @Test
    void theSchemaHasTheTablesTheServiceUses() {
        JdbcClient jdbc = JdbcClient.create(TestDatabase.migrated());

        List<String> tables = jdbc.sql("""
                SELECT tablename FROM pg_tables WHERE schemaname = 'public' AND tablename <> 'flyway_schema_history'
                ORDER BY tablename
                """).query(String.class).list();

        assertThat(tables).containsExactly("idempotency_keys", "outbox", "payments", "payouts", "provider_events",
                "provider_operations");
    }

    @Test
    void noColumnCanHoldCardData() {
        // SEC-6: only provider tokens and references, never a card number, expiry or CVC.
        List<String> columns = JdbcClient.create(TestDatabase.migrated())
                .sql("SELECT column_name FROM information_schema.columns WHERE table_schema = 'public'")
                .query(String.class).list();

        assertThat(columns).noneMatch(column -> column.matches("(?i).*(card|pan|cvc|cvv|expiry_month|expiry_year).*"));
    }

    /**
     * Regression (2026-11-30): V3 first added enum values and used them in an index in the same migration, which
     * PostgreSQL refuses. Applying V2, then the rest, must work as on a database created before V3.
     */
    @Test
    @Tag("regression")
    void anExistingDatabaseUpgradesStepByStep() {
        DataSource dataSource = TestDatabase.empty();
        TestDatabase.flyway(dataSource, "2").migrate();

        var result = TestDatabase.flyway(dataSource, null).migrate();

        assertThat(result.success).isTrue();
        assertThat(result.migrationsExecuted).isEqualTo(3);
    }

    /**
     * Regression of experiment E8 (2026-11-30): stored responses were jsonb, which reorders keys, so a replay differed
     * in form from the first answer. V5 turns the column into text and must keep the responses already stored.
     */
    @Test
    @Tag("regression")
    void storedResponsesSurviveTheChangeToText() {
        DataSource dataSource = TestDatabase.empty();
        TestDatabase.flyway(dataSource, "4").migrate();
        JdbcClient jdbc = JdbcClient.create(dataSource);
        UUID key = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO idempotency_keys (key, operation, request_hash, response_status, response_body)
                VALUES (:key, 'create', 'hash', 202, CAST('{"id": "p-1", "status": "REQUESTED"}' AS jsonb))
                """).param("key", key).update();

        TestDatabase.flyway(dataSource, null).migrate();

        assertThat(jdbc.sql("SELECT data_type FROM information_schema.columns WHERE table_name = 'idempotency_keys'"
                + " AND column_name = 'response_body'").query(String.class).single()).isEqualTo("text");
        assertThat(jdbc.sql("SELECT response_body FROM idempotency_keys WHERE key = :key").param("key", key)
                .query(String.class).single()).isEqualTo("{\"id\": \"p-1\", \"status\": \"REQUESTED\"}");
    }

    @Test
    @Tag("regression")
    void aTextResponseIsStoredExactlyAsWritten() {
        JdbcClient jdbc = JdbcClient.create(TestDatabase.migrated());
        UUID key = UUID.randomUUID();
        String answer = "{\"status\":\"REQUESTED\",\"id\":\"p-1\",\"amount\":{\"amount\":1000,\"currency\":\"EUR\"}}";

        jdbc.sql("""
                INSERT INTO idempotency_keys (key, operation, request_hash, response_status, response_body)
                VALUES (:key, 'create', 'hash', 202, :body)
                """).param("key", key).param("body", answer).update();

        assertThat(jdbc.sql("SELECT response_body FROM idempotency_keys WHERE key = :key").param("key", key)
                .query(String.class).single()).isEqualTo(answer);
    }
}
