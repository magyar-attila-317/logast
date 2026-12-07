plugins {
    `java-library`
    `maven-publish`   // the cli depends on it, and the Gradle plugin publishes the cli (#115)
}

description = "logast fleet: many services at once: the snapshots, the overview, the report page, the rollout (#397)"

dependencies {
    api(project(":core"))
    api(project(":export"))   // the calls and entrypoints of each service (ServiceSurface), git facts
    api(project(":kb"))   // the report's servers and notes come from the fleet's knowledge base

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.test {
    useJUnitPlatform()
}
