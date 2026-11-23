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
        // MediaPipe tasks-core with the usage-stats factory removed (see third_party/README.md).
        maven {
            url = uri("third_party/maven")
            content { includeGroup("app.grabdrop.thirdparty") }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "GrabDrop"
include(":core", ":cli", ":app")
// A test tool only (tools/vpn_check.py), never packaged into dist/.
include(":vpntest")
