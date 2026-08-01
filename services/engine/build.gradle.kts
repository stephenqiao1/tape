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

    // Flyway: versioned, ordered, checksummed schema. The alternative is
    // hand-run SQL, which is how schemas drift between machines -- and a book
    // that reconstructs differently per machine is the one thing this repo
    // exists to prevent.
    implementation("org.flywaydb:flyway-core")
    implementation("org.flywaydb:flyway-database-postgresql")
    // Compile scope, not runtime: the COPY ingest path uses PGConnection/CopyIn directly.
    implementation("org.postgresql:postgresql")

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
