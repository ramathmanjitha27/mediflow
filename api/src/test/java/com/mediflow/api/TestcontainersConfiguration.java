package com.mediflow.api;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The PostgreSQL that every database test runs against: the same major version as production
 * (RDS), started once per JVM and shared by all cached application contexts. Import it with
 * {@code @Import(TestcontainersConfiguration.class)}.
 *
 * <p>Do not use {@code @DirtiesContext} in database tests: closing a context stops this container.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    /** Keep in step with the PostgreSQL major version of the RDS instance. */
    static final DockerImageName IMAGE = DockerImageName.parse("postgres:17");

    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(IMAGE)
            // Replaces the image's default command, so fsync=off (fast tests) must be repeated.
            // Terse verbosity keeps the DETAIL lines with row values (test data is treated as PHI)
            // out of the container log.
            .withCommand("postgres", "-c", "fsync=off", "-c", "log_error_verbosity=terse");

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgres() {
        return POSTGRES;
    }
}
