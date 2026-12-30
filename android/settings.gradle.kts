pluginManagement {
    repositories {
        google()
        maven { url = uri("https://cache-redirector.jetbrains.com/maven-central") }
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven { url = uri("https://cache-redirector.jetbrains.com/maven-central") }
        mavenCentral()
    }
}

rootProject.name = "Medha"
include(":shared", ":wear", ":mobile")
