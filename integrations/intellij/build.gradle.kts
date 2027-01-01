import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.5.0"
    kotlin("plugin.serialization") version "2.5.0"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "io.github.hchasezhang"
version = "0.2.0"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        intellijIdeaCommunity("2024.2")
        testFramework(TestFrameworkType.Platform)
    }
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")

    testImplementation("org.junit.jupiter:junit-jupiter:5.14.5")
    testImplementation("junit:junit:4.13.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testRuntimeOnly("org.junit.vintage:junit-vintage-engine:5.14.5")
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
    }
}

tasks.processResources {
    from(file("../../assets/icons/plugin-icon.svg")) {
        into("META-INF")
        rename { "pluginIcon.svg" }
    }
    from(file("../../assets/icons")) {
        include("check.svg", "question.svg")
        into("icons")
    }
}

tasks.test {
    useJUnitPlatform()
}

intellijPlatform {
    // Pure Kotlin sources have no GUI forms or field annotations that require bytecode instrumentation.
    instrumentCode = false
}
