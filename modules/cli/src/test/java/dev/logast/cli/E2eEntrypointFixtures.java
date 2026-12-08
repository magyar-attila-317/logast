package dev.logast.cli;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;
import static org.assertj.core.api.Assertions.assertThat;
import static dev.logast.cli.E2eBase.*;
import static dev.logast.cli.E2eErrorFixtures.*;
import static dev.logast.cli.E2eTracingFixtures.*;
import static dev.logast.cli.E2eAuditFixtures.*;
import static dev.logast.cli.E2eResilienceFixtures.*;

/** #398: the code and stubs the entrypoint scenarios (Quartz, messaging, reactive) write into a service. */
final class E2eEntrypointFixtures {
    private E2eEntrypointFixtures() {
    }

    /**
     * Stand-ins for Spring Batch 5, Spring Cloud AWS SQS and Spring Cloud Stream, which are not on the e2e classpath
     * (adding them would change every scenario): only the types the entrypoint scenario uses (#15).
     */
    static final Map<String, String> ENTRYPOINT_LIBRARY_STUBS = Map.of(
            "org/springframework/batch/core/step/tasklet/Tasklet.java", """
                    package org.springframework.batch.core.step.tasklet;

                    public interface Tasklet {
                        org.springframework.batch.repeat.RepeatStatus execute(org.springframework.batch.core.StepContribution contribution,
                                org.springframework.batch.core.scope.context.ChunkContext chunkContext) throws Exception;
                    }
                    """,
            "org/springframework/batch/core/StepContribution.java", """
                    package org.springframework.batch.core;

                    public class StepContribution {
                    }
                    """,
            "org/springframework/batch/core/scope/context/ChunkContext.java", """
                    package org.springframework.batch.core.scope.context;

                    public class ChunkContext {
                    }
                    """,
            "org/springframework/batch/repeat/RepeatStatus.java", """
                    package org.springframework.batch.repeat;

                    public enum RepeatStatus { CONTINUABLE, FINISHED }
                    """,
            "org/springframework/batch/item/ItemProcessor.java", """
                    package org.springframework.batch.item;

                    public interface ItemProcessor<I, O> {
                        O process(I item) throws Exception;
                    }
                    """,
            "org/springframework/batch/item/ItemWriter.java", """
                    package org.springframework.batch.item;

                    public interface ItemWriter<T> {
                        void write(Chunk<? extends T> chunk) throws Exception;
                    }
                    """,
            "org/springframework/batch/item/Chunk.java", """
                    package org.springframework.batch.item;

                    public class Chunk<T> implements Iterable<T> {
                        private final java.util.List<T> items = new java.util.ArrayList<>();

                        public java.util.Iterator<T> iterator() {
                            return items.iterator();
                        }

                        public int size() {
                            return items.size();
                        }
                    }
                    """,
            "org/springframework/batch/core/configuration/annotation/EnableBatchProcessing.java", """
                    package org.springframework.batch.core.configuration.annotation;

                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;

                    @Retention(RetentionPolicy.RUNTIME)
                    public @interface EnableBatchProcessing {
                    }
                    """,
            "io/awspring/cloud/sqs/annotation/SqsListener.java", """
                    package io.awspring.cloud.sqs.annotation;

                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;

                    @Retention(RetentionPolicy.RUNTIME)
                    public @interface SqsListener {
                        String[] value() default {};

                        String[] queueNames() default {};
                    }
                    """,
            "org/springframework/cloud/stream/function/StreamBridge.java", """
                    package org.springframework.cloud.stream.function;

                    public class StreamBridge {
                    }
                    """);

