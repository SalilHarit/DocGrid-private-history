package com.codeforgelabs.docgrid;

import com.codeforgelabs.docgrid.document.application.UploadRecoveryScheduling;
import com.codeforgelabs.docgrid.document.application.UploadRecoveryWorker;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class UploadRecoverySchedulingTests {

    private AnnotationConfigApplicationContext startContext(
            String profile,
            Map<String, Object> properties,
            UploadRecoveryWorker worker) {

        var context = new AnnotationConfigApplicationContext();

        try {
            context.getEnvironment().setActiveProfiles(profile);

            context.getEnvironment().getPropertySources().addFirst(
                    new MapPropertySource("scheduler-test", properties));

            context.registerBean(
                    UploadRecoveryWorker.class,
                    () -> worker);

            context.register(UploadRecoveryScheduling.class);
            context.refresh();

            return context;
        } catch (RuntimeException failure) {
            context.close();
            throw failure;
        }
    }

    @Test
    void schedulingIsDisabledByDefault() {
        var worker = mock(UploadRecoveryWorker.class);

        try (var context = startContext(
                "dev", Map.of(), worker)) {

            assertThat(context.getBeansOfType(
                    UploadRecoveryScheduling.class)).isEmpty();

            verifyNoInteractions(worker);
        }
    }

    @Test
    void schedulingCanBeExplicitlyDisabled() {
        var worker = mock(UploadRecoveryWorker.class);

        try (var context = startContext(
                "dev",
                Map.of("docgrid.recovery.scheduling.enabled", "false"),
                worker)) {

            assertThat(context.getBeansOfType(
                    UploadRecoveryScheduling.class)).isEmpty();

            verifyNoInteractions(worker);
        }
    }

    @Test
    void enabledSchedulerInvokesWorkerRepeatedly() {
        var worker = mock(UploadRecoveryWorker.class);

        try (var context = startContext(
                "dev",
                Map.of(
                    "docgrid.recovery.scheduling.enabled", "true",
                    "docgrid.recovery.scheduling.initial-delay-ms", "25",
                    "docgrid.recovery.scheduling.fixed-delay-ms", "50"),
                worker)) {

            assertThat(context.getBeansOfType(
                    UploadRecoveryScheduling.class)).hasSize(1);

            verify(worker, timeout(5000).atLeast(2)).runBatch();
        }
    }

    @Test
    void schedulingRemainsDisabledOutsideDevProfile() {
        var worker = mock(UploadRecoveryWorker.class);

        try (var context = startContext(
                "scheduler-test-non-dev",
                Map.of("docgrid.recovery.scheduling.enabled", "true"),
                worker)) {

            assertThat(context.getBeansOfType(
                    UploadRecoveryScheduling.class)).isEmpty();

            verifyNoInteractions(worker);
        }
    }
}
