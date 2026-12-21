pluginManagement {
    repositories {
        google()
        mavenCentral {
            System.getenv("MAVEN_CENTRAL_MIRROR")?.let { setUrl(it) }
        }
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral {
            System.getenv("MAVEN_CENTRAL_MIRROR")?.let { setUrl(it) }
        }
        maven("https://jitpack.io") {
            content {
                includeModule("com.github.MuntashirAkon", "libadb-android")
                includeGroup("com.github.MuntashirAkon.spake2-java")
            }
        }
    }
}
rootProject.name = "ezcall"
include(":app", ":receiver", ":shared")