    /** Stand-ins for Quartz and Spring's QuartzJobBean, which are not on the e2e classpath (#232): the types the scenario uses. */
    static final Map<String, String> QUARTZ_STUBS = Map.ofEntries(
            Map.entry("org/quartz/Job.java", """
                    package org.quartz;

                    public interface Job {
                        void execute(JobExecutionContext context) throws JobExecutionException;
                    }
                    """),
            Map.entry("org/quartz/JobExecutionContext.java", """
                    package org.quartz;

                    public interface JobExecutionContext {
                        Scheduler getScheduler();

                        JobDetail getJobDetail();

                        JobDataMap getMergedJobDataMap();

                        void put(Object key, Object value);

                        Object get(Object key);
                    }
                    """),
            Map.entry("org/quartz/JobDetail.java", """
                    package org.quartz;

                    public interface JobDetail {
                        JobKey getKey();

                        JobDataMap getJobDataMap();
                    }
                    """),
            Map.entry("org/quartz/JobKey.java", """
                    package org.quartz;

                    public class JobKey {
                        private final String name;

                        public JobKey(String name) {
                            this.name = name;
                        }

                        public String getName() {
                            return name;
                        }
                    }
                    """),
            Map.entry("org/quartz/JobDataMap.java", """
                    package org.quartz;

                    import java.util.HashMap;
                    import java.util.Map;

                    public class JobDataMap extends HashMap<String, Object> {
                        public JobDataMap() {
                        }

                        public JobDataMap(Map<?, ?> map) {
                            map.forEach((k, v) -> put(String.valueOf(k), v));
                        }

                        public String getString(String key) {
                            return (String) get(key);
                        }

                        public int getIntValue(String key) {
                            return Integer.parseInt(String.valueOf(get(key)));
                        }
                    }
                    """),
            Map.entry("org/quartz/SchedulerException.java", """
                    package org.quartz;

                    public class SchedulerException extends Exception {
                    }
                    """),
            Map.entry("org/quartz/JobExecutionException.java", """
                    package org.quartz;

                    public class JobExecutionException extends SchedulerException {
                    }
                    """),
            Map.entry("org/quartz/Scheduler.java", """
                    package org.quartz;

                    public interface Scheduler {
                        void triggerJob(JobKey key) throws SchedulerException;

                        void triggerJob(JobKey key, JobDataMap data) throws SchedulerException;
                    }
                    """),
            Map.entry("org/quartz/JobListener.java", """
                    package org.quartz;

                    public interface JobListener {
                        String getName();

                        void jobToBeExecuted(JobExecutionContext context);

                        void jobExecutionVetoed(JobExecutionContext context);

                        void jobWasExecuted(JobExecutionContext context, JobExecutionException jobException);
                    }
                    """),
            Map.entry("org/springframework/scheduling/quartz/QuartzJobBean.java", """
                    package org.springframework.scheduling.quartz;

                    import org.quartz.Job;
                    import org.quartz.JobExecutionContext;
                    import org.quartz.JobExecutionException;

                    public abstract class QuartzJobBean implements Job {
                        @Override
                        public final void execute(JobExecutionContext context) throws JobExecutionException {
                            executeInternal(context);
                        }

                        protected abstract void executeInternal(JobExecutionContext context) throws JobExecutionException;
                    }
                    """));

    static final String SWEEP = "src/main/java/com/example/e2e/sweep/";

    /** #232: a Quartz job, a QuartzJobBean and a JobListener that starts the next job of the chain. */
    static final IoAction QUARTZ_JOBS = app -> {
        Path dir = Files.createDirectories(app.resolve(SWEEP));
        Files.writeString(dir.resolve("PledgeSweepJob.java"), """
                package com.example.e2e.sweep;

                import org.quartz.Job;
                import org.quartz.JobDataMap;
                import org.quartz.JobExecutionContext;
                import org.quartz.JobExecutionException;
                import org.quartz.JobKey;
                import org.quartz.SchedulerException;

                /** Sweeps one region's expired pledges, then has them audited. */
                public class PledgeSweepJob implements Job {
                    @Override
                    public void execute(JobExecutionContext context) throws JobExecutionException {
                        String region = context.getMergedJobDataMap().getString("region");
                        SweepLedger.sweep(region);
                        JobDataMap next = new JobDataMap();
                        next.put("region", region);
                        try {
                            context.getScheduler().triggerJob(new JobKey("pledgeAudit"), next);
                        } catch (SchedulerException e) {
                            throw new JobExecutionException();
                        }
                    }
                }
                """);
        Files.writeString(dir.resolve("PledgeReportJob.java"), """
                package com.example.e2e.sweep;

                import org.quartz.JobDataMap;
                import org.quartz.JobExecutionContext;
                import org.springframework.scheduling.quartz.QuartzJobBean;

                /** Reports the pledges of the last days. */
                public class PledgeReportJob extends QuartzJobBean {
                    static final String DAYS = "days";

                    @Override
                    protected void executeInternal(JobExecutionContext context) {
                        JobDataMap data = context.getMergedJobDataMap();
                        SweepLedger.report(data.getIntValue(DAYS));
                    }
                }
                """);
        Files.writeString(dir.resolve("SweepLedger.java"), """
                package com.example.e2e.sweep;

                final class SweepLedger {
                    private SweepLedger() {
                    }

                    static void sweep(String region) {
                    }

                    static void report(int days) {
                    }
                }
                """);
        Files.writeString(dir.resolve("PledgeChainListener.java"), """
                package com.example.e2e.sweep;

                import org.quartz.JobExecutionContext;
                import org.quartz.JobExecutionException;
                import org.quartz.JobKey;
                import org.quartz.JobListener;
                import org.quartz.SchedulerException;

                /** After the sweep, the report: the chain's next step. */
                public class PledgeChainListener implements JobListener {
                    @Override
                    public String getName() {
                        return "pledgeChain";
                    }

                    @Override
                    public void jobToBeExecuted(JobExecutionContext context) {
                    }

                    @Override
                    public void jobExecutionVetoed(JobExecutionContext context) {
                    }

                    @Override
                    public void jobWasExecuted(JobExecutionContext context, JobExecutionException jobException) {
                        try {
                            context.getScheduler().triggerJob(new JobKey("pledgeReport"));
                        } catch (SchedulerException e) {
                            throw new IllegalStateException(e);
                        }
                    }
                }
                """);
    };

