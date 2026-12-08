package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.model.Annotations;
import dev.logast.model.Entrypoint;
import dev.logast.model.MethodInfo;

import java.util.*;

final class RabbitRules extends ResilienceSupport {
    RabbitRules(RuleContext ctx) {
        super(ctx);
    }

    /** Some source file of the service names {@code word} (a bean type declared by hand). */
    private boolean mentioned(String word) {
        return ResilienceActivation.mentioned(ctx.a.index, word);
    }

    // ---- RabbitMQ -------------------------------------------------------------------------------

    private static final String RABBIT_LISTENER = "org.springframework.amqp.rabbit.annotation.RabbitListener";

    /**
     * RABBIT_NO_ERROR_HANDLER (#90 item 5): "By default, if retries are disabled and the listener throws an exception,
     * the delivery is retried indefinitely" (Spring Boot reference, "AMQP", Receiving a Message; same in 3.5 and 4.x):
     * Spring AMQP rejects the message and the broker requeues it (defaultRequeueRejected is true by default; Spring AMQP
     * reference, "Exception Handling"), so a message that always fails comes back without end. Not reported when
     * listener retries are on (spring.rabbitmq.listener.&lt;type&gt;.retry.enabled: exhausted retries reject without
     * requeue), default-requeue-rejected is false, a source configures the container (setDefaultRequeueRejected, an
     * advice chain, RetryInterceptorBuilder), or the listener's own class throws AmqpRejectAndDontRequeueException.
     * Listeners with an explicit ackMode settle messages themselves; stream listeners do not requeue. Report: where a
     * failed message goes (dropped, a dead-letter exchange) is a decision.
     */
    void rabbit() {
        String type = propertyValue("spring.rabbitmq.listener.type").orElse("simple").toLowerCase(Locale.ROOT);
        if (type.equals("stream")
                || propertyValue("spring.rabbitmq.listener." + type + ".retry.enabled").filter("true"::equalsIgnoreCase).isPresent()
                || propertyValue("spring.rabbitmq.listener." + type + ".default-requeue-rejected").filter("false"::equalsIgnoreCase).isPresent()
                || mentioned("setDefaultRequeueRejected") || mentioned("RetryInterceptorBuilder") || mentioned("setAdviceChain")) {
            return;
        }
        List<MethodInfo> listeners = ctx.a.entrypoints.stream().filter(ep -> ep.kind() == Entrypoint.Kind.RABBIT)
                .map(Entrypoint::method)
                .filter(m -> m.decl().getLeadingAnnotations().stream().filter(a -> Annotations.is(a, RABBIT_LISTENER))
                        .noneMatch(a -> Annotations.attribute(a, "ackMode").isPresent()))
                .filter(m -> !m.file().text().contains("AmqpRejectAndDontRequeueException"))
                .filter(m -> !ctx.ignored(m.file(), m.line(), RuleCatalog.RABBIT_NO_ERROR_HANDLER))
                .sorted(Comparator.comparing((MethodInfo m) -> m.file().relPath()).thenComparingInt(MethodInfo::line)).toList();
        if (listeners.isEmpty()) {
            return;
        }
        MethodInfo first = listeners.getFirst();
        String prefix = "spring.rabbitmq.listener." + type;
        OrderBuilder b = ctx.order(RuleCatalog.RABBIT_NO_ERROR_HANDLER, "rabbit-errors").at(first.file().relPath(), first.line())
                .title("RabbitMQ listeners on the default error handling: a message whose listener throws is rejected and "
                        + "requeued, so a message that always fails is redelivered without end ("
                        + String.join(", ", listeners.stream().map(MethodInfo::label).toList()) + ")")
                .suggestion("Turn on listener retries (" + prefix + ".retry.enabled: true): once they are exhausted the "
                        + "message is rejected without requeue, and dropped unless the queue has a dead-letter exchange "
                        + "(x-dead-letter-exchange), so declare one to keep it. Or set " + prefix
                        + ".default-requeue-rejected: false, or throw AmqpRejectAndDontRequeueException for failures a "
                        + "redelivery cannot fix.")
                .basis("Spring Boot: \"if retries are disabled and the listener throws an exception, the delivery is retried "
                        + "indefinitely\"; the Spring configuration sets neither " + prefix + ".retry.enabled: true nor "
                        + prefix + ".default-requeue-rejected: false, no source configures the container's requeue or "
                        + "advice chain, and the listeners neither set an ackMode nor throw AmqpRejectAndDontRequeueException")
                .doneWhen(prefix + ".retry.enabled: true or " + prefix + ".default-requeue-rejected: false is set, a "
                        + "source calls setDefaultRequeueRejected / setAdviceChain or uses RetryInterceptorBuilder, or the "
                        + "listener's class throws AmqpRejectAndDontRequeueException");
        listeners.stream().skip(1).forEach(m -> b.location(m.file().relPath(), m.line(), RuleCatalog.RABBIT_NO_ERROR_HANDLER));
    }

    /** The value the Spring configuration sets for {@code key} (relaxed binding: kebab-case, camelCase). */
    private Optional<String> propertyValue(String key) {
        String want = key.replace("-", "").toLowerCase(Locale.ROOT);
        return ctx.a.springProperties.entrySet().stream()
                .filter(e -> e.getKey().replace("-", "").toLowerCase(Locale.ROOT).equals(want))
                .map(e -> e.getValue().trim()).findFirst();
    }
}
