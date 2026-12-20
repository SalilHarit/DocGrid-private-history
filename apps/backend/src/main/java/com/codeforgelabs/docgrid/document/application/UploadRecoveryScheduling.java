package com.codeforgelabs.docgrid.document.application;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@Profile("dev")
@EnableScheduling
@ConditionalOnProperty(
        prefix = "docgrid.recovery.scheduling",
        name = "enabled",
        havingValue = "true")
public class UploadRecoveryScheduling {

    private final UploadRecoveryWorker worker;

    public UploadRecoveryScheduling(UploadRecoveryWorker worker) {
        this.worker = worker;
    }

    @Scheduled(
            initialDelayString =
                    "${docgrid.recovery.scheduling.initial-delay-ms:30000}",
            fixedDelayString =
                    "${docgrid.recovery.scheduling.fixed-delay-ms:30000}")
    public void recoverEligibleUploads() {
        worker.runBatch();
    }
}
