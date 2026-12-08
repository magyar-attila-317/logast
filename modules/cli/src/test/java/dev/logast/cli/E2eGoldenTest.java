package dev.logast.cli;


import java.util.*;
import static dev.logast.cli.E2eErrorFixtures.*;
import static dev.logast.cli.E2eTracingFixtures.*;
import static dev.logast.cli.E2eEntrypointFixtures.*;
import static dev.logast.cli.E2eAuditFixtures.*;
import static dev.logast.cli.E2eResilienceFixtures.*;


/**
 * End to end, the way a person migrates a service: {@code logast apply . --auto --write} on e2e/before (shapes real
 * services showed), then every file and the printed output must equal e2e/expected. The result must compile.
 * A second apply is recorded too: what it still changes shows up in the snapshot.
 * <p>After an intended behaviour change: {@code ./gradlew :cli:test -Pe2e.update}, then review the diff of e2e/expected.
 */
abstract class E2eGoldenTest extends E2eExportScenarios {
    // #397: the scenarios are in E2e*Scenarios, one file per area; E2eShard0..7 extend this class and run them
}
