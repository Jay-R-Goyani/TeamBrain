import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.springframework.boot.gradle.plugin.SpringBootPlugin

plugins {
    java
    id("org.springframework.boot") version "4.1.3"
}

group = "com.teambrain"
version = "0.1.0-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
}

// Keep in step with the Boot version (Modulith 2.1.x is built against Boot 4.1.x).
val springModulithVersion = "2.1.3"
val awsSdkVersion = "2.59.11"
// 3.x line: plain Java 11+ API, every common office/PDF/HTML parser in one package
val tikaVersion = "3.2.3"

dependencies {
    implementation(platform(SpringBootPlugin.BOM_COORDINATES))
    implementation(platform("org.springframework.modulith:spring-modulith-bom:$springModulithVersion"))
    implementation(platform("software.amazon.awssdk:bom:$awsSdkVersion"))
    testImplementation(platform("org.springframework.modulith:spring-modulith-bom:$springModulithVersion"))

    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    // /actuator/prometheus on the management port (prod profile)
    runtimeOnly("io.micrometer:micrometer-registry-prometheus")
    // traces: Micrometer Tracing over the OpenTelemetry SDK; OTLP export when an endpoint is set
    implementation("org.springframework.boot:spring-boot-starter-opentelemetry")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-oauth2-resource-server")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.springframework.boot:spring-boot-starter-kafka")
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    implementation("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")

    implementation("org.springframework.modulith:spring-modulith-starter-jdbc")
    implementation("org.springframework.modulith:spring-modulith-events-kafka")

    implementation("software.amazon.awssdk:s3") {
        exclude(group = "software.amazon.awssdk", module = "netty-nio-client")
        exclude(group = "software.amazon.awssdk", module = "apache-client")
    }
    implementation("software.amazon.awssdk:url-connection-client")

    implementation("org.apache.tika:tika-core:$tikaVersion")
    implementation("org.apache.tika:tika-parsers-standard-package:$tikaVersion")
    implementation("com.pgvector:pgvector:0.1.6")
    // 3.1.x is the line built against Boot 4.1 (3.2 needs Boot 4.2)
    implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:3.1.1")

    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-starter-actuator-test")
    testImplementation("org.springframework.boot:spring-boot-starter-security-test")
    testImplementation("org.springframework.modulith:spring-modulith-starter-test")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-kafka")
    testImplementation("org.awaitility:awaitility")
    // TracesTests runs the real Micrometer-over-OpenTelemetry tracer
    testImplementation("io.micrometer:micrometer-tracing-bridge-otel")
    testImplementation("net.jqwik:jqwik:1.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.jar {
    enabled = false
}

tasks.withType<JavaCompile>().configureEach {
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Xlint:-processing", "-Xlint:-serial", "-Werror", "-parameters"))
}

tasks.test {
    // live tests talk to real Google/Atlassian/Slack accounts: only via the liveTest task;
    // performance tests run on their own (performanceTest)
    useJUnitPlatform { excludeTags("live", "performance", "evaluation", "heldout") }
    // tests get their infrastructure from Testcontainers, not the developer's .env
    environment("TEAMBRAIN_ENV_FILE", "none")
    testLogging {
        events("failed")
        exceptionFormat = TestExceptionFormat.FULL
    }
}

tasks.register<Test>("evaluation") {
    description = "Search/answer evaluation on evals/datasets (report in evals/results). TB_EVAL_* switch models."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("evaluation") }
    environment("TEAMBRAIN_ENV_FILE", "none")
    outputs.upToDateWhen { false }
    testLogging {
        events("passed", "failed")
        showStandardStreams = true
        exceptionFormat = TestExceptionFormat.FULL
    }
}

tasks.register<Test>("evaluationHeldout") {
    description = "Held-out evaluation on the real GitLab handbook (evals/datasets/gitlab-handbook-heldout-v1). Measurement only."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("heldout") }
    environment("TEAMBRAIN_ENV_FILE", "none")
    // tens of thousands of chunks: give the test JVM room
    maxHeapSize = "4g"
    outputs.upToDateWhen { false }
    testLogging {
        events("passed", "failed")
        showStandardStreams = true
        exceptionFormat = TestExceptionFormat.FULL
    }
}

tasks.register<Test>("performanceTest") {
    description = "Measures principalsOf / visibleDocuments latency (report in build/reports)."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("performance") }
    environment("TEAMBRAIN_ENV_FILE", "none")
    outputs.upToDateWhen { false }
    testLogging {
        events("passed", "failed")
        showStandardStreams = true
        exceptionFormat = TestExceptionFormat.FULL
    }
}

tasks.register<Test>("liveTest") {
    description = "Runs tests against real source accounts (needs TB_LIVE_* environment variables)."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("live") }
    environment("TEAMBRAIN_ENV_FILE", "none")
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = TestExceptionFormat.FULL
    }
}
