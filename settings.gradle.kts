pluginManagement {
    repositories {
        // Mirror first: Gradle disables a repo after a 429, so a later fallback never gets tried.
        maven {
            name = "google-maven-central"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2")
        }
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        // Mirror first: Maven Central rate-limits shared CI runners (HTTP 429).
        maven {
            name = "google-maven-central"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2")
        }
        mavenCentral()
    }
}

rootProject.name = "banking"

include(":accounts-service")
project(":accounts-service").projectDir = file("backend/accounts-service")
include(":api-gateway")
project(":api-gateway").projectDir = file("backend/api-gateway")
include(":payments-service")
project(":payments-service").projectDir = file("backend/payments-service")
include(":transactions-service")
project(":transactions-service").projectDir = file("backend/transactions-service")
