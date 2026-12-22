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
                    // kotlin-dsl's plugin classpath otherwise resolves these via the Portal
                    // redirect to Maven Central, which returned HTTP 429 on CI.
                    includeModule("org.jetbrains", "annotations")
                    includeGroup("com.google.code.gson") // includes the gson-parent POM
                    includeModule("org.jetbrains.intellij.deps", "trove4j")
                }
            }
        }
        gradlePluginPortal()
    }
}
