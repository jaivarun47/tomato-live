package com.tomato.live.simulation;

enum SimulationProfile {
    SMOKE(6, 2, 4, 8, 4),
    G2(100, 20, 40, 200, 60),
    EVALUATION(100, 20, 50, 300, 120),
    STRESS(100, 20, 50, 300, 30);

    static final int CAPACITY = 2;
    static final int DEADLINE_SECONDS = 360;
    static final int SUPPORT_SAMPLES = 3;
    static final int TRACKING_SAMPLES = 4;

    final Configuration configuration;

    SimulationProfile(int riders, int restaurants, int customers, int orders, int submissionSeconds) {
        configuration = new Configuration(name(), riders, restaurants, customers, orders, submissionSeconds, CAPACITY,
                SUPPORT_SAMPLES, TRACKING_SAMPLES, DEADLINE_SECONDS);
    }

    record Configuration(String name, int riders, int restaurants, int customers, int orders,
                         int submissionSeconds, int riderCapacity, int supportSamples, int trackingSamples,
                         int deadlineSeconds) {}
}
