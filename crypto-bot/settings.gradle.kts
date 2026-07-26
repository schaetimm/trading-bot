plugins {
    // Lets Gradle auto-download a matching JDK toolchain if none is installed,
    // so the build works on any machine without pointing at a JDK path by hand.
    id("org.gradle.toolchains.foojay-resolver-convention") version "0.9.0"
}

rootProject.name = "crypto-bot"
