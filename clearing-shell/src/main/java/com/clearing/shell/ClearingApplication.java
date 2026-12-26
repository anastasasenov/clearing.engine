package com.clearing.shell;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.TimeZone;

/**
 * Spring Boot application entry point for the Imperative Shell ({@code clearing-shell}).
 *
 * <p>Architectural role:
 * <ul>
 *   <li>Bootstraps external I/O adapters (Apache Kafka listeners, PostgreSQL JDBC persistence,
 *       Flyway migrations, and Central Bank / Sanctions REST clients).</li>
 *   <li>Wires the pure, framework-free Functional Core ({@code clearing-core}) into the
 *       Spring application context via {@code EngineWiringConfig}.</li>
 *   <li>Forces {@code UTC} as the process-wide default {@link TimeZone} before container startup
 *       to eliminate host-OS timezone drift across distributed clearing nodes.</li>
 * </ul>
 */
@SpringBootApplication
@EnableScheduling
public class ClearingApplication {

    public static void main(String[] args) {
        // Enforce deterministic UTC timezone across the entire JVM prior to Spring startup
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        SpringApplication.run(ClearingApplication.class, args);
    }
}
