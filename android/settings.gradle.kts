// Definición de repositorios y módulos independientes de la aplicación VeloceRec.
pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "VeloceRec"

include(":app")
include(":core:model")
include(":core:rustbridge")
include(":core:data")
include(":core:ui")
include(":feature:studio")
include(":feature:library")
include(":feature:settings")
