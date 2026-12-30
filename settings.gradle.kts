pluginManagement {
    includeBuild("build-logic")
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
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "kio"
include(":kio-async:async-core")
include(":kio-async:poller-poll")
include(":kio-async:poller-kqueue")
include(":kio-async:poller-jvm-select")
include(":kio-async:poller-linux-epoll")
include(":kio-async:poller-linux-uring")
include(":kio-async:async-io")
include(":kio-postgres:postgres-connection")
include(":kio-postgres:postgres-protocol")
include(":kio-postgres:postgres-types")
include(":kio-postgres:postgres-migration")
include(":kio-compression")
include(":kio-logger")
include(":kio-http:http-protocol")
include(":kio-http:http-server")
include(":kio-http:http-client")
include(":kio-tls")
include(":kio-integration-test")
