package com.codeforgelabs.docgrid.processing;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile("dev")
class ProcessingConfiguration {

    @Bean
    DocumentProcessor documentProcessor() {
        return new PdfTextProcessor();
    }
}
