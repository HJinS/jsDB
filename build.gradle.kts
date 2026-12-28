import dev.detekt.gradle.Detekt
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    val kotlinVersion = "2.4.20"
    kotlin("jvm") version kotlinVersion
    kotlin("plugin.serialization") version kotlinVersion
    application
    id("org.jetbrains.kotlinx.kover") version "0.9.11"
    id("org.jlleitschuh.gradle.ktlint") version "15.0.1"
    id("dev.detekt") version "2.0.0-alpha.8"
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

group = "js.db"
version = "1.0-SNAPSHOT"

repositories {
    mavenCentral()
}

val kotestVersion = "6.2.7"

dependencies {
    implementation("org.slf4j:slf4j-api:2.0.20")
    implementation("org.apache.logging.log4j:log4j-core:2.26.1")
    implementation("org.apache.logging.log4j:log4j-slf4j2-impl:2.26.1")

    implementation("io.github.oshai:kotlin-logging:8.0.7")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-core:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("org.jetbrains.kotlin:kotlin-reflect:2.5.0")
    implementation("com.sksamuel.hoplite:hoplite-core:3.0.11")
    implementation("com.sksamuel.hoplite:hoplite-yaml:3.0.11")
    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
    testImplementation("io.mockk:mockk:1.14.13")
    testImplementation("io.kotest:kotest-runner-junit5:$kotestVersion")
    testImplementation("io.kotest:kotest-assertions-core:$kotestVersion")
    testImplementation("io.kotest:kotest-property:$kotestVersion")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    systemProperty("kotest.framework.classpath.scanning.autoscan.disable", "true")
    systemProperty("kotest.framework.parallelism", (Runtime.getRuntime().availableProcessors() - 1).coerceAtLeast(1))
    jvmArgs("-XX:+EnableDynamicAgentLoading")
    systemProperty("net.bytebuddy.experimental", "true")
    testLogging {
        events("passed", "failed")
        showStandardStreams = true
    }
    afterSuite(
        KotlinClosure2({ desc: TestDescriptor, result: TestResult ->
            if (desc.parent == null) {
                println(
                    "\nTest Results: ${result.resultType} (${result.testCount} tests, ${result.successfulTestCount} passed, ${result.failedTestCount} failed, ${result.skippedTestCount} skipped)",
                )
            }
        }),
    )
}

// --- Stress: repeat the race-sensitive specs to catch interleavings that a single run rarely hits ---
// Targets: specs tagged @Tags(CONCURRENCY) (see src/test/kotlin/helper/TestTags.kt for the criterion).
// Each repetition is its own Test task (stressTest1..N), so it runs in a fresh JVM and keeps its own reports:
//   build/reports/stress/iteration-<i>, build/test-results/stress/iteration-<i>
// Usage: ./gradlew stressTest -PstressRepeat=<N> --continue   (--continue runs every repetition even after a failure)
val stressRepeat = providers.gradleProperty("stressRepeat").map(String::toInt).getOrElse(3)
require(stressRepeat >= 1) { "stressRepeat must be >= 1, was $stressRepeat" }

val stressIterations =
    (1..stressRepeat).map { iteration ->
        tasks.register<Test>("stressTest$iteration") {
            group = "verification"
            description = "Concurrency-tagged specs, repetition $iteration of $stressRepeat."
            testClassesDirs = sourceSets.test.get().output.classesDirs
            classpath = sourceSets.test.get().runtimeClasspath
            systemProperty("kotest.tags", "Concurrency")
            reports.html.outputLocation.set(layout.buildDirectory.dir("reports/stress/iteration-$iteration"))
            reports.junitXml.outputLocation.set(layout.buildDirectory.dir("test-results/stress/iteration-$iteration"))
            outputs.upToDateWhen { false }
            if (iteration > 1) mustRunAfter("stressTest${iteration - 1}")
        }
    }

tasks.register("stressTest") {
    group = "verification"
    description = "Runs the concurrency-tagged specs -PstressRepeat times (default $stressRepeat)."
    dependsOn(stressIterations)
}

kover {
    currentProject {
        instrumentation {
            // Coverage comes from `test`; the stress repetitions must not become dependencies of check/koverVerify.
            disabledForTestTasks.addAll(stressIterations.map { it.name })
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_25)
        // Optional: 자주 사용하는 설정 예시
        freeCompilerArgs.addAll(
            "-jvm-default=enable",
        )
    }
}

application {
    mainClass.set("MainKt")
}

// --- Lint: the project's rules live in .editorconfig (ktlint) and config/detekt/detekt.yml, not in any editor ---
ktlint {
    version.set("1.8.0")
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(files("config/detekt/detekt.yml"))
    baseline = file("config/detekt/baseline.xml")
}

tasks.withType<Detekt>().configureEach {
    // CI uploads the SARIF report to GitHub code scanning; paths in it must be relative to the repository root.
    basePath.set(rootDir.absolutePath)
    reports {
        sarif.required.set(true)
    }
}
