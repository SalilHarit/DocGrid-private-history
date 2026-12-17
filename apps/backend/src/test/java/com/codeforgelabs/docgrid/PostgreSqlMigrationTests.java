package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@ActiveProfiles("test-postgres")
@Import(PostgreSqlMigrationTests.ContainerConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS)
class PostgreSqlMigrationTests {

    private final JdbcTemplate jdbc;
    private final Flyway flyway;

    @Autowired
    PostgreSqlMigrationTests(JdbcTemplate jdbc, Flyway flyway) {
        this.jdbc = jdbc;
        this.flyway = flyway;
    }

    @Test
    void appliesBaselineToFreshPostgresAndLeavesNoPendingMigration() {
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class))
                .isEqualTo("docgrid_test");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM docgrid.flyway_schema_history WHERE version = '1' AND success
                """, Long.class)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("""
                SELECT obj_description('docgrid'::regnamespace, 'pg_namespace')
                """, String.class)).isEqualTo("DocGrid schema managed by Flyway");

        assertThat(flyway.migrate().migrationsExecuted).isZero();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ContainerConfiguration {

        @Bean
        @ServiceConnection
        PostgreSQLContainer postgres() {
            return newPostgres();
        }
    }

    static PostgreSQLContainer newPostgres() {
        // Keep this digest aligned with the PostgreSQL image in infrastructure/docker/compose.yml.
        var image = DockerImageName.parse(
                "postgres@sha256:97fb53376be3e4fb1a8a61421daa69dcc3bf2fa39bda3259f5245f9a455af1a9");
        return new PostgreSQLContainer(image)
                .withDatabaseName("docgrid_test")
                .withStartupTimeout(Duration.ofSeconds(90));
    }
}
