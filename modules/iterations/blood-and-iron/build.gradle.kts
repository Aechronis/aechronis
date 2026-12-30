plugins {
    alias(libs.plugins.kotlin.jvm)
}

base {
    archivesName.set("blood-and-iron")
}

dependencies {
    compileOnly(project(":modules:utils"))
    compileOnly(project(":modules:bundles"))
    compileOnly(project(":modules:combat"))
    compileOnly(project(":modules:horses"))
    compileOnly(project(":modules:killshop"))
    compileOnly(project(":modules:nodes"))
    testImplementation(kotlin("test"))
    testImplementation(libs.minestom)
    testImplementation(project(":modules:utils"))
    testImplementation(project(":modules:combat"))
    testImplementation(project(":modules:horses"))
    testImplementation(project(":modules:nodes"))
}

tasks.test {
    useJUnitPlatform()
}
