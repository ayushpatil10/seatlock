package com.seatlock.backend;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import javax.sql.DataSource;
import java.sql.Connection;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@Testcontainers
public abstract class AbstractMySqlIntegrationTest {

    @Autowired
    protected DataSource dataSource;

    @Autowired
    protected MySQLContainer mysqlContainer;

    protected String actualJdbcUrl;

    @BeforeEach
    void verifyIsolatedContainerDatabase() throws Exception {
        assertTrue(mysqlContainer.isRunning(), "Testcontainers MySQL container must be running");

        try (Connection connection = dataSource.getConnection()) {
            actualJdbcUrl = connection.getMetaData().getURL();
        }

        assertNotNull(actualJdbcUrl, "JDBC URL must not be null");
        assertTrue(actualJdbcUrl.startsWith("jdbc:mysql://"),
                "Expected MySQL JDBC URL, got: " + actualJdbcUrl);
        assertTrue(actualJdbcUrl.contains(":" + mysqlContainer.getFirstMappedPort() + "/"),
                "JDBC URL must point to the Testcontainers mapped port " + mysqlContainer.getFirstMappedPort()
                        + ", got: " + actualJdbcUrl);
        assertFalse(actualJdbcUrl.contains("localhost:3306/seatlock"),
                "Tests must NEVER connect to development DB localhost:3306/seatlock, got: " + actualJdbcUrl);
        assertFalse(actualJdbcUrl.contains("/seatlock"),
                "Tests must NEVER connect to development schema /seatlock, got: " + actualJdbcUrl);
    }
}
