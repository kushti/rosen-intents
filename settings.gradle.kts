pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

rootProject.name = "intents"
include("oracle-monero")
include("contracts")
include("monero-verifier")
include("rosen-offchain")
include("rosen-trace")
include("rosen-operator")
include("rosen-service")
include("rosen-evidence")
include("rosen-connector-monero")
include("rosen-connector-bitcoin")
include("rosen-connector-ergo")
include("rosen-connector-tron")
include("rosen-connector-ethereum")
include("rosen-connector-firo")
include("rosen-connector-parano1d")
