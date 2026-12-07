package dev.logast.export;

import dev.logast.Fixtures;
import dev.logast.Logast;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #341: a durable Quartz job with no trigger of its own runs when something starts it: another job through a "finished"
 * event its listener reacts to (published through a wrapper of Spring's publisher), another job calling a service
 * directly, or an endpoint. Each starter {@code runs} the job it triggers, found by following the code.
 */
class QuartzStartersTest {
    @TempDir
    Path tmp;

    private static void write(Path root, String cls, String code) throws IOException {
        Path f = root.resolve("src/main/java/com/example/flow/" + cls + ".java");
        Files.createDirectories(f.getParent());
        Files.writeString(f, code);
    }

    private static Path service(Path tmp) throws IOException {
        Path root = tmp.resolve("flow");
        Files.createDirectories(root);
        Files.writeString(root.resolve("build.gradle.kts"), "plugins { java }\n");
        for (String job : List.of("RatioJob", "SalesJob")) {
            write(root, job, """
                    package com.example.flow;

                    import org.quartz.Job;
                    import org.quartz.JobExecutionContext;

                    public class %s implements Job {
                        @Override
                        public void execute(JobExecutionContext context) {
                        }
                    }
                    """.formatted(job));
        }
        write(root, "FlowEvent", """
                package com.example.flow;

                public interface FlowEvent {
                }
                """);
        write(root, "EnrichFinished", """
                package com.example.flow;

                public record EnrichFinished(String country, boolean stopChain) implements FlowEvent {
                }
                """);
        write(root, "EventPublisher", """
                package com.example.flow;

                import org.springframework.context.ApplicationEventPublisher;
                import org.springframework.stereotype.Component;

                @Component
                public class EventPublisher {
                    private final ApplicationEventPublisher publisher;

                    public EventPublisher(ApplicationEventPublisher publisher) {
                        this.publisher = publisher;
                    }

                    public void publish(FlowEvent event) {
                        publisher.publishEvent(event);
                    }
                }
                """);
        write(root, "EnrichJob", """
                package com.example.flow;

                import org.quartz.Job;
                import org.quartz.JobExecutionContext;

                public class EnrichJob implements Job {
                    private final EventPublisher events;

                    public EnrichJob(EventPublisher events) {
                        this.events = events;
                    }

                    @Override
                    public void execute(JobExecutionContext context) {
                        events.publish(new EnrichFinished("GB", false));
                    }
                }
                """);
        write(root, "EnrichFinishedListener", """
                package com.example.flow;

                import org.springframework.context.event.EventListener;
                import org.springframework.stereotype.Component;

                @Component
                public class EnrichFinishedListener {
                    private final JobService jobs;

                    public EnrichFinishedListener(JobService jobs) {
                        this.jobs = jobs;
                    }

                    @EventListener
                    public void handle(EnrichFinished event) {
                        if (!event.stopChain()) {
                            jobs.runRatioJob(event.country());
                        }
                    }
                }
                """);
        write(root, "TotalsJob", """
                package com.example.flow;

                import org.quartz.Job;
                import org.quartz.JobExecutionContext;

                public class TotalsJob implements Job {
                    private final JobService jobs;

                    public TotalsJob(JobService jobs) {
                        this.jobs = jobs;
                    }

                    @Override
                    public void execute(JobExecutionContext context) {
                        jobs.runSalesJob("IE");
                    }
                }
                """);
        write(root, "JobService", """
                package com.example.flow;

                import org.quartz.JobDataMap;
                import org.quartz.JobDetail;
                import org.quartz.JobKey;
                import org.quartz.Scheduler;
                import org.springframework.stereotype.Service;

                @Service
                public class JobService {
                    private final Scheduler scheduler;
                    private final JobDetail ratioJobDetail;
                    private final JobDetail salesJobDetail;

                    public JobService(Scheduler scheduler, JobDetail ratioJobDetail, JobDetail salesJobDetail) {
                        this.scheduler = scheduler;
                        this.ratioJobDetail = ratioJobDetail;
                        this.salesJobDetail = salesJobDetail;
                    }

                    public void runRatioJob(String country) {
                        JobDataMap data = new JobDataMap();
                        data.put("country", country);
                        runJob(ratioJobDetail.getKey(), data);
                    }

                    public void runSalesJob(String country) {
                        JobDataMap data = new JobDataMap();
                        data.put("country", country);
                        runJob(salesJobDetail.getKey(), data);
                    }

                    private void runJob(JobKey key, JobDataMap data) {
                        try {
                            scheduler.triggerJob(key, data);
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                    }
                }
                """);
        write(root, "JobsConfig", """
                package com.example.flow;

                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;
                import org.springframework.scheduling.quartz.JobDetailFactoryBean;

                @Configuration
                public class JobsConfig {
                    @Bean
                    public JobDetailFactoryBean ratioJobDetail() {
                        JobDetailFactoryBean f = new JobDetailFactoryBean();
                        f.setJobClass(RatioJob.class);
                        f.setDurability(true);
                        return f;
                    }

                    @Bean
                    public JobDetailFactoryBean salesJobDetail() {
                        JobDetailFactoryBean f = new JobDetailFactoryBean();
                        f.setJobClass(SalesJob.class);
                        f.setDurability(true);
                        return f;
                    }
                }
                """);
        write(root, "RatioController", """
                package com.example.flow;

                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class RatioController {
                    private final JobService jobs;

                    public RatioController(JobService jobs) {
                        this.jobs = jobs;
                    }

                    @PostMapping("/ratio/calculate")
                    public void calculate() {
                        jobs.runRatioJob("GB");
                    }
                }
                """);
        return root;
    }

    private static List<String> runs(String facts, String to) {
        return facts.lines().filter(l -> l.contains("\"kind\":\"runs\"") && l.contains("\"to\":\"" + to + "\"")).toList();
    }

    @Test
    void whatStartsAJobRunsIt() throws IOException {
        Path root = service(tmp);
        StringWriter out = new StringWriter();
        Export.java(root, Fixtures.classpath(), Logast.policy(root, null), "flow", "test", out);
        String facts = out.toString();
        List<String> ratio = runs(facts, "job:flow:com.example.flow.RatioJob");
        assertThat(ratio).as(facts).anyMatch(l -> l.contains("\"from\":\"job:flow:com.example.flow.EnrichJob\""));
        assertThat(ratio).as("the endpoint starts it on demand").anyMatch(l -> l.contains("\"from\":\"endpoint:"));
        assertThat(ratio).as("the job that only finishes another").noneMatch(l -> l.contains("TotalsJob"));
        List<String> sales = runs(facts, "job:flow:com.example.flow.SalesJob");
        assertThat(sales).as(facts).anyMatch(l -> l.contains("\"from\":\"job:flow:com.example.flow.TotalsJob\""))
                .noneMatch(l -> l.contains("EnrichJob"))
                .as("the job's own Quartz entrypoint is the job, not a second starter")
                .noneMatch(l -> l.contains("\"from\":\"listener:flow:quartz "));
    }
}
