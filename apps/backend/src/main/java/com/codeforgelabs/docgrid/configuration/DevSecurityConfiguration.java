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
            @Value("${DOCGRID_DEV_SECOND_PASSWORD:}") String secondPassword) {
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
        return users;
    }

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
