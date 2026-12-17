package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.codeforgelabs.docgrid.document.application.DocumentExtractionService;
import com.codeforgelabs.docgrid.document.application.DocumentReadService;
import java.io.InterruptedIOException;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class DocumentExtractionServiceTests {
    private static final UUID DOCUMENT = UUID.randomUUID();

    @Test
    void cancelsTheProcessorWhenTheLocalDeadlineExpires() throws InterruptedException {
        var interrupted = new CountDownLatch(1);
        var service = new DocumentExtractionService(documents(), path -> {
            try {
                new CountDownLatch(1).await();
                throw new AssertionError("The fixture must be cancelled");
            } catch (InterruptedException failure) {
                interrupted.countDown();
                throw new InterruptedIOException();
            }
        }, 500);
        try {
            assertThatThrownBy(() -> service.extract("owner", DOCUMENT)).isInstanceOfSatisfying(
                    ResponseStatusException.class, error -> {
                        assertThat(error.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
                        assertThat(error.getReason()).contains("time limit");
                    });
            assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
        } finally {
            service.stop();
        }
    }

    @Test
    void rejectsAdditionalWorkWhileBothWorkersAreOccupied() throws Exception {
        var started = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var service = new DocumentExtractionService(documents(), path -> {
            started.countDown();
            try {
                release.await();
                return "text";
            } catch (InterruptedException failure) {
                throw new InterruptedIOException();
            }
        }, 5000);
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = callers.submit(() -> service.extract("owner", DOCUMENT));
            var second = callers.submit(() -> service.extract("owner", DOCUMENT));
            try {
                assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> service.extract("owner", DOCUMENT)).isInstanceOfSatisfying(
                        ResponseStatusException.class, error ->
                                assertThat(error.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
            } finally {
                release.countDown();
            }
            assertThat(first.get(2, TimeUnit.SECONDS).text()).isEqualTo("text");
            assertThat(second.get(2, TimeUnit.SECONDS).text()).isEqualTo("text");
        } finally {
            service.stop();
        }
    }

    private static DocumentReadService documents() {
        var documents = mock(DocumentReadService.class);
        when(documents.originalPath("owner", DOCUMENT)).thenReturn(Path.of("synthetic.pdf"));
        return documents;
    }
}
