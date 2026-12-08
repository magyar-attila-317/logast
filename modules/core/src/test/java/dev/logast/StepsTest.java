package dev.logast;

import dev.logast.catalog.RuleCatalog;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;

/** Every rule belongs to exactly one pipeline step (docs/pipeline-plan.md). */
class StepsTest {
    @Test
    void everyRuleHasAStep() {
        for (String rule : RuleCatalog.all()) {
            assertThatCode(() -> RuleCatalog.stepOf(rule)).as(rule).doesNotThrowAnyException();
        }
    }
}
