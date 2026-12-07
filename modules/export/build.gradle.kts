plugins {
    `java-library`
    `maven-publish`   // the cli depends on it, and the Gradle plugin publishes the cli (#115)
}

description = "logast export: the extractors that turn code, builds, configuration and deployments into facts (#397)"

dependencies {
    api(project(":core"))
    implementation(libs.jsqlparser)   // #154: which tables SQL in the code reads and writes
    // #157: logast export --flyway runs a service's migrations in a throwaway PostgreSQL
    implementation(libs.flyway.core)
    runtimeOnly(libs.flyway.postgresql)
    implementation(libs.testcontainers.postgresql)
    runtimeOnly(libs.postgresql)
    implementation(libs.hcl4j)   // #166: Terraform / Terragrunt files, read without the CLIs

    testImplementation(testFixtures(project(":core")))
    testImplementation(project(":kb"))   // the extractors' tests load what they write (#174)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj)
    testRuntimeOnly(libs.junit.launcher)
}

// #172: the libraries services read and write files with, on the test classpath only (FileAccessTest resolves their types)
val fileLibs by configurations.creating
dependencies {
    fileLibs("com.azure:azure-storage-blob:12.36.1")
    fileLibs("com.github.mwiede:jsch:2.28.6")
    fileLibs("com.hierynomus:sshj:0.41.0")
    fileLibs("org.springframework.integration:spring-integration-sftp:7.1.2")
}

val fixture = project(":fixtures:sample-app")

tasks.test {
    useJUnitPlatform()
    dependsOn(":fixtures:sample-app:writeClasspath")
    inputs.files(fileLibs)
    systemProperty("logast.test.filelibs", fileLibs.asPath)
    systemProperty("logast.fixture.root", fixture.projectDir.absolutePath)
    systemProperty("logast.fixture.classpath", fixture.layout.buildDirectory.file("classpath.txt").get().asFile.absolutePath)
    inputs.dir(fixture.projectDir.resolve("src"))
    maxHeapSize = "2g"
}
