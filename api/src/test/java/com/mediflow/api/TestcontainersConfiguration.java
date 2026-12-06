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
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    /** Keep the major version in step with the RDS instance. */
    static final DockerImageName IMAGE = DockerImageName.parse("postgres:17.12");

    private static final PostgreSQLContainer POSTGRES = new SharedPostgreSQLContainer(IMAGE)
            // Replaces the image's default command, so fsync=off (fast tests) must be repeated.
            // Terse verbosity keeps the DETAIL lines with row values (test data is treated as PHI)
            // out of the container log.
            .withCommand("postgres", "-c", "fsync=off", "-c", "log_error_verbosity=terse");

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgres() {
        return POSTGRES;
    }

    /**
     * Spring Boot stops a container bean when its application context closes (for example on
     * {@code @DirtiesContext} or when the context cache evicts it). Every context shares this one
     * instance, so that would pull the database out from under all the others. Stopping is left to
     * Testcontainers' Ryuk, which removes the container when the JVM exits.
     */
    private static final class SharedPostgreSQLContainer extends PostgreSQLContainer {

        SharedPostgreSQLContainer(DockerImageName image) {
            super(image);
        }

        @Override
        public void stop() {
            // Intentionally empty: see the class comment.
        }
    }
}
