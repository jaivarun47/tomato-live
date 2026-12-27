package com.tomato.live.support;

import com.tomato.live.auth.AuthenticatedActor;
import com.tomato.live.support.SupportResponse.Mode;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
class SupportService {

    private static final Logger LOG = LoggerFactory.getLogger(SupportService.class);

    private final SupportTools tools;
    private final SupportModel model;
    private final MeterRegistry meters;

    SupportService(SupportTools tools, SupportModel model, MeterRegistry meters) {
        this.tools = tools;
        this.model = model;
        this.meters = meters;
    }

    SupportResponse ask(AuthenticatedActor customer, UUID order, String question) {
        long started = System.nanoTime();
        meters.counter("tomato.support.requests").increment();
        try {
            SupportTools.Session session = tools.open(order, customer.scope(), customer.id(), question);
            SupportAnswers answers = session.prepare();
            SupportModel.Attempt attempt = model.answer(question, session, answers, model.deadline(started));
            Mode mode = attempt.answer() == null ? Mode.FALLBACK : Mode.AI;
            meters.counter("tomato.support.responses", "mode", mode.name().toLowerCase(Locale.ROOT)).increment();
            meters.counter("tomato.support.model.outcomes", "outcome",
                    attempt.outcome().name().toLowerCase(Locale.ROOT)).increment();
            if (attempt.diagnostic() != null) {
                recordFailure(attempt.diagnostic());
            }
            return session.response(mode == Mode.AI ? attempt.answer() : answers.fallback(), mode);
        } finally {
            meters.timer("tomato.support.latency").record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
        }
    }

    private void recordFailure(SupportModel.Diagnostic failure) {
        String reason = failure.reason().name().toLowerCase(Locale.ROOT);
        meters.counter("tomato.support.model.failures", "reason", reason,
                "exchange", Integer.toString(failure.exchange())).increment();
        LOG.info("Support model fallback reason={} exchange={} http_status={}", reason, failure.exchange(),
                failure.httpStatus() == null ? "-" : failure.httpStatus());
    }
}
