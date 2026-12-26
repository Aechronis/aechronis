plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    compileOnly(libs.kotlinx.serialization.json)
    compileOnly(libs.blocksandstuff.blocks)
    compileOnly(project(":modules:combat"))
    compileOnly(project(":modules:economy"))
    compileOnly(project(":modules:regenerating-ores"))
    compileOnly(project(":modules:settings"))
    compileOnly(project(":modules:stats"))
    compileOnly(project(":modules:utils"))
    compileOnly(project(":modules:vanilla"))
    compileOnly(project(":modules:worldedit"))
    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.serialization.json)
    testImplementation(libs.minestom)
}

tasks.test {
    useJUnitPlatform()
}
