plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    compileOnly(libs.kotlinx.serialization.json)
    compileOnly(project(":modules:settings"))
    compileOnly(project(":modules:utils"))
    compileOnly(libs.luckperms.api)
}
