package com.mediflow.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Boots the full context against the Testcontainers Postgres, which runs the Flyway migrations,
 * and checks that the test database is set up like production.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class MediflowApiApplicationTests {

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void contextLoadsAndMigrationsCreateTables() {
        List<String> tables = jdbc.queryForList(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'",
                String.class);

        assertThat(tables).contains("patient", "doctor", "appointment", "flyway_schema_history");
    }

    @Test
    void databaseMatchesTheProductionMajorVersion() {
        String major = TestcontainersConfiguration.IMAGE.getVersionPart();
        assertThat(jdbc.queryForObject("SHOW server_version", String.class)).startsWith(major + ".");
    }

    @Test
    void databaseKeepsRowValuesOutOfItsLog() {
        assertThat(jdbc.queryForObject("SHOW log_error_verbosity", String.class)).isEqualToIgnoringCase("terse");
    }

    @Test
    void btreeGistExtensionIsInstalledForTheOverlapConstraints() {
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM pg_extension WHERE extname = 'btree_gist'", Integer.class)).isEqualTo(1);
    }
}
