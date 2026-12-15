plugins {
    kotlin("jvm") version "2.2.21"
    kotlin("plugin.serialization") version "2.2.21"
    application
    jacoco
}

group = "org.p2pgate"
version = "0.1.0"

kotlin {
    jvmToolchain(17)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

val ktorVersion = "3.0.3"

dependencies {
    implementation(project(":oracle-monero"))
    implementation(project(":rosen-offchain"))
    implementation("org.ergoplatform:ergo-appkit_2.13:6.0.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("io.ktor:ktor-server-core:$ktorVersion")
    implementation("io.ktor:ktor-server-netty:$ktorVersion")
    implementation("io.ktor:ktor-server-content-negotiation:$ktorVersion")
    implementation("io.ktor:ktor-server-status-pages:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-json:$ktorVersion")
    implementation("io.ktor:ktor-client-core:$ktorVersion")
    implementation("io.ktor:ktor-client-cio:$ktorVersion")
    implementation("io.ktor:ktor-client-content-negotiation:$ktorVersion")
    implementation("org.slf4j:slf4j-api:2.0.16")
    runtimeOnly("org.slf4j:slf4j-simple:2.0.16")

    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testImplementation(kotlin("test"))
    testImplementation("io.ktor:ktor-server-test-host:$ktorVersion")
    testImplementation("io.ktor:ktor-client-mock:$ktorVersion")
    // The vendored oracle.es: compiled by the deploy tooling at deploy time
    // (phase-1-deployment.md §1.2) and once in PosterSpec for prover-verifying
    // poster-built transactions (phase-1-monero-oracle.md §7.2.1).
    implementation(project(":contracts"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass.set("p2pgate.monero.verifier.MainKt")
}

// phase-1-deployment.md §1: the deploy CLI (key ceremony, oracle mint,
// deployment descriptor). standardInput is wired so the passphrase prompt
// works when ORACLE_KEYSTORE_PASS / OPERATOR_KEYSTORE_PASS are unset.
tasks.register<JavaExec>("deploy") {
    group = "application"
    description = "Phase-1 deploy tooling (key ceremony, oracle mint, descriptor)"
    mainClass.set("p2pgate.monero.verifier.DeployKt")
    classpath = sourceSets["main"].runtimeClasspath
    standardInput = System.`in`
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "failed")
    }
}


tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports {
        xml.required.set(true)
        html.required.set(true)
    }
}
