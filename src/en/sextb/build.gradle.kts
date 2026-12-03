import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

android {
    sourceSets {
        named("test") {
            java.directories.add("test/kotlin")
            kotlin.directories.add("test/kotlin")
        }
    }
}

tasks.matching { it.name.matches(Regex("ksp.*UnitTestKotlin")) }
    .configureEach { enabled = false }

yuzono {
    name = "SEXTB"
    versionCode = 40
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://sextb.net"
    }

    deeplink {
        path("/..*")
    }
}

dependencies {
    implementation(project(":lib:doodextractor"))
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:streamtapeextractor"))
    implementation(project(":lib:streamwishextractor"))
    implementation(project(":lib:unpacker"))

    testImplementation(libs.bundles.common)
    testImplementation(project(":extensions-lib"))
    testImplementation(libs.junit)
}
