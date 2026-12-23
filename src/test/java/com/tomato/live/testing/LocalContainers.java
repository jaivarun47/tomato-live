package com.tomato.live.testing;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

public final class LocalContainers {

    private LocalContainers() {
    }

    public static PostgreSQLContainer postgres() {
        PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");
        bindToLoopback(postgres, 5432);
        return postgres;
    }

    public static GenericContainer<?> redis() {
        GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
                .withExposedPorts(6379);
        bindToLoopback(redis, 6379);
        return redis;
    }

    private static void bindToLoopback(GenericContainer<?> container, int port) {
        container.withCreateContainerCmdModifier(command -> command.getHostConfig()
                .withPublishAllPorts(false)
                .withPortBindings(new PortBinding(Ports.Binding.bindIp("127.0.0.1"), ExposedPort.tcp(port))));
    }
}
