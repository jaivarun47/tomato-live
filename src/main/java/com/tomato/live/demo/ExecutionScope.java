package com.tomato.live.demo;

import java.util.Objects;
import java.util.UUID;

/** The legacy realm or one persisted demo dispatch pool. */
public record ExecutionScope(UUID id) {
    public static final ExecutionScope LEGACY = new ExecutionScope(null);

    public static ExecutionScope demo(UUID id) {
        return new ExecutionScope(Objects.requireNonNull(id));
    }

    public boolean legacy() {
        return id == null;
    }

    public String redisPrefix() {
        return "tomato:demo:{" + Objects.requireNonNull(id) + "}:";
    }

    public String simulationPermitKey() {
        return redisPrefix() + "simulation-permit";
    }
}
