package com.codeforgelabs.docgrid;

import com.codeforgelabs.docgrid.document.application.DocumentExtractionService.Extraction;
import com.codeforgelabs.docgrid.processing.DocumentProcessor.Outcome;
import com.codeforgelabs.docgrid.storage.LocalJobResultStorage;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@Timeout(30)
class LocalJobResultStorageTests {

    @TempDir
    Path temp;

    private final JsonMapper json =
            JsonMapper.builder().build();

    private final UUID documentId = UUID.randomUUID();

    private Path root() {
        return temp.resolve("storage");
    }

    private LocalJobResultStorage storage() {
        return new LocalJobResultStorage(
                root().toString(), json);
    }

    private Extraction extraction(String text) {
        return new Extraction(
                documentId, Outcome.EXTRACTED, text);
    }

    @Test
    void publishesValidJsonWithExactContent()
            throws Exception {

        UUID job = UUID.randomUUID();
        UUID token = UUID.randomUUID();

        String text = "Line 1\nLine 2\t\"quoted\" \u20ac";

        var published = storage().publish(
                job, token, extraction(text));

        assertThat(published.key()).isEqualTo(
                "job-results/" + job + "/"
                        + token + "/result.json");

        Path target = root().resolve(published.key());

        assertThat(target).isRegularFile();

        var result = json.readValue(
                Files.readAllBytes(target),
                LocalJobResultStorage.ResultEnvelope.class);

        assertThat(result.schemaVersion()).isEqualTo(1);
        assertThat(result.jobId()).isEqualTo(job);
        assertThat(result.leaseToken()).isEqualTo(token);
        assertThat(result.documentId()).isEqualTo(documentId);
        assertThat(result.outcome()).isEqualTo("EXTRACTED");
        assertThat(result.text()).isEqualTo(text);

        assertThat(target.resolveSibling("result.part"))
                .doesNotExist();
    }

    @Test
    void reportsExactByteCountAndDigest()
            throws Exception {

        var published = storage().publish(
                UUID.randomUUID(),
                UUID.randomUUID(),
                extraction("Digest fixture"));

        byte[] bytes = Files.readAllBytes(
                root().resolve(published.key()));

        String expected = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256")
                        .digest(bytes));

        assertThat(published.sizeBytes())
                .isEqualTo(bytes.length);

