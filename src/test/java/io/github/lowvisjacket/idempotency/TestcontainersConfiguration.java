package io.github.lowvisjacket.idempotency;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

@TestConfiguration(proxyBeanMethods = false)
class TestcontainersConfiguration {

	@Bean
	@ServiceConnection(name = "redis")
	GenericContainer<?> redisContainer() {
		return new GenericContainer<>(DockerImageName.parse("redis:7.4.3"))
				.withExposedPorts(6379)
				// The mapped port can open before Redis accepts connections; a test that connects in that window
				// fails with "Unable to connect to Redis". Wait until Redis says it is ready.
				.waitingFor(Wait.forLogMessage(".*Ready to accept connections.*\\n", 1));
	}

}
