import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Pure-Kotlin half of PiNet: the SSH transport and everything that talks to
// the Pi's NetworkManager. No Android dependencies, so it is unit-tested on
// the JVM.
plugins {
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    // SSH client; the maintained fork of JSch. Runs on Android without BouncyCastle.
    implementation("com.github.mwiede:jsch:2.28.9")

    // In-process SSH server for the transport tests.
    testImplementation("org.apache.sshd:sshd-core:2.20.1")
    testRuntimeOnly("org.slf4j:slf4j-nop:1.7.36")
    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.11.3")
}

tasks.test {
    useJUnitPlatform()
}
