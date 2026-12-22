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
                SELECT count(*) FROM docgrid.flyway_schema_history WHERE version = '3' AND success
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

    @Test
    void validatesUploadAttemptSchemaContract() {
        assertThat(jdbc.queryForObject("""
                SELECT count(*)
                FROM information_schema.columns
                WHERE table_schema = 'docgrid'
                  AND table_name = 'upload_attempt'
                  AND column_name IN (
                      'id', 'object_id', 'storage_key', 'state',
                      'claim_token', 'lease_expires_at', 'cleanup_attempts',
                      'created_at', 'updated_at', 'published_at'
                  )
                """, Long.class)).isEqualTo(10L);

        assertThat(jdbc.queryForObject("""
                SELECT count(*)
                FROM pg_constraint
                WHERE conrelid = 'docgrid.upload_attempt'::regclass
                  AND conname IN (
                      'upload_attempt_pkey',
                      'upload_attempt_object_id_key',
                      'upload_attempt_storage_key_key',
                      'upload_attempt_state_check',
                      'upload_attempt_claim_token_check',
                      'upload_attempt_cleanup_attempts_check',
                      'upload_attempt_published_at_check',
                      'upload_attempt_timestamp_check'
                  )
                """, Long.class)).isEqualTo(8L);

        assertThat(jdbc.queryForObject("""
                SELECT count(*)
                FROM pg_indexes
                WHERE schemaname = 'docgrid'
                  AND tablename = 'upload_attempt'
                  AND indexname = 'upload_attempt_recovery_idx'
                """, Long.class)).isEqualTo(1L);

        assertThat(jdbc.queryForObject("""
                SELECT
                    has_table_privilege('docgrid_app', 'docgrid.upload_attempt', 'SELECT')
                    AND has_table_privilege('docgrid_app', 'docgrid.upload_attempt', 'INSERT')
                    AND NOT has_table_privilege('docgrid_app', 'docgrid.upload_attempt', 'DELETE')
                    AND NOT has_column_privilege(
                        'docgrid_app', 'docgrid.upload_attempt', 'object_id', 'UPDATE'
                    )
                    AND has_column_privilege(
                        'docgrid_app', 'docgrid.upload_attempt', 'state', 'UPDATE'
                    )
                """, Boolean.class)).isTrue();
    }

    @Test
    void rejectsInvalidUploadAttemptMetadata() {
        String insert = """
                INSERT INTO docgrid.upload_attempt
                    (id, object_id, storage_key, state, claim_token,
                     cleanup_attempts, published_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """;

        assertThatThrownBy(() -> jdbc.update(insert,
                UUID.randomUUID(), UUID.randomUUID(), "invalid-state",
                "UNKNOWN", 1, 0, null))
                .hasMessageContaining("upload_attempt_state_check");

        assertThatThrownBy(() -> jdbc.update(insert,
                UUID.randomUUID(), UUID.randomUUID(), "invalid-token",
                "STAGING", 0, 0, null))
                .hasMessageContaining("upload_attempt_claim_token_check");

        assertThatThrownBy(() -> jdbc.update(insert,
                UUID.randomUUID(), UUID.randomUUID(), "invalid-cleanup",
                "STAGING", 1, -1, null))
                .hasMessageContaining("upload_attempt_cleanup_attempts_check");

        assertThatThrownBy(() -> jdbc.update(insert,
                UUID.randomUUID(), UUID.randomUUID(), "missing-published-at",
                "PUBLISHED", 1, 0, null))
                .hasMessageContaining("upload_attempt_published_at_check");

        assertThatThrownBy(() -> jdbc.update(insert,
                UUID.randomUUID(), UUID.randomUUID(), "premature-published-at",
                "READY", 1, 0, java.time.OffsetDateTime.now()))
                .hasMessageContaining("upload_attempt_published_at_check");
    }

    @Test
    void validatesDurableJobMigration() {
        assertThat(jdbc.queryForObject("""
                SELECT count(*)
                FROM docgrid.flyway_schema_history
                WHERE version = '6' AND success
                """, Long.class)).isEqualTo(1L);

        assertThat(jdbc.queryForObject("""
                SELECT count(*)
                FROM pg_indexes
                WHERE schemaname = 'docgrid'
                  AND indexname = 'processing_job_dispatch_idx'
                """, Long.class)).isEqualTo(1L);
    }

    @Test
    void restrictsDurableJobRuntimePrivileges() {
        assertThat(jdbc.queryForObject("""
                SELECT bool_and(
                    has_table_privilege('docgrid_app', table_name, 'SELECT')
                    AND has_table_privilege('docgrid_app', table_name, 'INSERT')
                    AND NOT has_table_privilege('docgrid_app', table_name, 'UPDATE')
                    AND NOT has_table_privilege('docgrid_app', table_name, 'DELETE')
                    AND NOT has_table_privilege('docgrid_app', table_name, 'TRUNCATE')
                )
                FROM (VALUES
                    ('docgrid.processing_job'),
                    ('docgrid.idempotency_record')
                ) AS job_tables(table_name)
                """, Boolean.class)).isTrue();
    }

    @Test
    void enforcesJobOwnershipAndIdempotencyConstraints() {

        var workspace = UUID.randomUUID();
        var owner = UUID.randomUUID();
        var foreignOwner = UUID.randomUUID();
        var document = UUID.randomUUID();
        var version = UUID.randomUUID();
        var object = UUID.randomUUID();
        var job = UUID.randomUUID();

        jdbc.update("""
                INSERT INTO docgrid.stored_object
                    (id, storage_key, sha256, size_bytes, created_at)
                VALUES (?, ?, ?, 1, now())
                """, object, object.toString(), new byte[32]);

        jdbc.update("""
                INSERT INTO docgrid.document
                    (id, workspace_id, owner_id, title, created_at)
                VALUES (?, ?, ?, 'Job fixture', now())
                """, document, workspace, owner);

        jdbc.update("""
                INSERT INTO docgrid.document_version
                    (id, document_id, version_no, object_id,
                     media_type, duplicate_detected_at_upload)
                VALUES (?, ?, 1, ?, 'application/pdf', false)
                """, version, document, object);

        String insertJob = """
                INSERT INTO docgrid.processing_job
                    (id, document_id, version_id, workspace_id,
                     owner_id, type, processor_version)
                VALUES (?, ?, ?, ?, ?, ?, 'native-pdf-v1')
                """;

        jdbc.update(insertJob, job, document, version,
                workspace, owner, "EXTRACT_TEXT");

        assertThat(jdbc.queryForObject("""
                SELECT state FROM docgrid.processing_job WHERE id = ?
                """, String.class, job)).isEqualTo("QUEUED");

        assertThatThrownBy(() -> jdbc.update(insertJob,
                UUID.randomUUID(), document, version,
                workspace, foreignOwner, "EXTRACT_TEXT"))
                .hasMessageContaining("processing_job_document_scope_fk");

        assertThatThrownBy(() -> jdbc.update(insertJob,
                UUID.randomUUID(), document, UUID.randomUUID(),
                workspace, owner, "EXTRACT_TEXT"))
                .hasMessageContaining("processing_job_version_fk");

        assertThatThrownBy(() -> jdbc.update(insertJob,
                UUID.randomUUID(), document, version,
                workspace, owner, "UNKNOWN"))
                .hasMessageContaining("processing_job_type_check");

        assertThatThrownBy(() -> jdbc.update("""
                UPDATE docgrid.processing_job
                SET state = 'SUCCEEDED' WHERE id = ?
                """, job))
                .hasMessageContaining("processing_job_result_consistency");

        assertThatThrownBy(() -> jdbc.update("""
                UPDATE docgrid.processing_job
                SET state = 'UNKNOWN'
                WHERE id = ?
                """, job))
                .hasMessageContaining("processing_job_state_check");

        assertThatThrownBy(() -> jdbc.update("""
                UPDATE docgrid.processing_job
                SET state = 'RUNNING', attempt_count = 1
                WHERE id = ?
                """, job))
                .hasMessageContaining("processing_job_lease_consistency");

        assertThatThrownBy(() -> jdbc.update("""
                UPDATE docgrid.processing_job
                SET attempt_count = max_attempts + 1
                WHERE id = ?
                """, job))
                .hasMessageContaining("processing_job_attempt_check");

        var leaseToken = UUID.randomUUID();

        assertThat(jdbc.update("""
                UPDATE docgrid.processing_job
                SET state = 'RUNNING',
                    attempt_count = 1,
                    lease_token = ?,
                    lease_until = clock_timestamp() + interval '60 seconds'
                WHERE id = ?
                """, leaseToken, job)).isEqualTo(1);

        assertThat(jdbc.queryForObject("""
                SELECT state
                FROM docgrid.processing_job
                WHERE id = ?
                """, String.class, job)).isEqualTo("RUNNING");

        String insertKey = """
                INSERT INTO docgrid.idempotency_record
                    (workspace_id, actor_id, operation, key,
                     request_hash, job_id)
                VALUES (?, ?, 'SUBMIT_JOB', ?, ?, ?)
                """;

        jdbc.update(insertKey,
                workspace, owner, "request-1", new byte[32], job);

        assertThatThrownBy(() -> jdbc.update(insertKey,
                workspace, owner, "request-1", new byte[32], job))
                .hasMessageContaining("idempotency_record_pkey");

        assertThatThrownBy(() -> jdbc.update(insertKey,
                workspace, foreignOwner, "request-2", new byte[32], job))
                .hasMessageContaining("idempotency_record_job_scope_fk");

        assertThatThrownBy(() -> jdbc.update(insertKey,
                workspace, owner, "bad-hash", new byte[31], job))
                .hasMessageContaining("idempotency_record_hash_check");

        assertThatThrownBy(() -> jdbc.update(insertKey,
                workspace, owner, "", new byte[32], job))
                .hasMessageContaining("idempotency_record_key_check");
    }

    @Test
    void validatesJobLifecycleMigration() {
        assertThat(jdbc.queryForObject("""
                SELECT count(*)
                FROM docgrid.flyway_schema_history
                WHERE version = '7' AND success
                """, Long.class)).isEqualTo(1L);

        assertThat(jdbc.queryForObject("""
                SELECT count(*)
                FROM information_schema.tables
                WHERE table_schema = 'docgrid'
                  AND table_name = 'job_attempt'
                """, Long.class)).isEqualTo(1L);

        assertThat(jdbc.queryForObject("""
                SELECT count(*)
                FROM pg_indexes
                WHERE schemaname = 'docgrid'
                  AND indexname IN (
                      'job_attempt_active_idx',
                      'processing_job_expired_lease_idx'
                  )
                """, Long.class)).isEqualTo(2L);
    }

    @Test
    void restrictsJobLifecycleColumnPrivileges() {
        assertThat(jdbc.queryForObject("""
                SELECT
                    has_column_privilege(
                        'docgrid_app',
                        'docgrid.processing_job',
                        'state', 'UPDATE'
                    )
                    AND has_column_privilege(
                        'docgrid_app',
                        'docgrid.processing_job',
                        'lease_token', 'UPDATE'
                    )
                    AND NOT has_column_privilege(
                        'docgrid_app',
                        'docgrid.processing_job',
                        'owner_id', 'UPDATE'
                    )
                    AND NOT has_column_privilege(
                        'docgrid_app',
                        'docgrid.processing_job',
                        'version_id', 'UPDATE'
                    )
                    AND NOT has_column_privilege(
                        'docgrid_app',
                        'docgrid.processing_job',
                        'max_attempts', 'UPDATE'
                    )
                """, Boolean.class)).isTrue();
    }

    @Test
    void restrictsAttemptHistoryPrivileges() {
        assertThat(jdbc.queryForObject("""
                SELECT
                    has_table_privilege(
                        'docgrid_app',
                        'docgrid.job_attempt', 'SELECT'
                    )
                    AND has_table_privilege(
                        'docgrid_app',
                        'docgrid.job_attempt', 'INSERT'
                    )
                    AND NOT has_table_privilege(
                        'docgrid_app',
                        'docgrid.job_attempt', 'DELETE'
                    )
                    AND has_column_privilege(
                        'docgrid_app',
                        'docgrid.job_attempt',
                        'outcome', 'UPDATE'
                    )
                    AND NOT has_column_privilege(
                        'docgrid_app',
                        'docgrid.job_attempt',
                        'worker_id', 'UPDATE'
                    )
                """, Boolean.class)).isTrue();
    }

    @Test
    void verifiesCompletionOutboxSchemaAndRuntimePrivileges() {
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM docgrid.flyway_schema_history
                WHERE version = '10' AND success
                """, Long.class)).isEqualTo(1L);

        assertThat(jdbc.queryForObject("""
                SELECT has_table_privilege('docgrid_app', 'docgrid.outbox_event', 'SELECT')
                    AND has_column_privilege('docgrid_app', 'docgrid.outbox_event', 'event_id', 'INSERT')
                    AND NOT has_column_privilege('docgrid_app', 'docgrid.outbox_event', 'created_at', 'INSERT')
                    AND NOT has_column_privilege('docgrid_app', 'docgrid.outbox_event', 'published_at', 'INSERT')
                    AND NOT has_any_column_privilege('docgrid_app', 'docgrid.outbox_event', 'UPDATE')
                    AND NOT has_table_privilege('docgrid_app', 'docgrid.outbox_event', 'DELETE')
                    AND NOT has_table_privilege('docgrid_app', 'docgrid.outbox_event', 'TRUNCATE')
                """, Boolean.class)).isTrue();

        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM pg_indexes WHERE schemaname = 'docgrid'
                  AND indexname = 'outbox_event_pending_idx'
                """, Long.class)).isEqualTo(1L);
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
                "pgvector/pgvector@sha256:5b07d56d9dff59b4dcfa6bb385f1870c9c4a2f30389bab4444e8d361e0739061").asCompatibleSubstituteFor("postgres");
        return new PostgreSQLContainer(image)
                .withDatabaseName("docgrid_test")
                .withInitScript("db/test-roles.sql")
                .withStartupTimeout(Duration.ofSeconds(90));
    }
}
