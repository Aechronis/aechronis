pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        maven("https://repo.viaversion.com/")
        maven("https://jitpack.io")
        maven("https://repo.lucko.me/")
        maven("https://maven.enginehub.org/repo/")
        maven("https://repo.papermc.io/repository/maven-public/") {
            content { includeGroup("com.velocitypowered") }
        }
        maven("https://maven.pkg.github.com/Error11O/MinecraftPlugin") {
            credentials {
                username =
                    providers.gradleProperty("gpr.user")
                        .orElse(providers.environmentVariable("GITHUB_ACTOR"))
                        .orNull
                password =
                    providers.gradleProperty("gpr.token")
                        .orElse(providers.environmentVariable("GITHUB_TOKEN"))
                        .orNull
            }
        }
    }
}

rootProject.name = "aechronis"

include(
    ":server",
    ":queue",
    ":modules:luckperms",
    ":modules:spark",
    ":modules:grimac",
    ":modules:viaversion",
    ":modules:utils",
    ":modules:combat",
    ":modules:koth",
    ":modules:elevators",
    ":modules:treefeller",
    ":modules:bundles",
    ":modules:warps",
    ":modules:crates",
    ":modules:killshop",
    ":modules:music",
    ":modules:hats",
    ":modules:settings",
    ":modules:nodes",
    ":modules:punishments",
    ":modules:discord",
    ":modules:vanilla",
    ":modules:chat",
    ":modules:staff",
    ":modules:portable",
    ":modules:whitelist",
    ":modules:horses",
    ":modules:server-links",
    ":modules:xaero",
    ":modules:regenerating-ores",
    ":modules:recipes",
    ":modules:worldedit",
    ":modules:logger",
    ":modules:economy",
    ":modules:tebex",
    ":modules:votifier",
    ":modules:stats",
    ":modules:tablist",
    ":modules:guard",
    ":modules:duels",
    ":modules:printer",
    ":modules:imagemaps",
    ":modules:iterations:a-new-millenium",
    ":modules:iterations:victorian-era",
    ":modules:iterations:blood-and-iron",
)
