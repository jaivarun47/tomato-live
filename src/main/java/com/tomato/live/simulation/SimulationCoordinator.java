package com.tomato.live.simulation;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "tomato.demo.enabled", havingValue = "true")
class SimulationCoordinator {
    private static final Logger log = LoggerFactory.getLogger(SimulationCoordinator.class);
    private final SimulationRuns runs;
    private final SimulationAudit audit;
    private final SimulationWorkload workload;
    private final boolean enabled;
    private volatile Thread worker;

    SimulationCoordinator(SimulationRuns runs, SimulationAudit audit, SimulationWorkload workload,
                          @Value("${tomato.demo.simulator-enabled:false}") boolean enabled) {
        this.runs = runs;
        this.audit = audit;
        this.workload = workload;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 1_000)
    void cycle() {
        runs.recover(enabled);
        runs.awaitingAudit().ifPresent(id -> {
            var report = audit.audit(id);
            if (report != null) {
                audit.persist(id, report);
            }
        });
        runs.awaitingCleanup().ifPresent(id -> {
            try {
                audit.cleanup(id);
            } catch (RuntimeException ex) {
                audit.deferCleanup(id);
                log.warn("Simulation cleanup deferred for run {} ({})", id, ex.getClass().getSimpleName());
            }
        });
        if (enabled && (worker == null || !worker.isAlive())) {
            runs.claim().ifPresent(lease -> worker = Thread.startVirtualThread(() -> workload.execute(lease)));
        }
    }

    @PreDestroy
    void stop() {
        if (worker != null) {
            worker.interrupt();
        }
    }
}
