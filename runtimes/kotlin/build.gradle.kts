import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.5.0"
    kotlin("plugin.serialization") version "2.5.0"
    id("org.jetbrains.kotlinx.kover") version "0.9.11"
}

group = "io.modularmonolith"
version = "1.0.0"

dependencies {
    implementation("io.ktor:ktor-server-netty:3.6.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("com.zaxxer:HikariCP:7.1.0")
    implementation("org.postgresql:postgresql:42.7.15")
    implementation("com.rabbitmq:amqp-client:5.39.0")
    implementation("com.nimbusds:nimbus-jose-jwt:10.11.1")
    // Argon2id where libsodium is not installed; see NativeArgon2id.kt.
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    implementation("ch.qos.logback:logback-classic:1.6.10")

    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("com.lemonappdev:konsist:0.18.1")
}

kotlin {
    jvmToolchain(27)
    compilerOptions {
        jvmTarget = JvmTarget.JVM_27
        // The compiler reports only that there are warnings when they are errors; `-PshowWarnings` lists them.
        allWarningsAsErrors = !providers.gradleProperty("showWarnings").isPresent
        extraWarnings = true
    }
}

val mainClassName = "io.modularmonolith.api.MainKt"

tasks.jar {
    archiveFileName = "app.jar"
    manifest { attributes("Main-Class" to mainClassName) }
}

/** The runtime dependencies as separate jars, so the image keeps them in a layer of their own. */
val copyDependencies = tasks.register<Sync>("copyDependencies") {
    from(configurations.runtimeClasspath)
    into(layout.buildDirectory.dir("dependencies"))
}

tasks.assemble { dependsOn(copyDependencies) }

tasks.test {
    useJUnitPlatform()
    // Argon2id calls libsodium through the Foreign Function and Memory API.
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // The architecture tests read the sources, which Gradle does not otherwise see as an input of the tests.
    inputs.dir("src/main").withPathSensitivity(PathSensitivity.RELATIVE)
    testLogging {
        events("failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// `gradle test` never checks coverage. `koverVerify` (part of `gradle check`) does, and only the full verification runs
// it: the integration tests need PostgreSQL and RabbitMQ, and without them most of the code does not run.
val minLineCoverage = providers.gradleProperty("minLineCoverage").map(String::toInt).orElse(96)

kover {
    reports {
        verify {
            rule("Line coverage") {
                minBound(minLineCoverage)
            }
        }
    }
}
