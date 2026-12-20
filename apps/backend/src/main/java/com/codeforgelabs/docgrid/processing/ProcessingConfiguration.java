package com.codeforgelabs.docgrid.processing;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile("dev")
class ProcessingConfiguration {

    @Bean
    ExtractionCapacity extractionCapacity(
            @Value("${docgrid.extraction.slots:2}")
            int slots) {

        return new ExtractionCapacity(slots);
    }

    @Bean
    DocumentProcessor documentProcessor() {
        return new PdfTextProcessor();
    }
}