        assertThat(published.sha256())
                .isEqualTo(expected);
    }

    @Test
    void duplicatePublicationCannotOverwriteResult()
            throws Exception {

        UUID job = UUID.randomUUID();
        UUID token = UUID.randomUUID();

        var store = storage();

        var first = store.publish(
                job, token, extraction("Original"));

        Path target = root().resolve(first.key());

        byte[] before = Files.readAllBytes(target);

        assertThatThrownBy(() -> store.publish(
                job, token, extraction("Replacement")))
                .isInstanceOf(FileAlreadyExistsException.class);

        assertThat(Files.readAllBytes(target))
                .containsExactly(before);
    }

    @Test
    void concurrentPublicationOfSameAttemptHasOneWinner()
            throws Exception {

        UUID job = UUID.randomUUID();
        UUID token = UUID.randomUUID();

        var store = storage();
        var barrier = new CyclicBarrier(2);

        try (var executor = Executors.newFixedThreadPool(2)) {

            var first = executor.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);

                return tryPublish(
                        store, job, token, "First");
            });

            var second = executor.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);

                return tryPublish(
                        store, job, token, "Second");
            });

            String a = first.get(10, TimeUnit.SECONDS);
            String b = second.get(10, TimeUnit.SECONDS);

            assertThat(a.equals("REJECTED")
                    ^ b.equals("REJECTED")).isTrue();

            String winner = a.equals("REJECTED") ? b : a;

            Path target = root().resolve(
                    LocalJobResultStorage.keyFor(job, token));

            var result = json.readValue(
                    Files.readAllBytes(target),
                    LocalJobResultStorage.ResultEnvelope.class);

            assertThat(result.text()).isEqualTo(winner);

            assertThat(target.resolveSibling("result.part"))
                    .doesNotExist();
        }
    }

    @Test
    void differentAttemptsRemainIsolated()
            throws Exception {

        UUID job = UUID.randomUUID();

        var store = storage();

        var first = store.publish(
                job, UUID.randomUUID(), extraction("First"));

        var second = store.publish(
                job, UUID.randomUUID(), extraction("Second"));

        assertThat(first.key()).isNotEqualTo(second.key());

        assertThat(readText(first.key())).isEqualTo("First");
        assertThat(readText(second.key())).isEqualTo("Second");
    }

    @Test
    void concurrentJobsRemainIsolated()
            throws Exception {

        var store = storage();
        var barrier = new CyclicBarrier(2);

        try (var executor = Executors.newFixedThreadPool(2)) {

            var first = executor.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);

                return store.publish(
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        extraction("Job A"));
            });

            var second = executor.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);

                return store.publish(
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        extraction("Job B"));
            });

            var a = first.get(10, TimeUnit.SECONDS);
            var b = second.get(10, TimeUnit.SECONDS);

            assertThat(a.key()).isNotEqualTo(b.key());

            assertThat(readText(a.key())).isEqualTo("Job A");
            assertThat(readText(b.key())).isEqualTo("Job B");
        }
    }

    @Test
    void rejectsOversizedTextBeforeCreatingArtifacts() {

        String text = "x".repeat(8 * 1024 * 1024 + 1);

        assertThatThrownBy(() -> storage().publish(
                UUID.randomUUID(),
                UUID.randomUUID(),
                extraction(text)))
                .isInstanceOf(IOException.class);

        assertThat(root()).doesNotExist();
    }

    @Test
    void rejectsOversizedSerializedJson()
            throws Exception {

        // Each control character expands to six JSON bytes.
        String text = "\u0001".repeat(2 * 1024 * 1024);

        assertThatThrownBy(() -> storage().publish(
                UUID.randomUUID(),
                UUID.randomUUID(),
                extraction(text)))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Serialized result");

        assertThat(root()).doesNotExist();
    }

    @Test
    void rejectsSymbolicLinkNamespace()
            throws Exception {

        Files.createDirectories(root());

        Path outside = Files.createDirectory(
                temp.resolve("outside"));

        Path link = root().resolve("job-results");

        try {
            Files.createSymbolicLink(link, outside);

        } catch (IOException | UnsupportedOperationException
                | SecurityException unavailable) {

            assumeTrue(false,
                    "Symbolic links unavailable: "
                            + unavailable.getClass().getSimpleName());
        }

        assertThatThrownBy(() -> storage().publish(
                UUID.randomUUID(),
                UUID.randomUUID(),
                extraction("Must not escape")))
                .isInstanceOf(IOException.class);

        assertThat(Files.isSymbolicLink(link)).isTrue();

        try (var files = Files.list(outside)) {
            assertThat(files.count()).isZero();
        }
    }

    @Test
    void persistsOcrRequiredWithoutInventingText()
            throws Exception {

        var published = storage().publish(
                UUID.randomUUID(),
                UUID.randomUUID(),
                new Extraction(
                        documentId,
                        Outcome.OCR_REQUIRED,
                        ""));

        var result = json.readValue(
                Files.readAllBytes(
                        root().resolve(published.key())),
                LocalJobResultStorage.ResultEnvelope.class);

        assertThat(result.outcome()).isEqualTo("OCR_REQUIRED");
        assertThat(result.text()).isEmpty();
    }

    @Test
    void preservesPreexistingStagingArtifact()
            throws Exception {

        UUID job = UUID.randomUUID();
        UUID token = UUID.randomUUID();

        Path target = root().resolve(
                LocalJobResultStorage.keyFor(job, token));

        Files.createDirectories(target.getParent());

        Path staging = target.resolveSibling("result.part");

        Files.writeString(staging, "Existing staging bytes");

        assertThatThrownBy(() -> storage().publish(
                job, token, extraction("Replacement")))
                .isInstanceOf(FileAlreadyExistsException.class);

        assertThat(Files.readString(staging))
                .isEqualTo("Existing staging bytes");

        assertThat(target).doesNotExist();
    }

    @Test
    void rejectsNonDirectoryNamespace()
            throws Exception {

        Files.createDirectories(root());

        Path namespace = root().resolve("job-results");

        Files.writeString(namespace, "Existing file");

        assertThatThrownBy(() -> storage().publish(
                UUID.randomUUID(),
                UUID.randomUUID(),
                extraction("Result")))
                .isInstanceOf(IOException.class);

        assertThat(Files.readString(namespace))
                .isEqualTo("Existing file");
    }

    private String readText(String key) throws IOException {

        return json.readValue(
                Files.readAllBytes(root().resolve(key)),
                LocalJobResultStorage.ResultEnvelope.class)
                .text();
    }

    private String tryPublish(
            LocalJobResultStorage store,
            UUID job,
            UUID token,
            String text) throws IOException {

        try {
            store.publish(job, token, extraction(text));
            return text;

        } catch (FileAlreadyExistsException rejected) {
            return "REJECTED";
        }
    }
}
