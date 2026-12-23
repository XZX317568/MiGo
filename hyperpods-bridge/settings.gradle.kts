pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Classic Xposed API
        maven(url = "https://api.xposed.info/")
        // Modern libxposed
        maven(url = "https://jitpack.io")
    }
}

rootProject.name = "hyperpods-bridge"
include(":app")
