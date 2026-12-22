package com.codeforgelabs.docgrid.storage.s3;

import com.codeforgelabs.docgrid.storage.PublishedResult;
import com.codeforgelabs.docgrid.storage.PublishedResultVerifier;
import com.codeforgelabs.docgrid.storage.PublishedResultReader;
import com.codeforgelabs.docgrid.storage.ResultContent;
import java.util.Optional;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

@Component
@Profile("dev")
@ConditionalOnProperty(name = "docgrid.jobs.remote.enabled", havingValue = "true")
public final class S3PublishedResultVerifier implements PublishedResultVerifier, PublishedResultReader {
    private final S3Client api;
    private final int maxTextBytes;
    private final JsonMapper json = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    public S3PublishedResultVerifier(@Qualifier("docgridS3Api") S3Client api,
            @Value("${docgrid.extraction.max-text-bytes:1048576}") int maxTextBytes) {
        if (maxTextBytes < 1) throw new IllegalArgumentException("Invalid result text limit");
        this.api = api;
        this.maxTextBytes = maxTextBytes;
    }

    @Override
    public boolean verify(UUID job, UUID token, UUID documentId, PublishedResult result) throws IOException {
        return readVerified(job, token, documentId, result).isPresent();
    }

    @Override
    public Optional<ResultContent> readVerified(UUID job, UUID token, UUID documentId, PublishedResult result) throws IOException {
        if (!PublishedResult.keyFor(job, token).equals(result.key())) return Optional.empty();
        byte[] bytes;
        try (var stream = api.getObject(r -> r.bucket("docgrid-results").key(result.key()))) {
            if (stream.response().contentLength() == null
                    || stream.response().contentLength() != result.sizeBytes()) {
                stream.abort();
                return Optional.empty();
            }
            bytes = stream.readNBytes(Math.toIntExact(result.sizeBytes()) + 1);
            if (bytes.length != result.sizeBytes()) {
                stream.abort();
                return Optional.empty();
            }
        } catch (S3Exception failure) {
            if (failure.statusCode() == 404) return Optional.empty();
            throw new IOException("Published result unavailable", failure);
        } catch (SdkException failure) {
            throw new IOException("Published result unavailable", failure);
        }
        if (!result.sha256().equals(sha256(bytes))) return Optional.empty();
        S3JobResultStorage.Envelope envelope;
        try {
            envelope = json.readValue(bytes, S3JobResultStorage.Envelope.class);
        } catch (Exception invalid) {
            return Optional.empty();
        }
        boolean valid = envelope != null && envelope.schemaVersion() == 1
                && job.equals(envelope.jobId()) && token.equals(envelope.leaseToken())
                && documentId.equals(envelope.documentId())
                && envelope.text() != null
                && envelope.text().getBytes(StandardCharsets.UTF_8).length <= maxTextBytes
                && (("EXTRACTED".equals(envelope.outcome()) && !envelope.text().isBlank())
                    || ("OCR_REQUIRED".equals(envelope.outcome()) && envelope.text().isEmpty()));
        return valid ? Optional.of(new ResultContent(envelope.documentId(), envelope.outcome(), envelope.text())) : Optional.empty();
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
