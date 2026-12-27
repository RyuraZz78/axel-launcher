pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // NewPipeExtractor (pencarian & stream YouTube Music) dirilis lewat JitPack.
        maven("https://jitpack.io")
    }
}
rootProject.name = "AxelLauncher"
include(":app")