    /** #15: a Spring Batch tasklet and item processor, SQS listeners, Spring Cloud Stream functions, MVC router functions. */
    static final IoAction INTAKE_ENTRYPOINTS = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/intake");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("PledgeImportTasklet.java"), """
                package com.example.e2e.intake;

                import org.springframework.batch.core.StepContribution;
                import org.springframework.batch.core.scope.context.ChunkContext;
                import org.springframework.batch.core.step.tasklet.Tasklet;
                import org.springframework.batch.repeat.RepeatStatus;
                import org.springframework.stereotype.Component;

                /** One step of the nightly import job. */
                @Component
                public class PledgeImportTasklet implements Tasklet {
                    private final PledgeFeed feed;

                    PledgeImportTasklet(PledgeFeed feed) {
                        this.feed = feed;
                    }

                    @Override
                    public RepeatStatus execute(StepContribution contribution, ChunkContext chunkContext) throws Exception {
                        feed.load();
                        return RepeatStatus.FINISHED;
                    }
                }
                """);
        Files.writeString(dir.resolve("PledgeFeed.java"), """
                package com.example.e2e.intake;

                import org.springframework.stereotype.Component;

                @Component
                public class PledgeFeed {
                    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(PledgeFeed.class);

                    void load() {
                        log.info("Pledge feed loaded");
                    }
                }
                """);
        Files.writeString(dir.resolve("OrderLineProcessor.java"), """
                package com.example.e2e.intake;

                import com.example.e2e.order.Order;
                import org.springframework.batch.item.ItemProcessor;
                import org.springframework.stereotype.Component;

                /** A chunk step's processor: called once per order read. */
                @Component
                public class OrderLineProcessor implements ItemProcessor<Order, String> {
                    private final PledgeFeed feed;

                    OrderLineProcessor(PledgeFeed feed) {
                        this.feed = feed;
                    }

                    @Override
                    public String process(Order order) {
                        feed.load();
                        return order.customerId() + ":" + order.amountCents();
                    }
                }
                """);
        Files.writeString(dir.resolve("PledgeQueueListener.java"), """
                package com.example.e2e.intake;

                import io.awspring.cloud.sqs.annotation.SqsListener;
                import java.util.List;
                import org.springframework.stereotype.Component;

                /** One message at a time, and a batch: Spring Cloud AWS observes only the first, and only when switched on. */
                @Component
                public class PledgeQueueListener {
                    private final PledgeFeed feed;

                    PledgeQueueListener(PledgeFeed feed) {
                        this.feed = feed;
                    }

                    @SqsListener("pledge-requests")
                    public void onRequest(String pledgeId) {
                        feed.load();
                    }

                    @SqsListener(queueNames = "pledge-bulk")
                    public void onBulk(List<String> pledgeIds) {
                        feed.load();
                    }
                }
                """);
        Files.writeString(dir.resolve("IntakeFunctions.java"), """
                package com.example.e2e.intake;

                import com.example.e2e.order.Order;
                import java.util.function.Consumer;
                import java.util.function.Function;
                import java.util.function.Supplier;
                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;
                import org.springframework.messaging.Message;

