package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.assertThat;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.utility.MountableFile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class VectorInfrastructureTests {
    @Test @Timeout(120)
    void pinnedVectorAndProductionBootstrapAreCompatibleAndIdempotent() throws Exception {
        try (var pg = PostgreSqlMigrationTests.newPostgres()) {
            pg.start();
            var jdbc = new JdbcTemplate(new DriverManagerDataSource(
                pg.getJdbcUrl(), pg.getUsername(), pg.getPassword()));
            assertThat(jdbc.queryForObject("SHOW server_version_num", Integer.class)).isEqualTo(170012);
            assertThat(jdbc.queryForObject("""
                SELECT e.extversion FROM pg_extension e
                JOIN pg_namespace n ON n.oid=e.extnamespace
                WHERE e.extname='vector' AND n.nspname='docgrid_vector'
                """, String.class)).isEqualTo("1.0.0");

            Path bootstrap = Path.of("..","..","infrastructure","docker","bootstrap-roles.sql")
                .toAbsolutePath().normalize();
            pg.copyFileToContainer(MountableFile.forHostPath(bootstrap.toString()), "/tmp/docgrid-bootstrap.sql");
            for (int i=0;i<2;i++) {
                var result = pg.execInContainer("env", "PGPASSWORD="+pg.getPassword(),
                    "DOCGRID_DB_MIGRATION_PASSWORD=synthetic-migrate-password-unique",
                    "DOCGRID_DB_RUNTIME_PASSWORD=synthetic-app-password-unique",
                    "DOCGRID_DB_RELAY_PASSWORD=synthetic-relay-password-unique",
                    "DOCGRID_DB_INDEXER_PASSWORD=synthetic-indexer-password-unique",
                    "DOCGRID_DB_SEARCH_PASSWORD=synthetic-search-password-unique-12345",
                    "psql","-X","-w","-U",pg.getUsername(),"-d",pg.getDatabaseName(),
                    "-v","ON_ERROR_STOP=1","-f","/tmp/docgrid-bootstrap.sql");
                assertThat(result.getExitCode()).as(result.getStderr()).isZero();
            }
            assertThat(jdbc.queryForObject("""
                SELECT has_schema_privilege('docgrid_migrator','docgrid_vector','USAGE')
                   AND has_schema_privilege('docgrid_indexer','docgrid_vector','USAGE')
                   AND NOT has_schema_privilege('docgrid_migrator','docgrid_vector','CREATE')
                   AND NOT has_schema_privilege('docgrid_indexer','docgrid_vector','CREATE')
                   AND NOT has_schema_privilege('docgrid_app','docgrid_vector','USAGE')
                   AND NOT has_schema_privilege('docgrid_relay','docgrid_vector','USAGE')
                   AND NOT has_schema_privilege('docgrid_search_reader','docgrid_vector','USAGE')
                """, Boolean.class)).isTrue();
            var migrator = new JdbcTemplate(new DriverManagerDataSource(pg.getJdbcUrl(),
                "docgrid_migrator","synthetic-migrate-password-unique"));
            migrator.execute("CREATE TABLE docgrid_index.vector_probe (embedding docgrid_vector.vector(768) NOT NULL)");
            migrator.execute("INSERT INTO docgrid_index.vector_probe VALUES (array_fill(1::real, ARRAY[768])::docgrid_vector.vector)");
            assertThat(migrator.queryForObject("""
                SELECT docgrid_vector.vector_dims(embedding)
                FROM docgrid_index.vector_probe
                """, Integer.class)).isEqualTo(768);
            assertThat(migrator.queryForObject("""
                SELECT embedding OPERATOR(docgrid_vector.<=>) embedding
                FROM docgrid_index.vector_probe
                """, Double.class)).isZero();
            migrator.execute("""
                CREATE INDEX vector_probe_hnsw ON docgrid_index.vector_probe
                USING hnsw (embedding docgrid_vector.vector_cosine_ops)
                """);
        }
    }
}
