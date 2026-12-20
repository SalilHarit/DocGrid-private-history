package com.codeforgelabs.docgrid.storage;

import java.nio.file.Path;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration
@Profile("dev")
public class ObjectFileLockConfiguration {

    @Bean
    ObjectFileLock objectFileLock(
            @Value("${docgrid.storage.root}") String storageRoot) {
        return new ObjectFileLock(Path.of(storageRoot));
    }
}