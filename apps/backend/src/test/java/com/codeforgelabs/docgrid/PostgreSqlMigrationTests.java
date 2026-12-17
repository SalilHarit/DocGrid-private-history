package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.UUID;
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
                SELECT count(*) FROM docgrid.flyway_schema_history WHERE version = '2' AND success
                """, Long.class)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("""
                SELECT obj_description('docgrid'::regnamespace, 'pg_namespace')
                """, String.class)).isEqualTo("DocGrid schema managed by Flyway");

        assertThat(flyway.migrate().migrationsExecuted).isZero();
    }

    @Test
    void rejectsInvalidUploadMetadata() {
        String insertObject = """
                INSERT INTO docgrid.stored_object (id, storage_key, sha256, size_bytes, created_at)
                VALUES (?, ?, ?, ?, now())
                """;
        assertThatThrownBy(() -> jdbc.update(insertObject, UUID.randomUUID(), "bad-digest",
                new byte[31], 1)).hasMessageContaining("stored_object_sha256_length");
        assertThatThrownBy(() -> jdbc.update(insertObject, UUID.randomUUID(), "bad-size",
                new byte[32], 0)).hasMessageContaining("stored_object_positive_size");

        var objectId = UUID.randomUUID();
        var documentId = UUID.randomUUID();
        jdbc.update(insertObject, objectId, "original", new byte[32], 1);
        jdbc.update("""
                INSERT INTO docgrid.document (id, workspace_id, owner_id, title, created_at)
                VALUES (?, ?, ?, 'Synthetic PDF', now())
                """, documentId, UUID.randomUUID(), UUID.randomUUID());
        String insertVersion = """
                INSERT INTO docgrid.document_version (id, document_id, version_no, object_id,
                    media_type, duplicate_detected_at_upload)
                VALUES (?, ?, ?, ?, 'application/pdf', false)
                """;
        jdbc.update(insertVersion, UUID.randomUUID(), documentId, 1, objectId);
        assertThatThrownBy(() -> jdbc.update(insertVersion, UUID.randomUUID(), documentId, 2, objectId))
                .hasMessageContaining("document_version_object_id_key");
    }

    @Test
    void grantsRuntimeOnlyTheUploadTableOperations() {
        assertThat(jdbc.queryForObject("""
                SELECT bool_and(
                    has_table_privilege('docgrid_app', table_name, 'SELECT')
                    AND has_table_privilege('docgrid_app', table_name, 'INSERT')
                    AND NOT has_table_privilege('docgrid_app', table_name, 'UPDATE')
                    AND NOT has_table_privilege('docgrid_app', table_name, 'DELETE')
                )
                FROM (VALUES ('docgrid.document'), ('docgrid.document_version'),
                    ('docgrid.stored_object')) AS upload_tables(table_name)
                """, Boolean.class)).isTrue();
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
                .withInitScript("db/test-roles.sql")
                .withStartupTimeout(Duration.ofSeconds(90));
    }
}
