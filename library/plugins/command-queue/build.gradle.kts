plugins {
    kotlin("multiplatform") version "2.3.0"
    id("com.android.library")
    id("com.vanniktech.maven.publish")
    id("signing")
}

repositories {
    google()
    mavenCentral()
}

val kotlinx_coroutines_version: String by project
val versionPlugins: String by project

android {
    compileSdk = 33
    namespace = "dev.bluefalcon.plugins.commandqueue"
    defaultConfig {
        minSdk = 24
        targetSdk = 33
    }
}

kotlin {
    jvmToolchain(17)

    androidTarget {
        publishAllLibraryVariants()
    }
    jvm()
    js {
        browser()
        nodejs()
    }
    iosArm64()
    iosSimulatorArm64()
    iosX64()
    macosArm64()
    macosX64()
    watchosArm32()
    watchosArm64()
    watchosDeviceArm64()
    watchosSimulatorArm64()
    watchosX64()

    applyDefaultHierarchyTemplate()

    sourceSets {
        val commonMain by getting {
            dependencies {
                api(project(":core"))
                implementation(
                    "org.jetbrains.kotlinx:kotlinx-coroutines-core:$kotlinx_coroutines_version",
                )
            }
        }
        val commonTest by getting {
            dependencies {
                implementation(kotlin("test"))
                implementation(
                    "org.jetbrains.kotlinx:kotlinx-coroutines-test:$kotlinx_coroutines_version",
                )
            }
        }
    }
}

kotlin.sourceSets.all {
    languageSettings.optIn("kotlin.uuid.ExperimentalUuidApi")
}

group = "dev.bluefalcon"
version = versionPlugins

mavenPublishing {
    publishToMavenCentral(automaticRelease = true)
    signAllPublications()

    coordinates(
        groupId = "dev.bluefalcon",
        artifactId = "blue-falcon-plugin-command-queue",
        version = versionPlugins,
    )

    pom {
        name.set("Blue Falcon Command Queue Plugin")
        description.set("Bounded observable GATT command queue for Blue Falcon central clients")
        url.set("https://github.com/Reedyuk/blue-falcon")

        licenses {
            license {
                name.set("The Apache License, Version 2.0")
                url.set("http://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }
        developers {
            developer {
                id.set("Reedyuk")
                name.set("Andrew Reed")
                email.set("andrewreed.uk@gmail.com")
            }
        }
        scm {
            url.set("https://github.com/Reedyuk/blue-falcon")
            connection.set("scm:git:git://github.com/Reedyuk/blue-falcon.git")
            developerConnection.set("scm:git:ssh://git@github.com/Reedyuk/blue-falcon.git")
        }
    }
}

signing {
    setRequired {
        gradle.taskGraph.allTasks.any {
            it.name.contains("publishTo") && it.name.contains("MavenCentral")
        }
    }
}
