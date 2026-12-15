plugins {
    kotlin("jvm") version "2.2.21"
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

dependencies {
    implementation("org.ergoplatform:ergo-appkit_2.13:6.0.1")
    implementation("org.scorexfoundation:sigma-state_2.13:6.0.6")
    // The sigma test interpreters (sigmastate.helpers.*) live in the tests
    // classifier; SigmaBridge/TestTypes sit in main here (not in test as in
    // p2pgate) so :monero-verifier's tests can prover-verify poster-built
    // transactions through a plain project dependency.
    implementation("org.scorexfoundation:sigma-state_2.13:6.0.6:tests")

    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testImplementation(kotlin("test"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    // opt-in spend-rejection diagnostics: ./gradlew test -Dp2pgate.debug=1
    System.getProperty("p2pgate.debug")?.let { systemProperty("p2pgate.debug", it) }
    testLogging {
        events("passed", "failed")
        showExceptions = true
    }
}

// ErgoScript sources ship on the classpath as resources so ContractCompiler can
// load them by name from both main and test code.
sourceSets {
    main {
        resources {
            srcDir("src/main/ergoscript")
        }
    }
}


tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports {
        xml.required.set(true)
        html.required.set(true)
    }
}
