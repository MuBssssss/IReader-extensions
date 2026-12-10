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
        gradlePluginPortal()
    }
}
