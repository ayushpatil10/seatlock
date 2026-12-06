package com.seatlock.backend;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BackendApplicationTests extends AbstractMySqlIntegrationTest {

	@Test
	void contextLoads() {
		assertTrue(mysqlContainer.isRunning());
		assertNotNull(actualJdbcUrl);
		assertFalse(actualJdbcUrl.contains("localhost:3306/seatlock"));
	}

}
