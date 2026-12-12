plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    compileOnly(project(":modules:utils"))
    compileOnly(project(":modules:punishments"))
    compileOnly(project(":modules:vanilla"))
    compileOnly(project(":modules:worldedit"))

    compileOnly(libs.luckperms.api)
    compileOnly(libs.sqlite.jdbc)
}
