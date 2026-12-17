package com.codeforgelabs.docgrid.configuration;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CsrfException;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@Profile("dev")
class DevSecurityConfiguration {
    @Bean
    SecurityFilterChain devSecurity(HttpSecurity http, JsonMapper json) throws Exception {
        http.authorizeHttpRequests(requests -> requests
                .requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
                .anyRequest().authenticated());
        http.httpBasic(basic -> basic.authenticationEntryPoint((request, response, failure) ->
                writeProblem(response, json, HttpStatus.UNAUTHORIZED)));
        http.exceptionHandling(errors -> errors
                .authenticationEntryPoint((request, response, failure) ->
                        writeProblem(response, json, HttpStatus.UNAUTHORIZED))
                .accessDeniedHandler((request, response, failure) -> {
                    HttpStatus status = failure instanceof CsrfException
                            && request.getHeader(HttpHeaders.AUTHORIZATION) == null
                            ? HttpStatus.UNAUTHORIZED : HttpStatus.FORBIDDEN;
                    writeProblem(response, json, status);
                }));
        return http.build();
    }

    private static void writeProblem(HttpServletResponse response, JsonMapper json, HttpStatus status)
            throws IOException {
        if (status == HttpStatus.UNAUTHORIZED) {
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"DocGrid dev\"");
        }
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        json.writeValue(response.getOutputStream(), ProblemDetail.forStatus(status));
    }
}
