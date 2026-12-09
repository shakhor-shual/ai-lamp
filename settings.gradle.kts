pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
        exclusiveContent {
            forRepository { mavenCentral() }
            filter {
                includeGroup("com.chaquo.python")
                includeGroup("com.chaquo.python.runtime")
            }
        }
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        exclusiveContent {
            forRepository { mavenCentral() }
            filter {
                includeGroup("com.chaquo.python")
                includeGroup("com.chaquo.python.runtime")
            }
        }
    }
}
rootProject.name = "AI-Lamp"
include(":app")
