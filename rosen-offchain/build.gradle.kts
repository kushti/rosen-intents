plugins {
    kotlin("jvm") version "2.2.21"
    kotlin("plugin.serialization") version "2.2.21"
    application
    jacoco
    `java-test-fixtures`
}

group = "org.p2pgate"
version = "0.1.0"

kotlin {
    jvmToolchain(17)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

val ktorVersion = "3.0.3"

dependencies {
    implementation(project(":oracle-monero"))
    implementation("org.ergoplatform:ergo-appkit_2.13:6.0.1")
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    testFixturesImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("io.ktor:ktor-server-core:$ktorVersion")
    testFixturesImplementation("io.ktor:ktor-server-netty:$ktorVersion")
    implementation("io.ktor:ktor-server-content-negotiation:$ktorVersion")
    implementation("io.ktor:ktor-server-status-pages:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-json:$ktorVersion")
    implementation("io.ktor:ktor-client-core:$ktorVersion")
    implementation("io.ktor:ktor-client-cio:$ktorVersion")
    implementation("io.ktor:ktor-client-content-negotiation:$ktorVersion")
    implementation("io.ktor:ktor-client-websockets:$ktorVersion")
    testFixturesImplementation("io.ktor:ktor-server-websockets:$ktorVersion")
    implementation("org.postgresql:postgresql:42.7.4")

    implementation(project(":contracts"))
    testImplementation(project(":monero-verifier"))
    testImplementation(project(":rosen-trace"))
    testImplementation("org.scorexfoundation:sigma-state_2.13:6.0.6:tests")
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testImplementation(kotlin("test"))
    testImplementation("io.ktor:ktor-server-test-host:$ktorVersion")
    testImplementation("io.ktor:ktor-server-netty:$ktorVersion")
    testImplementation("io.ktor:ktor-server-websockets:$ktorVersion")
    testImplementation("io.ktor:ktor-client-mock:$ktorVersion")
    testImplementation("io.zonky.test:embedded-postgres:2.0.7")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass.set("p2pgate.rosen.offchain.RosenDeployKt")
}

tasks.test {
    useJUnitPlatform()
    System.getProperty("p2pgate.debug")?.let { systemProperty("p2pgate.debug", it) }
    testLogging {
        events("passed", "failed")
        showExceptions = true
    }
}


tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports {
        xml.required.set(true)
        html.required.set(true)
    }
}
