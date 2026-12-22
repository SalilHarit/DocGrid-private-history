package com.codeforgelabs.docgrid.configuration;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CsrfException;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@Profile("dev")
class DevSecurityConfiguration {
    @Bean
    PasswordEncoder devPasswordEncoder() {
        return Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8();
    }

    @Bean
    UserDetailsService devUsers(PasswordEncoder encoder,
            @Value("${spring.security.user.name:user}") String username,
            @Value("${spring.security.user.password}") String password,
            @Value("${DOCGRID_DEV_SECOND_USER:}") String secondUser,
            @Value("${DOCGRID_DEV_SECOND_PASSWORD:}") String secondPassword,
            @Value("${DOCGRID_WORKER_USER:}") String worker,
            @Value("${DOCGRID_WORKER_PASSWORD:}") String workerPassword,
            @Value("${DOCGRID_WORKER_SECOND_USER:}") String secondWorker,
            @Value("${DOCGRID_WORKER_SECOND_PASSWORD:}") String secondWorkerPassword,
            @Value("${DOCGRID_INDEXER_USER:}") String indexer,
            @Value("${DOCGRID_INDEXER_PASSWORD:}") String indexerPassword) {
        if (username.isBlank() || password.isBlank()) {
            throw new IllegalArgumentException("The primary dev user requires a username and password");
        }
        var users = new InMemoryUserDetailsManager(
                User.withUsername(username).password(encoder.encode(password)).roles("USER").build());
        if (!secondUser.isEmpty() || !secondPassword.isEmpty()) {
            if (secondUser.isBlank() || secondPassword.isBlank() || secondUser.equalsIgnoreCase(username)
                    || secondPassword.equals(password)) {
                throw new IllegalArgumentException("The second dev user requires a distinct username and password");
            }
            users.createUser(User.withUsername(secondUser).password(encoder.encode(secondPassword)).roles("USER").build());
        }
        if (!worker.isEmpty() || !workerPassword.isEmpty()) {
            if (!worker.matches("[a-zA-Z0-9_-]{1,64}") || workerPassword.length() < 32
                    || users.userExists(worker) || workerPassword.equals(password)
                    || workerPassword.equals(secondPassword)) {
                throw new IllegalArgumentException("Distinct worker credentials required");
            }
            users.createUser(User.withUsername(worker).password(encoder.encode(workerPassword)).roles("WORKER").build());
        }
        if (!secondWorker.isEmpty() || !secondWorkerPassword.isEmpty()) {
            if (worker.isEmpty() || !secondWorker.matches("[a-zA-Z0-9_-]{1,64}")
                    || secondWorkerPassword.length() < 32 || users.userExists(secondWorker)
                    || secondWorkerPassword.equals(password) || secondWorkerPassword.equals(secondPassword)
                    || secondWorkerPassword.equals(workerPassword)) {
                throw new IllegalArgumentException("Distinct second worker credentials required");
            }
            users.createUser(User.withUsername(secondWorker)
                    .password(encoder.encode(secondWorkerPassword)).roles("WORKER").build());
        }
        if (!indexer.isEmpty() || !indexerPassword.isEmpty()) {
            if (!indexer.matches("[a-zA-Z0-9_-]{1,64}") || indexerPassword.length() < 32
                    || users.userExists(indexer) || indexerPassword.equals(password)
                    || indexerPassword.equals(secondPassword) || indexerPassword.equals(workerPassword)
                    || indexerPassword.equals(secondWorkerPassword)) {
                throw new IllegalArgumentException("Distinct indexer credentials required");
            }
            users.createUser(User.withUsername(indexer)
                    .password(encoder.encode(indexerPassword)).roles("INDEXER").build());
        }
        return users;
    }

    @Bean
    SecurityFilterChain devSecurity(HttpSecurity http, JsonMapper json) throws Exception {
        http.authorizeHttpRequests(requests -> requests
                .requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
                .requestMatchers("/internal/v1/jobs/**").hasRole("WORKER")
                .requestMatchers("/internal/v1/index/**").hasRole("INDEXER")
                .anyRequest().hasRole("USER"));
        http.csrf(csrf -> csrf.ignoringRequestMatchers("/internal/v1/jobs/**"));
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
