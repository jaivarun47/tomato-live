package com.tomato.live.simulation;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

final class SimulationMetrics {
    private final Map<String, Integer> requests = new TreeMap<>();
    private final List<Point> timeline = new ArrayList<>();
    final List<Long> discovery = new ArrayList<>();
    final List<Long> assignments = new ArrayList<>();
    final List<Long> completion = new ArrayList<>();
    final List<Long> simulatedTrip = new ArrayList<>();
    private final List<Long> propagation = new ArrayList<>();
    private final List<Long> trackingConnect = new ArrayList<>();
    private long lastSubmissionMillis;
    private Long firstSubmissionMillis;
    private Long lastDeliveryMillis;
    private int unexpectedFailures;
    private int expiredOfferResponses;
    private int aiResponses;
    private int fallbackResponses;
    private int streamsOpened;
    private int terminalEvents;
    private int terminalClosures;

    synchronized void request(String operation) {
        requests.merge(operation, 1, Integer::sum);
    }

    synchronized void failed() { unexpectedFailures++; }
    synchronized void opened(long connectMillis) {
        streamsOpened++;
        trackingConnect.add(connectMillis);
    }
    synchronized void expiredOffer() { expiredOfferResponses++; }
    synchronized void terminal() { terminalEvents++; }
    synchronized void closedAfterTerminal() { terminalClosures++; }

    synchronized void support(String mode) {
        if ("AI".equals(mode)) {
            aiResponses++;
        } else {
            fallbackResponses++;
        }
    }

    synchronized void propagated(long millis) {
        if (millis >= 0 && propagation.size() < 600) {
            propagation.add(millis);
        }
    }

    void submitted(long millis) {
        if (firstSubmissionMillis == null) {
            firstSubmissionMillis = millis;
        }
        lastSubmissionMillis = millis;
    }

    void delivered(long millis) { lastDeliveryMillis = millis; }

    synchronized Progress checkpoint(long elapsedMillis, SimulationAudit.Counts counts, int target, boolean append) {
        if (append && timeline.size() < 200) {
            timeline.add(new Point(elapsedMillis, counts));
        }
        return new Progress(elapsedMillis, counts, target - counts.delivered(),
                Math.round(100.0 * counts.delivered() / target),
                firstSubmissionMillis == null ? null : lastSubmissionMillis - firstSubmissionMillis,
                counts.submitted() == target ? lastSubmissionMillis : null,
                counts.delivered() != target || lastDeliveryMillis == null ? null : lastDeliveryMillis - lastSubmissionMillis,
                Map.copyOf(requests), unexpectedFailures, expiredOfferResponses, aiResponses, fallbackResponses, streamsOpened, terminalEvents,
                terminalClosures, latency(discovery), latency(assignments), latency(completion), latency(simulatedTrip),
                latency(propagation), latency(trackingConnect), List.copyOf(timeline));
    }

    private static Latency latency(List<Long> values) {
        if (values.isEmpty()) {
            return null;
        }
        var sorted = values.stream().sorted().toList();
        return new Latency(sorted.size(), sorted.get((sorted.size() - 1) / 2),
                sorted.get((int) Math.ceil(sorted.size() * .95) - 1), sorted.getLast());
    }

    record Progress(long elapsedMillis, SimulationAudit.Counts counts, int remaining, long percentComplete,
                    Long submissionMillis, Long lastSubmissionMillis, Long drainMillis, Map<String, Integer> requests,
                    int unexpectedFailures, int expiredOfferResponses, int aiResponses, int fallbackResponses, int streamsOpened, int terminalEvents,
                    int terminalClosures, Latency offerDiscovery, Latency assignment, Latency completion,
                    Latency simulatedTrip, Latency ssePropagation, Latency trackingConnect, List<Point> timeline) {}
    record Latency(int samples, long medianMillis, long p95Millis, long maxMillis) {}
    record Point(long elapsedMillis, SimulationAudit.Counts counts) {}
}
