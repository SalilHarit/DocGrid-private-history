package com.codeforgelabs.docgrid.embedding;

import java.net.URI;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Independent semantic embedding process.
 *
 * Owns the database connection configuration, model lifecycle,
 * polling loop and graceful shutdown.
 */
public final class EmbeddingMain {

    private static final int IDLE_MILLIS = 500;
    private static final int ERROR_BACKOFF_MILLIS = 1000;

    private EmbeddingMain() {}

    public static void main(String[] args) throws Exception {

        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));

        String url = required("DOCGRID_EVENT_DB_URL");
        String password = required("DOCGRID_DB_INDEXER_PASSWORD");

        URI ollamaUri = URI.create(required("DOCGRID_OLLAMA_URL"));

        var source = new DriverManagerDataSource(
            url,
            "docgrid_indexer",
            password
        );

        var jdbc = new JdbcTemplate(source);
        jdbc.setQueryTimeout(5);

        if (!"docgrid_indexer".equals(
                jdbc.queryForObject("SELECT current_user", String.class))) {
            throw new IllegalStateException(
                "Unexpected embedding database identity"
            );
        }

        // Verify that the restricted identity can access its work table.
        jdbc.execute("""
            SELECT job_id
            FROM docgrid_index.embedding_work
            LIMIT 0
            """);

        var stopped = new AtomicBoolean(false);
        Thread owner = Thread.currentThread();

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            stopped.set(true);

            // Do not interrupt an in-flight inference operation.
            // Its lease remains authoritative if the JVM must be killed.
            try {
                owner.join(40_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "embedding-shutdown"));

        try (var model = new LocalOllamaEmbedding(
                ollamaUri,
                EmbeddingWorkRepository.MODEL_SHA256)) {

            var repository = new EmbeddingWorkRepository(source);
            var executor = EmbeddingWorkExecutor.local(repository, model);

            System.out.println("DG015_EMBEDDING_STARTED");

            while (!stopped.get()
                    && !Thread.currentThread().isInterrupted()) {

                try {
                    var outcome = executor.runOne();

                    switch (outcome) {
                        case IDLE, RETRY_OR_FAILED ->
                            Thread.sleep(IDLE_MILLIS);

                        case EMBEDDED, STALE -> {
                            // Continue with the next durable claim.
                        }
                    }

                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();

                } catch (RuntimeException failure) {

                    LoggerFactory.getLogger(EmbeddingMain.class)
                        .warn(
                            "Embedding work cycle failed: {}",
                            failure.getClass().getSimpleName()
                        );

                    if (!stopped.get()) {
                        try {
                            Thread.sleep(ERROR_BACKOFF_MILLIS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            }
        }
    }

    private static String required(String name) {
        String value = System.getenv(name);

        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(
                "Missing environment variable: " + name
            );
        }

        return value;
    }
}
