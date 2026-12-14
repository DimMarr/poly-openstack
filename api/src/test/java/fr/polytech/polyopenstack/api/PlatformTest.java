package fr.polytech.polyopenstack.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.kubernetes.client.WithKubernetesTestServer;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.ResultSet;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Sample REST and database tests: PostgreSQL comes from Dev Services (a container started by the
 * test run), Kubernetes from the fabric8 mock server. No cluster needed.
 */
@QuarkusTest
@WithKubernetesTestServer
class PlatformTest {

    @Inject
    AgroalDataSource dataSource;

    @Test
    void readinessIncludesTheDatabase() {
        given().when().get("/q/health/ready")
                .then().statusCode(200)
                .body("status", is("UP"))
                .body("checks.name", hasItem("Database connections health check"));
    }

    @Test
    void flywayCreatesOnlyTechnicalTables() throws Exception {
        Set<String> tables = new HashSet<>();
        try (Connection c = dataSource.getConnection();
                ResultSet rs = c.getMetaData().getTables(null, "public", "%", new String[] {"TABLE"})) {
            while (rs.next()) {
                tables.add(rs.getString("TABLE_NAME"));
            }
        }
        tables.remove("flyway_schema_history");
        // docs/adr/0003-kubernetes-source-of-truth.md: no business data in PostgreSQL.
        assertEquals(Set.of("credentials", "sessions", "audit_log"), tables);
    }
}
