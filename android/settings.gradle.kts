pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        google()
        mavenCentral()
        exclusiveContent {
            forRepository { maven("https://jitpack.io") }
            filter { includeGroup("com.termux") }
        }
    }
}
rootProject.name = "Tata"
include(":app", ":ui", ":device", ":droidplug", ":terminal", ":terminal-runtime", ":band")
listOf("terminal-emulator", "terminal-view", "termux-shared").forEach {
    include(":$it")
    project(":$it").projectDir = file("upstream/termux-app/$it")
}
