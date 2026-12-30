package io.queryforge.backend.common.security.configuration;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.common.security.model.AccessCredentials;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.annotation.web.configurers.CsrfConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.oauth2.core.DefaultOAuth2AuthenticatedPrincipal;
import org.springframework.security.oauth2.server.resource.introspection.BadOpaqueTokenException;
import org.springframework.security.oauth2.server.resource.introspection.OpaqueTokenIntrospector;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.logout.HttpStatusReturningLogoutSuccessHandler;
import org.springframework.security.web.util.matcher.RequestMatcher;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * People log in with a session. MCP clients and the Python pipeline send a fixed bearer token, which opens only the one
 * endpoint each of them uses. No CORS rule is needed: the screens are served from the same origin, also through Vite.
 */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
@RequiredArgsConstructor
public class SecurityConfiguration {

    private static final String RETRIEVAL_EVAL_PATH = "/api/rag/eval/retrieval";
    private final AccessCredentials credentials;
    private final ObjectMapper objectMapper;

    @Bean
    @Order(1)
    SecurityFilterChain mcpSecurity(HttpSecurity http) throws Exception {
        return bearerOnly(http.securityMatcher("/mcp", "/mcp/**"), "mcp-client", credentials.mcpToken());
    }

    @Bean
    @Order(2)
    SecurityFilterChain pipelineSecurity(HttpSecurity http) throws Exception {
        // Without a bearer token the endpoint belongs to the logged-in administrator like the other APIs.
        RequestMatcher pipelineCall = request -> RETRIEVAL_EVAL_PATH.equals(request.getServletPath())
                && request.getHeader(HttpHeaders.AUTHORIZATION) != null;
        return bearerOnly(http.securityMatcher(pipelineCall), "pipeline", credentials.pipelineToken());
    }

    @Bean
    @Order(3)
    SecurityFilterChain adminSecurity(HttpSecurity http) throws Exception {
        return http
                .authorizeHttpRequests(requests -> requests
                        .dispatcherTypeMatchers(DispatcherType.FORWARD, DispatcherType.ERROR).permitAll()
                        // The screens hold no data. They show the login form until the APIs accept the session.
                        .requestMatchers(HttpMethod.GET, "/", "/admin/**", "/react/**", "/favicon.ico").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/auth/session", "/actuator/health/**").permitAll()
                        .anyRequest().hasRole("ADMIN"))
                .csrf(CsrfConfigurer::spa)
                .formLogin(login -> login
                        .loginPage("/admin")
                        .loginProcessingUrl("/api/auth/login")
                        .successHandler((request, response, authentication) ->
                                response.setStatus(HttpStatus.NO_CONTENT.value()))
                        .failureHandler((request, response, exception) -> {
                            if (credentials.loginConfigured()) {
                                writeProblem(request, response, HttpStatus.UNAUTHORIZED, "LOGIN_FAILED",
                                        "아이디 또는 비밀번호가 맞지 않습니다.");
                            } else {
                                writeProblem(request, response, HttpStatus.SERVICE_UNAVAILABLE, "LOGIN_NOT_CONFIGURED",
                                        "관리자 비밀번호가 설정되지 않아 로그인할 수 없습니다.");
                            }
                        }))
                .logout(logout -> logout
                        .logoutUrl("/api/auth/logout")
                        .logoutSuccessHandler(new HttpStatusReturningLogoutSuccessHandler(HttpStatus.NO_CONTENT)))
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, exception) -> writeLoginRequired(request, response))
                        .accessDeniedHandler((request, response, exception) -> {
                            // The CSRF check runs first. Without a session the missing login is the real reason.
                            if (SecurityContextHolder.getContext().getAuthentication() == null) {
                                writeLoginRequired(request, response);
                            } else {
                                writeProblem(request, response, HttpStatus.FORBIDDEN, "REQUEST_FORBIDDEN",
                                        "요청을 확인할 수 없습니다. 화면을 새로고침한 뒤 다시 시도하세요.");
                            }
                        }))
                .build();
    }

    private void writeLoginRequired(HttpServletRequest request, HttpServletResponse response) throws IOException {
        writeProblem(request, response, HttpStatus.UNAUTHORIZED, "LOGIN_REQUIRED", "로그인이 필요합니다.");
    }

    @Bean
    UserDetailsService adminAccount() {
        if (!credentials.loginConfigured()) {
            return new InMemoryUserDetailsManager();
        }
        return new InMemoryUserDetailsManager(User.withUsername(credentials.adminUsername())
                .password(credentials.adminPasswordHash()).roles("ADMIN").build());
    }

    private SecurityFilterChain bearerOnly(HttpSecurity http, String client, String token) throws Exception {
        return http
                .authorizeHttpRequests(requests -> requests.anyRequest().authenticated())
                // Browsers do not add this header on their own, so a foreign page cannot forge the request.
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .oauth2ResourceServer(server -> server
                        .opaqueToken(opaque -> opaque.introspector(fixedToken(client, token)))
                        .authenticationEntryPoint((request, response, exception) -> {
                            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
                            writeProblem(request, response, HttpStatus.UNAUTHORIZED, "ACCESS_TOKEN_REQUIRED",
                                    "Authorization 헤더에 올바른 접근 토큰이 필요합니다.");
                        }))
                .build();
    }

    private OpaqueTokenIntrospector fixedToken(String client, String expected) {
        return token -> {
            if (expected == null || !MessageDigest.isEqual(
                    expected.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8))) {
                throw new BadOpaqueTokenException("unknown token");
            }
            return new DefaultOAuth2AuthenticatedPrincipal(client, Map.of("sub", client), List.of());
        };
    }

    /** Same fields as the ProblemDetail of the controllers. */
    private void writeProblem(
            HttpServletRequest request, HttpServletResponse response, HttpStatus status, String code, String detail
    ) throws IOException {
        Map<String, Object> problem = new LinkedHashMap<>();
        problem.put("title", status.getReasonPhrase());
        problem.put("status", status.value());
        problem.put("detail", detail);
        problem.put("instance", request.getRequestURI());
        problem.put("code", code);
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        objectMapper.writeValue(response.getOutputStream(), problem);
    }
}
