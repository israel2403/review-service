rootProject.name = "review-service"

pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

// Local development against an unreleased nahuatl-shared:
//   ./gradlew test -Pnahuatl.shared.local=../../../libs/nahuatl-shared
// CI builds the shared library the same way, from a pinned commit (ci/nahuatl-shared.ref).
providers.gradleProperty("nahuatl.shared.local").orNull?.let { path ->
    includeBuild(path) {
        // The shared build's root project and its library module carry the same coordinates.
        dependencySubstitution {
            substitute(module("mx.edu.orizaba.nahuatlcorpus:nahuatl-shared")).using(project(":nahuatl-shared"))
        }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        // Until GitHub Packages is set up, consumers use `publishToMavenLocal` builds of nahuatl-shared.
        mavenLocal { content { includeGroup("mx.edu.orizaba.nahuatlcorpus") } }
        maven {
            name = "nahuatlShared"
            url = uri("https://maven.pkg.github.com/israel2403/nahuatl-shared")
            credentials {
                username = providers.gradleProperty("gpr.user").orElse(providers.environmentVariable("GPR_USER")).orNull
                password = providers.gradleProperty("gpr.key").orElse(providers.environmentVariable("GPR_KEY")).orNull
            }
            content { includeGroup("mx.edu.orizaba.nahuatlcorpus") }
        }
    }
}
