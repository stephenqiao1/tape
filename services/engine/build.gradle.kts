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

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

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
