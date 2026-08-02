plugins {
    java
    id("org.springframework.boot") version "3.5.3"
    id("io.spring.dependency-management") version "1.1.7"
    id("com.diffplug.spotless") version "7.0.4"
    id("me.champeau.jmh") version "0.7.3"
}

group = "dev.tape"
version = "0.0.1-SNAPSHOT"
description = "tape order book engine"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")

    // WebSocket: spring-websocket plus tomcat-embed-websocket. The JDK ships a WebSocket
    // *client* (java.net.http.WebSocket, which the integration test uses) but no server, and
    // the replay transport is a server endpoint. No broker and no STOMP -- one publisher and
    // one subscriber per connection have nothing to route.
    implementation("org.springframework.boot:spring-boot-starter-websocket")

    // Flyway: versioned, ordered, checksummed schema. The alternative is
    // hand-run SQL, which is how schemas drift between machines -- and a book
    // that reconstructs differently per machine is the one thing this repo
    // exists to prevent.
    implementation("org.flywaydb:flyway-core")
    implementation("org.flywaydb:flyway-database-postgresql")
    // Compile scope, not runtime: the COPY ingest path uses PGConnection/CopyIn directly.
    implementation("org.postgresql:postgresql")

    // Actuator: the readiness probe compose and the e2e harness wait on, and the surface
    // Micrometer publishes metrics through. Endpoints are locked down in application.yml --
    // health and prometheus only -- because the default set exposes configuration and environment.
    implementation("org.springframework.boot:spring-boot-starter-actuator")

    // Prometheus exposition at /actuator/prometheus. Runtime-only: nothing compiles against it,
    // the registry is discovered. Without a registry Micrometer records into a no-op and every
    // meter reads zero, which is worse than not having them.
    implementation("io.micrometer:micrometer-registry-prometheus")

    // Traces. Micrometer's Observation API is instrumented once per call site and emits *both* a
    // span and a timer, so ingest/seek/detect/narrate are traced and measured from one line rather
    // than two that can disagree. The OTel bridge is what makes those spans OpenTelemetry spans;
    // the OTLP exporter is what gets them out of the process to a collector.
    implementation("io.micrometer:micrometer-tracing-bridge-otel")
    implementation("io.opentelemetry:opentelemetry-exporter-otlp")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    // Testcontainers: the migrations create hypertables, compression policies and
    // jsonb columns. H2 has none of those, so testing against it would assert that
    // fiction works. This runs the real TimescaleDB image the compose file uses.
    testImplementation("org.testcontainers:junit-jupiter")
    testImplementation("org.testcontainers:postgresql")

    // Property-based testing. Generates message sequences we would not think to
    // write by hand and shrinks a failure to a minimal case. The book core has
    // invariants (never crossed, index size == sum of queue sizes) that are far
    // better stated once than enumerated as examples.
    testImplementation("net.jqwik:jqwik:1.9.3")
}

jmh {
    // One fork, warmed up, is enough to get a stable throughput number for a
    // single-threaded in-memory replay. Raise iterations when comparing changes.
    fork = 1
    // A full-day replay allocates enough that the first timed iteration is still
    // climbing; five warmups and ten measurements keep the confidence interval tight
    // enough for the number to mean something.
    warmupIterations = 5
    iterations = 10
    benchmarkMode = listOf("thrpt")
    timeUnit = "s"
    jmhVersion = "1.37"

    // Running one benchmark, and running it under a profiler, are the two things anyone actually
    // does from the command line. Wiring them to properties beats editing this file to answer a
    // question -- and an edit to run a benchmark is an edit that gets committed by accident.
    //   ./gradlew jmh -Pjmh.include=ItchParseBenchmark
    //   ./gradlew jmh -Pjmh.include=ItchParseBenchmark -Pjmh.profilers=gc
    providers.gradleProperty("jmh.include").orNull?.let { includes.add(it) }
    providers.gradleProperty("jmh.profilers").orNull?.let { profilers.add(it) }
}
// Boot's `jar` task produces an extra `-plain.jar` alongside the executable one. Nothing consumes
// it -- there is no other module to depend on this -- and two jars in build/libs makes
// `COPY build/libs/*.jar` in the Dockerfile ambiguous, which fails as a copy of two files onto one
// filename. One artifact, so the image is built from the only thing there is.
tasks.named<Jar>("jar") {
    enabled = false
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    // Warnings are defects. If a warning is genuinely wrong, suppress it at the
    // narrowest scope with a comment explaining why -- do not widen this list.
    options.compilerArgs.addAll(listOf("-Xlint:all,-processing", "-Werror"))
}

// JMH writes its own harness sources from our @Benchmark methods. They are not ours
// to keep warning-clean and -Werror would fail the build on generated code. Scoped
// to the generated set alone: main, test and our own benchmark sources stay strict.
tasks.named<JavaCompile>("jmhCompileGeneratedClasses") {
    options.compilerArgs.removeAll(listOf("-Xlint:all,-processing", "-Werror"))
    options.compilerArgs.add("-Xlint:none")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()

    // docker-java still negotiates Docker API 1.32 by default, and Docker 29 refuses
    // anything below 1.40 outright ("client version 1.32 is too old"). 1.41 is the
    // oldest version every engine we care about accepts -- Docker 20.10 and up --
    // so it satisfies both ends. Override with -Dapi.version= if a host needs it.
    systemProperty("api.version", providers.systemProperty("api.version").getOrElse("1.41"))
    testLogging {
        events("passed", "skipped", "failed")
        // A golden-file failure is only useful if the divergence it reports is visible
        // in the console, not buried in the HTML report.
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStackTraces = false
    }
}

spotless {
    java {
        target("src/**/*.java")
        palantirJavaFormat("2.68.0")
        removeUnusedImports()
        trimTrailingWhitespace()
        endWithNewline()
    }
}
