package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

class ResultIntegrityMigrationTests {
    @Test
    void upgradesV7AndEnforcesIntegrityAsRuntimeRole() {
        try (var postgres = PostgreSqlMigrationTests.newPostgres()) {
            postgres.start();
            var config = Flyway.configure().dataSource(postgres.getJdbcUrl(),
                    postgres.getUsername(), postgres.getPassword()).schemas("docgrid")
                    .defaultSchema("docgrid");
            config.target("7").load().migrate();
            var ds = new SingleConnectionDataSource(postgres.getJdbcUrl(),
                    postgres.getUsername(), postgres.getPassword(), true);
            try {
                var jdbc = new JdbcTemplate(ds);
                UUID legacy = job(jdbc);
                UUID queued = job(jdbc);
                jdbc.update("UPDATE docgrid.processing_job SET state='SUCCEEDED', attempt_count=1, result_key='legacy-result' WHERE id=?", legacy);
                assertThat(config.target("8").load().migrate().migrationsExecuted).isEqualTo(1);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM docgrid.processing_job WHERE id=? AND state='SUCCEEDED' AND result_key='legacy-result' AND result_integrity_version=0 AND result_sha256 IS NULL AND result_size_bytes IS NULL", Long.class, legacy)).isEqualTo(1L);
                assertThat(jdbc.queryForObject("SELECT result_integrity_version FROM docgrid.processing_job WHERE id=?", Integer.class, queued)).isEqualTo(1);
                assertThatThrownBy(() -> jdbc.update("UPDATE docgrid.processing_job SET result_integrity_version=1 WHERE id=?", legacy)).hasMessageContaining("Result integrity version is immutable");
                jdbc.execute("GRANT USAGE ON SCHEMA docgrid TO docgrid_app");
                jdbc.execute("SET ROLE docgrid_app");
                try {
                    UUID fresh = job(jdbc);
                    assertThat(jdbc.queryForObject("SELECT result_integrity_version FROM docgrid.processing_job WHERE id=?", Integer.class, fresh)).isEqualTo(1);
                    String complete = "UPDATE docgrid.processing_job SET state='SUCCEEDED', attempt_count=1, result_key='result', result_sha256=?, result_size_bytes=? WHERE id=?";
                    for (long size : new long[]{0, 8388609}) {
                        assertThatThrownBy(() -> jdbc.update(complete, new byte[32], size, queued)).hasMessageContaining("processing_job_result_integrity_check");
                    }
                    assertThatThrownBy(() -> jdbc.update(complete, new byte[31], 1L, queued)).hasMessageContaining("processing_job_result_integrity_check");
                    assertThatThrownBy(() -> jdbc.update(complete, null, 1L, queued)).hasMessageContaining("processing_job_result_integrity_check");
                    assertThatThrownBy(() -> jdbc.update(complete, new byte[32], null, queued)).hasMessageContaining("processing_job_result_integrity_check");
                    assertThatThrownBy(() -> jdbc.update("UPDATE docgrid.processing_job SET state='FAILED', attempt_count=1, result_sha256=?, result_size_bytes=1 WHERE id=?", new byte[32], queued)).hasMessageContaining("processing_job_result_integrity_check");
                    assertThatThrownBy(() -> jdbc.update("UPDATE docgrid.processing_job SET result_integrity_version=0 WHERE id=?", queued)).hasRootCauseInstanceOf(java.sql.SQLException.class)
                        .satisfies(error -> assertThat(
                            ((java.sql.SQLException) error.getCause()).getSQLState()
                        ).isEqualTo("42501"));
                    assertThatThrownBy(() -> jdbc.update("""
                        INSERT INTO docgrid.processing_job (id, document_id, version_id, workspace_id, owner_id, type, processor_version, state, attempt_count, result_key, result_integrity_version)
                        SELECT ?, document_id, version_id, workspace_id, owner_id, type, processor_version, 'SUCCEEDED', 1, 'legacy-bypass', 0 FROM docgrid.processing_job WHERE id=?
                        """, UUID.randomUUID(), queued)).hasMessageContaining("New jobs require integrity version 1");
                    assertThat(jdbc.update(complete, new byte[32], 8388608L, queued)).isEqualTo(1);
                    assertThat(jdbc.queryForObject("SELECT count(*) FROM docgrid.processing_job WHERE id=? AND state='SUCCEEDED' AND result_integrity_version=1 AND octet_length(result_sha256)=32 AND result_size_bytes=8388608", Long.class, queued)).isEqualTo(1L);
                } finally { jdbc.execute("RESET ROLE"); }
            } finally { ds.destroy(); }
        }
    }

    private static UUID job(JdbcTemplate jdbc) {
        UUID object = UUID.randomUUID(), document = UUID.randomUUID(), version = UUID.randomUUID();
        UUID workspace = UUID.randomUUID(), owner = UUID.randomUUID(), job = UUID.randomUUID();
        jdbc.update("INSERT INTO docgrid.stored_object(id,storage_key,sha256,size_bytes,created_at) VALUES (?,?,?,1,now())", object, object.toString(), new byte[32]);
        jdbc.update("INSERT INTO docgrid.document(id,workspace_id,owner_id,title,created_at) VALUES (?,?,?,'Migration fixture',now())", document, workspace, owner);
        jdbc.update("INSERT INTO docgrid.document_version(id,document_id,version_no,object_id,media_type,duplicate_detected_at_upload) VALUES (?,?,1,?,'application/pdf',false)", version, document, object);
        jdbc.update("INSERT INTO docgrid.processing_job(id,document_id,version_id,workspace_id,owner_id,type,processor_version) VALUES (?,?,?,?,?,'EXTRACT_TEXT','native-pdf-v1')", job, document, version, workspace, owner);
        return job;
    }
}
