package dexagg.app

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.core.env.Environment
import org.springframework.jdbc.core.simple.JdbcClient
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Spring context starts against a throwaway PostgreSQL, and Flyway creates the schema `dexagg`. */
@SpringBootTest(
    properties = [
        "dexagg.rpc.providers[0].name=test-provider",
        "dexagg.rpc.providers[0].kind=FREE",
        "dexagg.rpc.providers[0].url=http://localhost:1",
    ],
)
@Testcontainers
class ApplicationStartIntegrationTest {
    companion object {
        @Container
        @ServiceConnection
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:18")
    }

    @Autowired
    lateinit var jdbcClient: JdbcClient

    @Autowired
    lateinit var environment: Environment

    @Autowired
    lateinit var dataSource: DataSource

    @Test
    fun `schema dexagg exists after start`() {
        val count =
            jdbcClient
                .sql("SELECT count(*) FROM information_schema.schemata WHERE schema_name = 'dexagg'")
                .query(Long::class.java)
                .single()
        assertEquals(1L, count)
    }

    @Test
    fun `Flyway ran and its history table is in dexagg`() {
        val historySchemas =
            jdbcClient
                .sql("SELECT table_schema FROM information_schema.tables WHERE table_name = 'flyway_schema_history'")
                .query(String::class.java)
                .list()
        assertEquals(listOf("dexagg"), historySchemas)

        val successfulMigrations =
            jdbcClient
                .sql("SELECT version FROM dexagg.flyway_schema_history WHERE success ORDER BY installed_rank")
                .query(String::class.java)
                .list()
        assertTrue("1" in successfulMigrations, "migration 1 must have run, found $successfulMigrations")
    }

    @Test
    fun `test uses the container database and not the profile test`() {
        assertFalse("test" in environment.activeProfiles, "automated tests must not use the profile 'test'")
        val usedUrl = dataSource.connection.use { it.metaData.url }
        assertEquals(postgres.jdbcUrl, usedUrl, "the test must use the Testcontainers database")
    }
}
