package com.codeforgelabs.docgrid.storage.s3;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class S3UploadSafetyTests {
    @TempDir Path temporary;

    @Test void ambiguousPutWithAbsentObjectCannotBeReclaimed() throws Exception {
        var api = mock(S3Client.class);
        var recovery = mock(S3Client.class);
        when(api.headObject(any(HeadObjectRequest.class)))
                .thenThrow(S3Exception.builder().statusCode(404).build());
        when(api.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenThrow(SdkClientException.create("Injected transport failure"));
        var storage = new S3UploadStorage(temporary.toString(), api, recovery);
        UUID object = UUID.randomUUID(), attempt = UUID.randomUUID();
        storage.prepareNewObject(object);
        try (var staged = storage.stage(new ByteArrayInputStream(new byte[]{1,2,3}), 10, object)) {
            assertThrows(IOException.class, () -> storage.promote(staged, object, attempt));
        }
        // Reconstruct the adapter, as after a process restart.
        var restarted = new S3UploadStorage(temporary.toString(), api, recovery);
        restarted.deleteStagedForRecovery(object);
        assertThrows(IOException.class, () -> restarted.deleteOriginalForRecovery(object, attempt));
        verifyNoInteractions(recovery);
    }

    @Test void foreignOwnerCannotBeDeleted() throws Exception {
        var api = mock(S3Client.class);
        var recovery = mock(S3Client.class);
        when(api.headObject(any(HeadObjectRequest.class))).thenReturn(
                HeadObjectResponse.builder().eTag("\"foreign\"")
                        .metadata(Map.of("upload-attempt-id", UUID.randomUUID().toString())).build());
        var storage = new S3UploadStorage(temporary.toString(), api, recovery);
        assertThrows(IOException.class, () -> storage.deleteOriginalForRecovery(
                UUID.randomUUID(), UUID.randomUUID()));
        verifyNoInteractions(recovery);
    }

    @Test void confirmedAbsenceWithoutPendingPutIsIdempotent() throws Exception {
        var api = mock(S3Client.class);
        var recovery = mock(S3Client.class);
        when(api.headObject(any(HeadObjectRequest.class)))
                .thenThrow(S3Exception.builder().statusCode(404).build());
        var storage = new S3UploadStorage(temporary.toString(), api, recovery);
        UUID object = UUID.randomUUID(), attempt = UUID.randomUUID();
        storage.prepareNewObject(object);
        storage.deleteOriginalForRecovery(object, attempt);
        storage.deleteOriginalForRecovery(object, attempt);
        verifyNoInteractions(recovery);
    }

    @Test void unauthorizedHeadIsNotTreatedAsAbsence() {
        var api = mock(S3Client.class);
        var recovery = mock(S3Client.class);
        when(api.headObject(any(HeadObjectRequest.class)))
                .thenThrow(S3Exception.builder().statusCode(403).build());
        var storage = new S3UploadStorage(temporary.toString(), api, recovery);
        assertThrows(IOException.class, () -> storage.prepareNewObject(UUID.randomUUID()));
        assertThrows(IOException.class, () -> storage.deleteOriginalForRecovery(
                UUID.randomUUID(), UUID.randomUUID()));
        verifyNoInteractions(recovery);
    }
}
