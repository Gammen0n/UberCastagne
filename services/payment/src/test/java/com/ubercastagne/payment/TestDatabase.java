package com.ubercastagne.payment;

import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * One PostgreSQL container for the integration tests that work on SQL directly; each test gets a database of its own,
 * migrated by the service's real Flyway migrations, so no test sees another's rows.
 */
public final class TestDatabase {

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17.6-alpine");
    private static final AtomicInteger COUNTER = new AtomicInteger();

    private TestDatabase() {
    }

    private static synchronized void start() {
        if (!POSTGRES.isRunning()) {
            POSTGRES.start();
        }
    }

    /** A new empty database. */
    public static DataSource empty() {
        start();
        String name = "test_" + COUNTER.incrementAndGet();
        JdbcClient.create(dataSource(POSTGRES.getJdbcUrl())).sql("CREATE DATABASE " + name).update();
        return dataSource(POSTGRES.getJdbcUrl().replaceFirst("/[^/?]+(\\?|$)", "/" + name + "$1"));
    }

    /** A new database with every migration applied. */
    public static DataSource migrated() {
        DataSource dataSource = empty();
        flyway(dataSource, null).migrate();
        return dataSource;
    }

    /** Flyway on the service's migrations, up to {@code target} (a version such as "4"), or all of them when null. */
    public static Flyway flyway(DataSource dataSource, String target) {
        var configuration = Flyway.configure().dataSource(dataSource).locations("classpath:db/migration");
        if (target != null) {
            configuration.target(target);
        }
        return configuration.load();
    }

    private static DataSource dataSource(String url) {
        return new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
