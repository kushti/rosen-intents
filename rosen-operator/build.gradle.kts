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
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

val ktorVersion = "3.0.3"

dependencies {
    implementation(project(":rosen-offchain"))
    implementation(project(":monero-verifier"))
    implementation(project(":rosen-trace"))
    implementation(project(":rosen-evidence"))
    implementation(project(":rosen-connector-monero"))
    implementation(project(":rosen-connector-bitcoin"))
    implementation(project(":rosen-connector-ergo"))
    implementation(project(":rosen-connector-tron"))
    implementation(project(":rosen-connector-ethereum"))
    implementation(project(":contracts"))
    implementation(project(":oracle-monero"))
    implementation("org.ergoplatform:ergo-appkit_2.13:6.0.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("io.ktor:ktor-server-core:$ktorVersion")
    implementation("io.ktor:ktor-server-netty:$ktorVersion")
    implementation("io.ktor:ktor-server-content-negotiation:$ktorVersion")
    implementation("io.ktor:ktor-server-status-pages:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-json:$ktorVersion")
    implementation("io.ktor:ktor-server-metrics-micrometer:$ktorVersion")
    implementation("io.ktor:ktor-client-core:$ktorVersion")
    implementation("io.ktor:ktor-client-cio:$ktorVersion")
    implementation("io.ktor:ktor-client-content-negotiation:$ktorVersion")
    implementation("io.micrometer:micrometer-registry-prometheus:1.13.6")
    implementation("org.postgresql:postgresql:42.7.4")
    implementation("org.slf4j:slf4j-api:2.0.16")
    runtimeOnly("org.slf4j:slf4j-simple:2.0.16")

    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testImplementation(kotlin("test"))
    testImplementation("io.ktor:ktor-server-test-host:$ktorVersion")
    testImplementation("io.ktor:ktor-client-mock:$ktorVersion")
    testImplementation("io.zonky.test:embedded-postgres:2.0.7")
    testImplementation("org.scorexfoundation:sigma-state_2.13:6.0.6:tests")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass.set("p2pgate.rosen.operator.MainKt")
}

tasks.register<JavaExec>("admissionDeploy") {
    group = "application"
    description = "Build and sign one Rosen operator admission"
    mainClass.set("p2pgate.rosen.operator.RosenAdmissionDeployKt")
    classpath = sourceSets["main"].runtimeClasspath
}

tasks.register<JavaExec>("topUpDeploy") {
    group = "application"
    description = "Build and sign one Rosen pool top-up"
    mainClass.set("p2pgate.rosen.operator.RosenTopUpDeployKt")
    classpath = sourceSets["main"].runtimeClasspath
}

tasks.register<JavaExec>("realMoneroCheck") {
    group = "application"
    description = "Verify a real Monero testnet payment proof through the Rosen pipeline"
    mainClass.set("p2pgate.rosen.operator.RosenRealMoneroCheckKt")
    classpath = sourceSets["main"].runtimeClasspath
}

tasks.register<JavaExec>("realMoneroNegativeCheck") {
    group = "application"
    description = "Reject mutations of a real Monero testnet payment proof"
    mainClass.set("p2pgate.rosen.operator.RosenRealMoneroNegativeCheckKt")
    classpath = sourceSets["main"].runtimeClasspath
}

tasks.register<JavaExec>("realDealDeploy") {
    group = "application"
    description = "Run a staged real XMR to testUSD Rosen deal"
    mainClass.set("p2pgate.rosen.operator.RosenRealDealDeployKt")
    classpath = sourceSets["main"].runtimeClasspath
}

tasks.register<JavaExec>("reverseNonpaymentDeploy") {
    group = "application"
    description = "Run a staged testUSD to testXMR non-payment refund"
    mainClass.set("p2pgate.rosen.operator.RosenReverseNonpaymentDeployKt")
    classpath = sourceSets["main"].runtimeClasspath
}

tasks.register<JavaExec>("ethereumUsdtNonpaymentDeploy") {
    group = "application"
    description = "Run a five-block Ethereum USDT user non-payment refund canary"
    mainClass.set("p2pgate.rosen.operator.RosenEthereumUsdtNonpaymentDeployKt")
    classpath = sourceSets["main"].runtimeClasspath
}

tasks.register<JavaExec>("basisDeploy") {
    group = "application"
    description = "Build and sign one staged Rosen direct/dispute transaction"
    mainClass.set("p2pgate.rosen.operator.RosenBasisDeployKt")
    classpath = sourceSets["main"].runtimeClasspath
}

tasks.register<JavaExec>("vaultLiveDeploy") {
    group = "application"
    description = "Generate Rosen mainnet vault genesis request"
    mainClass.set("p2pgate.rosen.operator.RosenVaultLiveDeployKt")
    classpath = sourceSets["main"].runtimeClasspath
}

tasks.register<JavaExec>("liveDeploy") {
    group = "application"
    description = "Generate Rosen mainnet pool deployment requests"
    mainClass.set("p2pgate.rosen.operator.RosenLiveDeployKt")
    classpath = sourceSets["main"].runtimeClasspath
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "failed")
        showExceptions = true
    }
}

tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports { xml.required.set(true) }
}
