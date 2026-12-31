import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

// Velocity plugin for the proxy. Not part of the server distribution.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.shadow)
}

dependencies {
    compileOnly(libs.velocity.api)
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}

tasks.named<ShadowJar>("shadowJar") {
    archiveBaseName.set("aechronis-queue")
    archiveClassifier.set("")
}

tasks.named<Jar>("jar") {
    archiveClassifier.set("plain")
}

tasks.named("assemble") {
    dependsOn("shadowJar")
}
