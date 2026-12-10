pluginManagement {
    repositories {
        if (System.getenv("CI") == "true") {
            exclusiveContent {
                forRepository {
                    maven {
                        name = "GoogleMavenCentralKotlinMirror"
                        url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
                    }
                }
                filter {
                    includeGroup("org.jetbrains.kotlin")
                    includeGroup("org.jetbrains.kotlinx")
                }
            }
        }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        if (System.getenv("CI") == "true") {
            maven {
                name = "GoogleMavenCentralDependenciesMirror"
                url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
            }
        }
        google()
        mavenCentral()
        maven {
            url = uri("https://plugins.gradle.org/m2/")
        }
        maven(url = "https://jitpack.io")
    }
    versionCatalogs {
        create("libs") {
            from(files("../gradle/libs.versions.toml"))
        }
    }
}
