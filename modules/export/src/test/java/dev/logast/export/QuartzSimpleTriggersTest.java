package dev.logast.export;

import dev.logast.Fixtures;
import dev.logast.Logast;
import dev.logast.kb.CodeMode;
import dev.logast.kb.KnowledgeBase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #342: a job whose trigger is a simple one has a schedule too: a {@code SimpleTriggerFactoryBean} that does not repeat
 * fires once at startup (after its start delay), one with an interval every so often; a {@code TriggerBuilder} with a
 * {@code SimpleScheduleBuilder} the same.
 */
class QuartzSimpleTriggersTest {
    @TempDir
    Path tmp;

    private static void write(Path root, String cls, String code) throws IOException {
        Path f = root.resolve("src/main/java/com/example/warm/" + cls + ".java");
        Files.createDirectories(f.getParent());
        Files.writeString(f, code);
    }

    private static Path service(Path tmp) throws IOException {
        Path root = tmp.resolve("warm");
        Files.createDirectories(root);
        Files.writeString(root.resolve("build.gradle.kts"), "plugins { java }\n");
        for (String job : List.of("WarmupJob", "PollJob", "RetryJob")) {
            write(root, job, """
                    package com.example.warm;

                    import org.quartz.Job;
                    import org.quartz.JobExecutionContext;

                    public class %s implements Job {
                        @Override
                        public void execute(JobExecutionContext context) {
                        }
                    }
                    """.formatted(job));
        }
        write(root, "JobsConfig", """
                package com.example.warm;

                import org.quartz.JobBuilder;
                import org.quartz.JobDetail;
                import org.quartz.SimpleScheduleBuilder;
                import org.quartz.SimpleTrigger;
                import org.quartz.Trigger;
                import org.quartz.TriggerBuilder;
                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;
                import org.springframework.scheduling.quartz.JobDetailFactoryBean;
                import org.springframework.scheduling.quartz.SimpleTriggerFactoryBean;

                @Configuration
                public class JobsConfig {
                    @Bean
                    public JobDetailFactoryBean warmupJobDetail() {
                        JobDetailFactoryBean f = new JobDetailFactoryBean();
                        f.setJobClass(WarmupJob.class);
                        f.setDurability(true);
                        return f;
                    }

                    @Bean
                    public SimpleTriggerFactoryBean warmupTrigger(JobDetail warmupJobDetail) {
                        SimpleTriggerFactoryBean t = new SimpleTriggerFactoryBean();
                        t.setJobDetail(warmupJobDetail);
                        t.setRepeatCount(0);
                        t.setStartDelay(5000L);
                        t.setMisfireInstruction(SimpleTrigger.MISFIRE_INSTRUCTION_FIRE_NOW);
                        return t;
                    }

                    @Bean
                    public JobDetailFactoryBean retryJobDetail() {
                        JobDetailFactoryBean f = new JobDetailFactoryBean();
                        f.setJobClass(RetryJob.class);
                        f.setDurability(true);
                        return f;
                    }

                    @Bean
                    public SimpleTriggerFactoryBean retryTrigger(JobDetail retryJobDetail) {
                        SimpleTriggerFactoryBean t = new SimpleTriggerFactoryBean();
                        t.setJobDetail(retryJobDetail);
                        t.setRepeatInterval(60000L);
                        t.setRepeatCount(3);
                        return t;
                    }

                    @Bean
                    public JobDetail pollJobDetail() {
                        return JobBuilder.newJob(PollJob.class).withIdentity("poll").storeDurably().build();
                    }

                    @Bean
                    public Trigger pollTrigger(JobDetail pollJobDetail) {
                        return TriggerBuilder.newTrigger().forJob(pollJobDetail).withIdentity("poll-trigger")
                                .withSchedule(SimpleScheduleBuilder.simpleSchedule().withIntervalInSeconds(30).repeatForever())
                                .build();
                    }
                }
                """);
        return root;
    }

    private static String job(String facts, String cls) {
        return facts.lines().filter(l -> l.contains("\"id\":\"job:warm:com.example.warm." + cls)).findFirst().orElseThrow(
                () -> new AssertionError("no " + cls + " in " + facts));
    }

    @Test
    void simpleTriggersGiveTheirJobsASchedule() throws IOException {
        Path root = service(tmp);
        StringWriter out = new StringWriter();
        Export.java(root, Fixtures.classpath(), Logast.policy(root, null), "warm", "test", out);
        String facts = out.toString();
        assertThat(job(facts, "WarmupJob")).contains("\"simpleSchedule\":\"once at startup (after 5s)\"");
        assertThat(job(facts, "RetryJob")).contains("\"simpleSchedule\":\"every 1m, 3 more times after the first\"");
        assertThat(job(facts, "PollJob")).contains("\"simpleSchedule\":\"every 30s\"");

        Path kb = Files.createDirectories(tmp.resolve("kb"));
        Files.writeString(kb.resolve("warm.jsonl"), facts);
        CodeMode.Result r = CodeMode.run(KnowledgeBase.load(List.of(kb)), "return schedule('job:warm:com.example.warm.WarmupJob')");
        assertThat(r.error()).isNull();
        assertThat(r.json()).contains("once at startup (after 5s)");
        assertThat(r.notes()).noneMatch(n -> n.contains("not known"));
    }
}
