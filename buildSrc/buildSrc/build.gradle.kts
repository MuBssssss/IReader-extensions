plugins {
  `kotlin-dsl`
}

repositories {
  if (System.getenv("CI") == "true") {
    maven {
      name = "GoogleMavenCentralMirror"
      url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
    }
  }
  mavenCentral()
}
