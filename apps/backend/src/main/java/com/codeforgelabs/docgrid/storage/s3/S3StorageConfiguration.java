package com.codeforgelabs.docgrid.storage.s3;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@Profile("dev")
@ConditionalOnProperty(name = "docgrid.storage.provider", havingValue = "s3")
public class S3StorageConfiguration {
    @Bean(destroyMethod = "close")
    S3Client docgridS3Api(
            @Value("${docgrid.storage.s3.credentials-directory}") String directory)
            throws IOException {
        return client(directory, "api");
    }

    @Bean(destroyMethod = "close")
    S3Client docgridS3Worker(
            @Value("${docgrid.storage.s3.credentials-directory}") String directory)
            throws IOException {
        return client(directory, "worker");
    }

    @Bean(destroyMethod = "close")
    S3Client docgridS3Recovery(
            @Value("${docgrid.storage.s3.credentials-directory}") String directory)
            throws IOException {
        return client(directory, "recovery");
    }

    @Bean
    S3UploadStorage s3UploadStorage(
            @Value("${docgrid.storage.root}") String root,
            @Qualifier("docgridS3Api") S3Client api,
            @Qualifier("docgridS3Recovery") S3Client recovery) {
        return new S3UploadStorage(root, api, recovery);
    }

    @Bean
    S3OriginalDocumentReader s3OriginalDocumentReader(
            @Qualifier("docgridS3Api") S3Client api) {
        return new S3OriginalDocumentReader(api);
    }

    @Bean
    S3JobResultStorage s3JobResultStorage(
            @Qualifier("docgridS3Worker") S3Client worker, JsonMapper json) {
        return new S3JobResultStorage(worker, json);
    }

    private static S3Client client(String directory, String role) throws IOException {
        Path path = Path.of(directory);
        if (!path.isAbsolute()) {
            throw new IOException("Absolute S3 credential directory required");
        }
        return S3ClientFactory.create(new S3StorageProperties(
                URI.create("http://127.0.0.1:8333"), "us-east-1",
                path.resolve("docgrid-" + role + ".json")), role);
    }
}
