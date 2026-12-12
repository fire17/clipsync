pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "clipsync"
// The module is deliberately NOT named "app": LiveMind's apk-autoship ships any
// ~/Creations/*/app/build/outputs/apk/release/*.apk to the phone automatically. This lab
// lives at ~/Creations/clipsync-lab/app, so an ":app" module would match that glob.
include(":clipsync")
