package com.clinicagent.clinic.ed;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Loads the ED workflow config once at startup; an invalid config stops the application. */
@Configuration
public class EdConfiguration {

    @Bean
    EdConfig edConfig(@Value("${ed.config:ed/ed-workflow.yml}") String resource) {
        return EdConfig.loadClasspath(resource);
    }
}
