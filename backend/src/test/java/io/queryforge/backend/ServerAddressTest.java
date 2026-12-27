package io.queryforge.backend;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.StandardEnvironment;

import java.net.InetAddress;

import static org.assertj.core.api.Assertions.assertThat;

class ServerAddressTest {

    @ParameterizedTest
    @CsvSource({"--SERVER_PORT=0, 127.0.0.1", "--SERVER_PORT=0 --SERVER_ADDRESS=0.0.0.0, 0.0.0.0"})
    void listensOnlyOnThisComputerUnlessConfigured(String arguments, String expected) throws Exception {
        SpringApplication application = new SpringApplication(ServerOnly.class);
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        application.setEnvironment(environment);

        try (var context = (ServletWebServerApplicationContext) application.run(arguments.split(" "))) {
            var connector = ((TomcatWebServer) context.getWebServer()).getTomcat().getConnector();
            assertThat(connector.getProperty("address")).isEqualTo(InetAddress.getByName(expected));
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(TomcatServletWebServerAutoConfiguration.class)
    static class ServerOnly {
    }
}