                /** Spring Cloud Stream binds the functions spring.cloud.function.definition names. */
                @Configuration
                public class IntakeFunctions {
                    @Bean
                    public Consumer<Message<Order>> orderIntake(OrderDesk intake) {
                        return message -> intake.accept(message.getPayload());
                    }

                    @Bean
                    public Function<String, String> pledgeNormalizer(CodeNormalizer normalizer) {
                        return normalizer::normalize;
                    }

                    @Bean
                    public Consumer<String> pledgeArchive(CodeNormalizer normalizer) {
                        return normalizer::archive;
                    }

                    @Bean
                    public Supplier<String> heartbeat() {
                        return () -> "alive";
                    }
                }
                """);
        Files.writeString(dir.resolve("OrderDesk.java"), """
                package com.example.e2e.intake;

                import com.example.e2e.order.Order;
                import org.springframework.stereotype.Component;

                @Component
                public class OrderDesk {
                    private final PledgeFeed feed;

                    OrderDesk(PledgeFeed feed) {
                        this.feed = feed;
                    }

                    public void accept(Order order) {
                        feed.load();
                    }
                }
                """);
        Files.writeString(dir.resolve("OrderLedger.java"), """
                package com.example.e2e.intake;

                import com.example.e2e.order.Order;
                import org.springframework.stereotype.Component;
                import org.springframework.transaction.event.TransactionalEventListener;

                /** Its own flow after the commit: an MdcScope (the order's), which measures nothing. */
                @Component
                public class OrderLedger {
                    private final PledgeFeed feed;

                    OrderLedger(PledgeFeed feed) {
                        this.feed = feed;
                    }

                    @TransactionalEventListener
                    public void onSettled(Order order) {
                        feed.load();
                    }
                }
                """);
        Files.writeString(dir.resolve("CodeNormalizer.java"), """
                package com.example.e2e.intake;

                import org.springframework.stereotype.Component;

                @Component
                public class CodeNormalizer {
                    public String normalize(String pledgeId) {
                        return pledgeId.trim();
                    }

                    public void archive(String pledgeId) {
                    }
                }
                """);
        Files.writeString(dir.resolve("PledgeRoutes.java"), """
                package com.example.e2e.intake;

                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;
                import org.springframework.web.servlet.function.RequestPredicates;
                import org.springframework.web.servlet.function.RouterFunction;
                import org.springframework.web.servlet.function.RouterFunctions;
                import org.springframework.web.servlet.function.ServerResponse;

                /** Functional endpoints: handler methods instead of @RequestMapping. */
                @Configuration
                public class PledgeRoutes {
                    static final String BASE = "/pledge-routes";

                    @Bean
                    public RouterFunction<ServerResponse> pledgeRouter(PledgeRouteHandler handler) {
                        return RouterFunctions.route()
                                .path(BASE, builder -> builder
                                        .GET("/{pledgeId}", handler::show)
                                        .POST("", handler::register))
                                .DELETE(BASE + "/{pledgeId}", request -> handler.remove(request))
                                .build();
                    }

                    @Bean
                    public RouterFunction<ServerResponse> pledgeReplace(PledgeRouteHandler handler) {
                        return RouterFunctions.route(RequestPredicates.PUT("/pledge-routes/{pledgeId}"), handler::replace);
                    }
                }
                """);
        Files.writeString(dir.resolve("PledgeRouteHandler.java"), """
                package com.example.e2e.intake;

                import org.springframework.stereotype.Component;
                import org.springframework.web.servlet.function.ServerRequest;
                import org.springframework.web.servlet.function.ServerResponse;

                @Component
                public class PledgeRouteHandler {
                    private final PledgeFeed feed;

                    PledgeRouteHandler(PledgeFeed feed) {
                        this.feed = feed;
                    }

                    public ServerResponse show(ServerRequest request) {
                        return ServerResponse.ok().body(request.pathVariable("pledgeId"));
                    }

                    public ServerResponse register(ServerRequest request) {
                        return ServerResponse.accepted().build();
                    }

                    public ServerResponse remove(ServerRequest request) {
                        feed.load();
                        return ServerResponse.noContent().build();
                    }

