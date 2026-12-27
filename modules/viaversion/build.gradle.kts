plugins {
    `java-library`
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    compileOnly(libs.grim) { isTransitive = false }
    add("moduleImplementation", libs.viaversion)
    add("moduleImplementation", libs.viabackwards)
    compileOnly(platform(libs.netty.bom))
    compileOnly(libs.netty.handler)
    add("moduleImplementation", libs.guava)
    compileOnly(libs.slf4j.api)
}

dependencies {
    testImplementation(kotlin("test"))
    testImplementation(libs.minestom)
    testImplementation(platform(libs.netty.bom))
    testImplementation(libs.netty.handler)
}

tasks.test {
    useJUnitPlatform()
}
