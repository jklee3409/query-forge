package io.queryforge.backend.common.security;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/** MockMvc that sends every request as the logged-in administrator. SecurityIntegrationTest covers the login itself. */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@AutoConfigureMockMvc
@Import(AdminMockMvc.AdminRequests.class)
public @interface AdminMockMvc {

    @TestConfiguration(proxyBeanMethods = false)
    class AdminRequests {

        @Bean
        MockMvcBuilderCustomizer adminRequests() {
            return builder -> builder.defaultRequest(get("/").with(user("admin").roles("ADMIN")).with(csrf()));
        }
    }
}
