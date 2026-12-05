package dev.tidepool.server.support

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName

/**
 * A Postgres for `@SpringBootTest`s (Testcontainers + `@ServiceConnection`). The app needs a database
 * to start, so every Spring context test imports this and is tagged `integration` (Docker, CI).
 */
@TestConfiguration(proxyBeanMethods = false)
class PostgresTestConfig {
    @Bean
    @ServiceConnection
    fun postgres() = PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"))
}
