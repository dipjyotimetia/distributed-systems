buildscript {
    repositories {
        // Mirror first, as in settings.gradle.kts: after a 429 Gradle never tries the next repository.
        maven {
            name = "google-maven-central"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2")
        }
        // The mirror lacks some plugin markers, so ask the portal for them before Maven Central.
        gradlePluginPortal()
        mavenCentral()
    }
    dependencies {
        classpath("org.flywaydb:flyway-database-postgresql:12.11.0")
        classpath("org.postgresql:postgresql:42.7.15")
    }
}

plugins {
    id("org.springframework.boot") version "4.2.1" apply false
    id("io.spring.dependency-management") version "1.1.7" apply false
    id("com.google.protobuf") version "0.10.1" apply false
    id("org.openapi.generator") version "7.28.0" apply false
    id("org.flywaydb.flyway") version "12.11.0" apply false
}

subprojects {
    plugins.withType<JavaPlugin> {
        extensions.configure<JavaPluginExtension> {
            toolchain.languageVersion.set(JavaLanguageVersion.of(25))
        }
        tasks.withType<Test>().configureEach {
            useJUnitPlatform()
            System.getProperty("spring.profiles.active")?.let {
                systemProperty("spring.profiles.active", it)
            }
        }
        dependencies.add("testRuntimeOnly", "org.junit.platform:junit-platform-launcher")
    }
}
