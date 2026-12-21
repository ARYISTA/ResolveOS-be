package com.resolvos;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;

/** Java names the zone of a Windows computer in India "Asia/Calcutta", which PostgreSQL's Debian images refuse. */
class WindowsIndiaTimeZoneIntegrationTest extends AbstractIntegrationTest {

    @Test
    @DisplayName("The application starts and reaches PostgreSQL when the JVM's zone is Asia/Calcutta")
    void startsOnWindowsInIndia() {
        TimeZone original = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Calcutta"));
        try (ConfigurableApplicationContext app = SpringApplication.run(ResolvosApplication.class,
                "--server.port=0", "--resolvos.outbox.scheduling.enabled=false",
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(), "--spring.flyway.url=" + POSTGRES.getJdbcUrl(),
                "--APP_DB_USER=" + POSTGRES.getUsername(), "--APP_DB_PASSWORD=" + POSTGRES.getPassword(),
                "--POSTGRES_USER=" + POSTGRES.getUsername(), "--POSTGRES_PASSWORD=" + POSTGRES.getPassword(),
                "--JWT_SECRET=test-secret-at-least-32-bytes-long!!")) {
            assertThat(app.getBean(JdbcTemplate.class).queryForObject("SHOW TimeZone", String.class)).isEqualTo("UTC");
        } finally {
            TimeZone.setDefault(original);
        }
    }
}
