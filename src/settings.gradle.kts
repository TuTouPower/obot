pluginManagement {
    val isCiBuild = System.getenv("CI") == "true"
    repositories {
        if (isCiBuild) {
            google()
            mavenCentral()
            gradlePluginPortal()
        }
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
        if (!isCiBuild) {
            google()
            mavenCentral()
            gradlePluginPortal()
        }
    }
}

dependencyResolutionManagement {
    val isCiBuild = System.getenv("CI") == "true"
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        if (isCiBuild) {
            google()
            mavenCentral()
        }
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        if (!isCiBuild) {
            google()
            mavenCentral()
        }
    }
}

rootProject.name = "obot"
include(":app")
if (file("testapp").isDirectory) {
    include(":testapp")
}
