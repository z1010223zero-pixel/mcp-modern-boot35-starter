package com.example.conformance;

import java.net.InetAddress;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.web.ServerProperties;
import org.springframework.stereotype.Component;

/**
 * Loopback-only test harness for verifying {@code mcp-modern-boot35-starter}
 * against the official {@code @modelcontextprotocol/conformance} test runner.
 */
@SpringBootApplication
public class ConformanceFixtureApplication {

    public static void main(String[] args) {
        SpringApplication.run(ConformanceFixtureApplication.class, args);
    }

    @Component
    static class LoopbackOnlyGuard implements InitializingBean {

        private final ServerProperties serverProperties;

        LoopbackOnlyGuard(ServerProperties serverProperties) {
            this.serverProperties = serverProperties;
        }

        @Override
        public void afterPropertiesSet() {
            InetAddress address = serverProperties.getAddress();
            if (address == null || !address.isLoopbackAddress()) {
                throw new IllegalStateException(
                    "Conformance fixture must bind strictly to a loopback address (127.0.0.1 / ::1), got: "
                        + (address != null ? address.getHostAddress() : "0.0.0.0/wildcard"));
            }
        }
    }
}