                    public ServerResponse replace(ServerRequest request) {
                        feed.load();
                        return ServerResponse.noContent().build();
                    }
                }
                """);
        Path yml = app.resolve("src/main/resources/application.yml");
        Files.writeString(yml, Files.readString(yml).replaceFirst("spring:\n", """
                spring:
                  cloud:
                    function:
                      definition: orderIntake;pledgeNormalizer
                """));
    };

    static final String INTAKE = "src/main/java/com/example/e2e/intake/";

    /**
     * Stand-ins for Spring Data Redis pub/sub, Spring Integration's {@code @ServiceActivator}, grpc-java (with a generated
     * service base class) and Spring gRPC, none of which is on the e2e classpath (#15).
     */
    static final Map<String, String> RELAY_LIBRARY_STUBS = Map.ofEntries(
            Map.entry("org/springframework/data/redis/connection/Message.java", """
                    package org.springframework.data.redis.connection;

                    public interface Message {
                        byte[] getBody();

                        byte[] getChannel();
                    }
                    """),
            Map.entry("org/springframework/data/redis/connection/MessageListener.java", """
                    package org.springframework.data.redis.connection;

                    public interface MessageListener {
                        void onMessage(Message message, byte[] pattern);
                    }
                    """),
            Map.entry("org/springframework/data/redis/listener/Topic.java", """
                    package org.springframework.data.redis.listener;

                    public interface Topic {
                        String getTopic();
                    }
                    """),
            Map.entry("org/springframework/data/redis/listener/ChannelTopic.java", """
                    package org.springframework.data.redis.listener;

                    public class ChannelTopic implements Topic {
                        private final String name;

                        public ChannelTopic(String name) {
                            this.name = name;
                        }

                        public String getTopic() {
                            return name;
                        }
                    }
                    """),
            Map.entry("org/springframework/data/redis/listener/RedisMessageListenerContainer.java", """
                    package org.springframework.data.redis.listener;

                    import org.springframework.data.redis.connection.MessageListener;

                    public class RedisMessageListenerContainer {
                        public void addMessageListener(MessageListener listener, Topic topic) {
                        }
                    }
                    """),
            Map.entry("org/springframework/data/redis/listener/adapter/MessageListenerAdapter.java", """
                    package org.springframework.data.redis.listener.adapter;

                    import org.springframework.data.redis.connection.Message;
                    import org.springframework.data.redis.connection.MessageListener;

                    public class MessageListenerAdapter implements MessageListener {
                        public MessageListenerAdapter() {
                        }

                        public MessageListenerAdapter(Object delegate) {
                        }

                        public MessageListenerAdapter(Object delegate, String defaultListenerMethod) {
                        }

                        public void setDefaultListenerMethod(String defaultListenerMethod) {
                        }

                        public void onMessage(Message message, byte[] pattern) {
                        }
                    }
                    """),
            Map.entry("org/springframework/integration/annotation/ServiceActivator.java", """
                    package org.springframework.integration.annotation;

                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;

                    @Retention(RetentionPolicy.RUNTIME)
                    public @interface ServiceActivator {
                        String inputChannel() default "";

                        String outputChannel() default "";
                    }
                    """),
            Map.entry("io/grpc/ServerServiceDefinition.java", """
                    package io.grpc;

                    public final class ServerServiceDefinition {
                    }
                    """),
            Map.entry("io/grpc/BindableService.java", """
                    package io.grpc;

                    public interface BindableService {
                        ServerServiceDefinition bindService();
                    }
                    """),
            Map.entry("io/grpc/stub/StreamObserver.java", """
                    package io.grpc.stub;

                    public interface StreamObserver<V> {
                        void onNext(V value);

                        void onError(Throwable t);

                        void onCompleted();
                    }
                    """),
            Map.entry("com/example/proto/PledgeRequest.java", """
                    package com.example.proto;

                    public final class PledgeRequest {
                        public String getPledgeId() {
                            return "";
                        }
                    }
                    """),
            Map.entry("com/example/proto/PledgeReply.java", """
                    package com.example.proto;

                    public final class PledgeReply {
                        public static PledgeReply of(String status) {
                            return new PledgeReply();
                        }
                    }
                    """),
            Map.entry("com/example/proto/PledgeServiceGrpc.java", """
                    package com.example.proto;

                    import io.grpc.stub.StreamObserver;

                    /** What protoc-gen-grpc-java generates: the service base class implementations extend. */
                    public final class PledgeServiceGrpc {
                        public abstract static class PledgeServiceImplBase implements io.grpc.BindableService {
                            public void lookup(PledgeRequest request, StreamObserver<PledgeReply> responseObserver) {
                            }

