package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.model.ClassInfo;
import dev.logast.model.Entrypoint;

import java.util.*;

final class KafkaRules extends ResilienceSupport {
    KafkaRules(RuleContext ctx) {
        super(ctx);
    }

    // ---- Kafka ----------------------------------------------------------------------------------

    void kafka() {
        List<Entrypoint> listeners = ctx.a.entrypoints.stream().filter(ep -> ep.kind() == Entrypoint.Kind.KAFKA).toList();
        if (listeners.isEmpty()) {
            return;
        }
        for (ClassInfo c : ctx.a.index.classes()) {
            String text = c.file().text();
            if (text.contains("DefaultErrorHandler") || text.contains("CommonErrorHandler") || text.contains("DeadLetterPublishingRecoverer")
                    || text.contains("@RetryableTopic") || text.contains("setCommonErrorHandler")) {
                return;
            }
        }
        Entrypoint first = listeners.getFirst();
        if (ctx.ignored(first.method().file(), first.method().line(), RuleCatalog.KAFKA_NO_ERROR_HANDLER)) {
            return;
        }
        OrderBuilder b = ctx.order(RuleCatalog.KAFKA_NO_ERROR_HANDLER, "kafka-errors").at(first.method().file().relPath(), first.method().line())
                .title("Kafka listeners on the default error handling: a failing record is retried 9 times without delay, "
                        + "then logged and skipped (lost)")
                .suggestion("Declare a CommonErrorHandler bean (Spring Boot wires it into the listener containers): "
                        + "new DefaultErrorHandler(new DeadLetterPublishingRecoverer(kafkaTemplate), new ExponentialBackOff(1000, 2)) "
                        + "sends records that still fail to <topic>-dlt; or use @RetryableTopic per listener.")
                .basis("no source file mentions DefaultErrorHandler, CommonErrorHandler, DeadLetterPublishingRecoverer, "
                        + "@RetryableTopic or setCommonErrorHandler")
                .doneWhen("a source file uses one of them (e.g. declares a DefaultErrorHandler bean)");
        listeners.stream().skip(1).forEach(ep -> b.location(ep.method().file().relPath(), ep.method().line(), RuleCatalog.KAFKA_NO_ERROR_HANDLER));
    }
}
