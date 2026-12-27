plugins {
    kotlin("multiplatform") version "2.3.0"
    id("com.vanniktech.maven.publish")
    id("signing")
}

repositories {
    google()
    mavenCentral()
}

val kotlinx_coroutines_version: String by project
val versionEngines: String by project

kotlin {
    jvmToolchain(17)
    
    // watchOS targets
    watchosArm32 { bluefalconL2capInterop() }
    watchosArm64 { bluefalconL2capInterop() }
    watchosDeviceArm64 { bluefalconL2capInterop() }
    watchosSimulatorArm64 { bluefalconL2capInterop() }
    watchosX64 { bluefalconL2capInterop() }
    
    sourceSets {
        val watchosMain by creating {
            kotlin.srcDir("../apple-shared/src/appleMain/kotlin")
            dependencies {
                implementation(project(":core"))
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:$kotlinx_coroutines_version")
            }
        }

        val watchosTest by creating {
            dependsOn(commonTest.get())
            kotlin.srcDir("../apple-shared/src/appleTest/kotlin")
            dependencies {
                implementation(kotlin("test"))
                implementation(
                    "org.jetbrains.kotlinx:kotlinx-coroutines-test:$kotlinx_coroutines_version"
                )
            }
        }
        
        val watchosArm32Main by getting {
            dependsOn(watchosMain)
        }

        val watchosArm32Test by getting {
            dependsOn(watchosTest)
        }

        val watchosArm64Main by getting {
            dependsOn(watchosMain)
        }

        val watchosArm64Test by getting {
            dependsOn(watchosTest)
        }

        val watchosDeviceArm64Main by getting {
            dependsOn(watchosMain)
        }

        val watchosDeviceArm64Test by getting {
            dependsOn(watchosTest)
        }

        val watchosSimulatorArm64Main by getting {
            dependsOn(watchosMain)
        }

        val watchosSimulatorArm64Test by getting {
            dependsOn(watchosTest)
        }

        val watchosX64Main by getting {
            dependsOn(watchosMain)
        }

        val watchosX64Test by getting {
            dependsOn(watchosTest)
        }
    }
}

/**
 * Objective-C helper that owns CBL2CAPChannel objects outside Kotlin (#334). The `.m` file is
 * compiled per target into a static library, which cinterop embeds in the klib.
 */
fun org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget.bluefalconL2capInterop() {
    val (sdk, arch, minVersion) = when (konanTarget) {
        org.jetbrains.kotlin.konan.target.KonanTarget.WATCHOS_ARM32 -> Triple("watchos", "armv7k", "-mwatchos-version-min=7.0")
        org.jetbrains.kotlin.konan.target.KonanTarget.WATCHOS_ARM64 -> Triple("watchos", "arm64_32", "-mwatchos-version-min=7.0")
        org.jetbrains.kotlin.konan.target.KonanTarget.WATCHOS_DEVICE_ARM64 -> Triple("watchos", "arm64", "-mwatchos-version-min=9.0")
        org.jetbrains.kotlin.konan.target.KonanTarget.WATCHOS_SIMULATOR_ARM64 -> Triple("watchsimulator", "arm64", "-mwatchos-simulator-version-min=7.0")
        org.jetbrains.kotlin.konan.target.KonanTarget.WATCHOS_X64 -> Triple("watchsimulator", "x86_64", "-mwatchos-simulator-version-min=7.0")
        else -> error("bfl2cap: unsupported target $konanTarget")
    }
    val source = project.file("../apple-shared/src/nativeInterop/objc")
    val outDir = project.layout.buildDirectory.dir("bfl2cap/$name").get().asFile
    val compile = project.tasks.register("compileBfl2cap" + name.replaceFirstChar { it.uppercase() }, Exec::class.java) {
        inputs.dir(source)
        outputs.dir(outDir)
        doFirst { outDir.mkdirs() }
        commandLine(
            "sh", "-c",
            "xcrun --sdk $sdk clang -c -fobjc-arc -fmodules -Os -arch $arch $minVersion " +
                "-I'$source' '$source/bfl2cap.m' -o '$outDir/bfl2cap.o' && " +
                "xcrun libtool -static -o '$outDir/libbfl2cap.a' '$outDir/bfl2cap.o'",
        )
    }
    compilations.getByName("main").cinterops.create("bfl2cap") {
        definitionFile.set(project.file("../apple-shared/src/nativeInterop/cinterop/bfl2cap.def"))
        packageName("dev.bluefalcon.engine.apple.objc")
        includeDirs(source)
        extraOpts("-libraryPath", outDir.absolutePath)
        project.tasks.named(interopProcessingTaskName).configure { dependsOn(compile) }
    }
}

kotlin.sourceSets.all {
    languageSettings.optIn("kotlin.uuid.ExperimentalUuidApi")
    languageSettings.optIn("kotlinx.cinterop.ExperimentalForeignApi")
    // NSUInteger is 32-bit on watchosArm32 and watchosArm64.
    languageSettings.optIn("kotlinx.cinterop.UnsafeNumber")
}

// Publishing configuration
group = "dev.bluefalcon"
version = versionEngines

mavenPublishing {
    publishToMavenCentral(automaticRelease = true)
    signAllPublications()

    coordinates(
        groupId = "dev.bluefalcon",
        artifactId = "blue-falcon-engine-watchos",
        version = versionEngines
    )
    
    pom {
        name.set("Blue Falcon watchOS Engine")
        description.set("watchOS BLE engine for Blue Falcon")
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

// Signing configuration
signing {
    // Only sign when publishing to Maven Central, not for local builds
    setRequired {
        gradle.taskGraph.allTasks.any { 
            it.name.contains("publishTo") && it.name.contains("MavenCentral") 
        }
    }
}