                            public void watch(PledgeRequest request, StreamObserver<PledgeReply> responseObserver) {
                            }

                            public StreamObserver<PledgeRequest> upload(StreamObserver<PledgeReply> responseObserver) {
                                return null;
                            }

                            public final io.grpc.ServerServiceDefinition bindService() {
                                return new io.grpc.ServerServiceDefinition();
                            }
                        }
                    }
                    """),
            Map.entry("org/springframework/grpc/server/GrpcServerFactory.java", """
                    package org.springframework.grpc.server;

                    public interface GrpcServerFactory {
                    }
                    """));

    /** #15: Redis pub/sub listeners and adapter delegates, Spring Integration service activators, a gRPC service. */
    static final IoAction RELAY_ENTRYPOINTS = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/relay");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("RelayLog.java"), """
                package com.example.e2e.relay;

                import org.springframework.stereotype.Component;

                @Component
                public class RelayLog {
                    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RelayLog.class);

                    void record(String what) {
                        log.info("Relay recorded {}", what);
                    }

                    /** Only the Redis listener calls it: the container logs what it rethrows. */
                    void forward(byte[] body) {
                        try {
                            record(new String(body, java.nio.charset.StandardCharsets.UTF_8));
                        } catch (RuntimeException e) {
                            log.error("Relay forward failed", e);
                            throw e;
                        }
                    }
                }
                """);
        Files.writeString(dir.resolve("PledgeChannelListener.java"), """
                package com.example.e2e.relay;

                import org.springframework.data.redis.connection.Message;
                import org.springframework.data.redis.connection.MessageListener;
                import org.springframework.stereotype.Component;

                /** A Redis pub/sub listener registered on the container. */
                @Component
                public class PledgeChannelListener implements MessageListener {
                    private final RelayLog relayLog;
                    private final com.example.e2e.audit.AuditLog auditLog;

                    PledgeChannelListener(RelayLog relayLog, com.example.e2e.audit.AuditLog auditLog) {
                        this.relayLog = relayLog;
                        this.auditLog = auditLog;
                    }

                    @Override
                    public void onMessage(Message message, byte[] pattern) {
                        relayLog.forward(message.getBody());
                        String pledgeId = new String(message.getBody(), java.nio.charset.StandardCharsets.UTF_8);
                        auditLog.record("pledge-relayed", pledgeId, "ok");
                    }
                }
                """);
        Files.writeString(dir.resolve("PledgeRelay.java"), """
                package com.example.e2e.relay;

                import org.springframework.stereotype.Component;

                /** A plain bean Redis calls through MessageListenerAdapters. */
                @Component
                public class PledgeRelay {
                    private final RelayLog relayLog;

                    PledgeRelay(RelayLog relayLog) {
                        this.relayLog = relayLog;
                    }

                    public void onPledge(String pledgeId) {
                        relayLog.record(pledgeId);
                    }

                    public void onRefund(String refundId, String channel) {
                        relayLog.record(refundId);
                    }

                    public void handleMessage(String voucherId) {
                        relayLog.record(voucherId);
                    }
                }
                """);
        Files.writeString(dir.resolve("RedisRelaySetup.java"), """
                package com.example.e2e.relay;

                import org.springframework.beans.factory.annotation.Value;
                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;
                import org.springframework.data.redis.listener.ChannelTopic;
                import org.springframework.data.redis.listener.RedisMessageListenerContainer;
                import org.springframework.data.redis.listener.adapter.MessageListenerAdapter;

                @Configuration
                public class RedisRelaySetup {
                    static final String REFUND_METHOD = "onRefund";

                    @Value("${relay.method:onPledge}")
                    private String relayMethod;

                    @Bean
                    public RedisMessageListenerContainer relayContainer(PledgeChannelListener listener, PledgeRelay relay) {
                        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
                        container.addMessageListener(listener, new ChannelTopic("pledge-events"));
                        container.addMessageListener(new MessageListenerAdapter(relay, "onPledge"), new ChannelTopic("pledges"));
                        container.addMessageListener(new MessageListenerAdapter(relay, REFUND_METHOD), new ChannelTopic("refunds"));
                        container.addMessageListener(new MessageListenerAdapter(relay), new ChannelTopic("vouchers"));
                        return container;
                    }

                    @Bean
                    public MessageListenerAdapter configuredAdapter(PledgeRelay relay) {
                        return new MessageListenerAdapter(relay, relayMethod);
                    }
                }
                """);
        Files.writeString(dir.resolve("PledgeActivator.java"), """
                package com.example.e2e.relay;

                import org.springframework.integration.annotation.ServiceActivator;
                import org.springframework.stereotype.Component;

                /** A Spring Integration endpoint: each message on the input channel calls the method. */
                @Component
                public class PledgeActivator {
                    private final RelayLog relayLog;
                    private final com.example.e2e.audit.AuditLog auditLog;

                    PledgeActivator(RelayLog relayLog, com.example.e2e.audit.AuditLog auditLog) {
                        this.relayLog = relayLog;
                        this.auditLog = auditLog;
                    }

                    @ServiceActivator(inputChannel = "pledgeRequests")
                    public void allot(String pledgeId) {
                        relayLog.record(pledgeId);
                        auditLog.record("pledge-allotted", pledgeId, "ok");
                    }

                    @ServiceActivator(inputChannel = "pledgeReturns")
                    public void giveBack(PledgeReturn command) {
                        relayLog.record(command.pledgeId() + " x" + command.quantity());
                    }
                }
                """);
        Files.writeString(dir.resolve("PledgeReturn.java"), """
                package com.example.e2e.relay;

                /** A message payload: its pledgeId accessor is the MDC value. */
                public record PledgeReturn(String pledgeId, int quantity) {
                }
                """);
        Files.writeString(dir.resolve("VoucherActivator.java"), """
                package com.example.e2e.relay;

                import org.springframework.context.annotation.Bean;
                import org.springframework.integration.annotation.ServiceActivator;
                import org.springframework.messaging.MessageHandler;
                import org.springframework.stereotype.Component;

                @Component
                public class VoucherActivator {
                    private final RelayLog relayLog;

                    VoucherActivator(RelayLog relayLog) {
                        this.relayLog = relayLog;
                    }

                    @ServiceActivator(inputChannel = "voucherRequests")
                    public void issue(String voucherId) {
                        relayLog.record(voucherId);
                    }

                    /** Defines a handler bean: the method is configuration, not a handler. */
                    @Bean
                    @ServiceActivator(inputChannel = "voucherAudits")
                    public MessageHandler voucherAuditHandler() {
                        return message -> relayLog.record("audit");
                    }
                }
                """);
        Files.writeString(dir.resolve("PledgeGrpcService.java"), """
                package com.example.e2e.relay;

                import com.example.proto.PledgeReply;
                import com.example.proto.PledgeRequest;
                import com.example.proto.PledgeServiceGrpc;
                import io.grpc.stub.StreamObserver;
                import java.util.concurrent.Executor;
                import org.springframework.stereotype.Service;

                /** A gRPC service: one call answered before the method returns, one answered later on another thread. */
                @Service
                public class PledgeGrpcService extends PledgeServiceGrpc.PledgeServiceImplBase {
                    private final RelayLog relayLog;
                    private final Executor relayExecutor;

                    PledgeGrpcService(RelayLog relayLog, Executor relayExecutor) {
                        this.relayLog = relayLog;
                        this.relayExecutor = relayExecutor;
                    }

                    @Override
                    public void lookup(PledgeRequest request, StreamObserver<PledgeReply> responseObserver) {
                        String pledgeId = request.getPledgeId();
                        relayLog.record(pledgeId);
                        responseObserver.onNext(PledgeReply.of("found"));
                        responseObserver.onCompleted();
                    }

                    @Override
                    public void watch(PledgeRequest request, StreamObserver<PledgeReply> responseObserver) {
                        String pledgeId = request.getPledgeId();
                        relayLog.record(pledgeId);
                        relayExecutor.execute(() -> {
                            responseObserver.onNext(PledgeReply.of("changed"));
                            responseObserver.onCompleted();
                        });
                    }

                    @Override
                    public StreamObserver<PledgeRequest> upload(StreamObserver<PledgeReply> responseObserver) {
                        return new StreamObserver<>() {
                            @Override
                            public void onNext(PledgeRequest value) {
                                relayLog.record(value.getPledgeId());
                            }

                            @Override
                            public void onError(Throwable t) {
                                responseObserver.onError(t);
                            }

                            @Override
                            public void onCompleted() {
                                responseObserver.onCompleted();
                            }
                        };
                    }
                }
                """);
    };

    static final String RELAY = "src/main/java/com/example/e2e/relay/";

    /** #14: a WebFlux controller and reactive router functions next to the existing Mono service (messaging). */
    static final IoAction REACTIVE_ENTRYPOINTS = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/reactive");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("ReactivePledgeController.java"), """
                package com.example.e2e.reactive;

                import com.example.e2e.messaging.ReactivePledgeLookup;
                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RequestMapping;
                import org.springframework.web.bind.annotation.RestController;
                import reactor.core.publisher.Flux;
                import reactor.core.publisher.Mono;

                /** Spring WebFlux: each method assembles the pipeline the request runs through. */
                @RestController
                @RequestMapping("/reactive-pledges")
                public class ReactivePledgeController {
                    private static final Logger log = LoggerFactory.getLogger(ReactivePledgeController.class);
                    private final ReactivePledgeLookup lookup;

                    ReactivePledgeController(ReactivePledgeLookup lookup) {
                        this.lookup = lookup;
                    }

                    @GetMapping("/{pledgeId}")
                    public Mono<String> show(@PathVariable String pledgeId) {
                        return lookup.find(pledgeId);
                    }

                    @PostMapping("/{pledgeId}/hold")
                    public Mono<String> hold(@PathVariable String pledgeId) {
                        return lookup.find(pledgeId).map(String::toUpperCase);
                    }

                    @GetMapping("/{pledgeId}/preview")
                    public Mono<String> preview(@PathVariable String pledgeId) {
                        return lookup.find(pledgeId)
                                .onErrorResume(e -> Mono.just("unknown"));
                    }

                    @PostMapping("/{pledgeId}/release")
                    public Mono<String> release(@PathVariable String pledgeId) {
                        return lookup.find(pledgeId)
                                .doOnNext(found -> log.info("Pledge released [pledgeId={}]", pledgeId));
                    }

                    @GetMapping("/recent")
                    public Flux<String> recent() {
                        return Flux.just("first", "second");
                    }
                }
                """);
        Files.writeString(dir.resolve("ReactivePledgeRoutes.java"), """
                package com.example.e2e.reactive;

                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;
                import org.springframework.web.reactive.function.server.RequestPredicates;
                import org.springframework.web.reactive.function.server.RouterFunction;
                import org.springframework.web.reactive.function.server.RouterFunctions;
                import org.springframework.web.reactive.function.server.ServerResponse;

                /** WebFlux functional endpoints. */
                @Configuration
                public class ReactivePledgeRoutes {
                    @Bean
                    public RouterFunction<ServerResponse> reactivePledgeRouter(ReactivePledgeHandler handler) {
                        return RouterFunctions.route()
                                .path("/reactive-routes", builder -> builder
                                        .GET("/{pledgeId}", handler::show)
                                        .POST("", handler::register))
                                .build();
                    }

                    @Bean
                    public RouterFunction<ServerResponse> reactivePledgeRemoval(ReactivePledgeHandler handler) {
                        return RouterFunctions.route(RequestPredicates.DELETE("/reactive-routes/{pledgeId}"), handler::remove);
                    }
                }
                """);
        Files.writeString(dir.resolve("ReactivePledgeHandler.java"), """
                package com.example.e2e.reactive;

                import com.example.e2e.messaging.ReactivePledgeLookup;
                import org.springframework.stereotype.Component;
                import org.springframework.web.reactive.function.server.ServerRequest;
                import org.springframework.web.reactive.function.server.ServerResponse;
                import reactor.core.publisher.Mono;

                @Component
                public class ReactivePledgeHandler {
                    private final ReactivePledgeLookup lookup;

                    ReactivePledgeHandler(ReactivePledgeLookup lookup) {
                        this.lookup = lookup;
                    }

                    public Mono<ServerResponse> show(ServerRequest request) {
                        String pledgeId = request.pathVariable("pledgeId");
                        return lookup.find(pledgeId).flatMap(found -> ServerResponse.ok().bodyValue(found));
                    }

                    public Mono<ServerResponse> register(ServerRequest request) {
                        return request.bodyToMono(String.class).flatMap(body -> ServerResponse.accepted().build());
                    }

                    public Mono<ServerResponse> remove(ServerRequest request) {
                        return lookup.find(request.pathVariable("pledgeId")).then(ServerResponse.noContent().build());
                    }
                }
                """);
    };

    static final String REACTIVE = "src/main/java/com/example/e2e/reactive/";
}
