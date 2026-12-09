import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

plugins {
    kotlin("multiplatform")
}

val projectLibs = extensions.getByType<VersionCatalogsExtension>().named("libs")

val javaToolchain = projectLibs.getJavaVersion("java-toolchain")
val javaTarget = projectLibs.getVersion("java-target")

kotlin {
    jvm {
        compilerOptions {
            jvmTarget = JvmTarget.fromTarget(javaTarget)
        }
    }

    jvmToolchain(javaToolchain.asInt())

    js {
        nodejs()
    }

    wasmJs {
        nodejs()
    }

    // https://youtrack.jetbrains.com/issue/KTOR-7290/Support-wasmWasi-target
    if (!project.isDependOnKtor()) {
        @OptIn(ExperimentalWasmDsl::class)
        @Suppress("DEPRECATION")
        wasmWasi {
            nodejs()
        }
    }

    // According to https://kotlinlang.org/docs/native-target-support.html
    // Tier 1
    macosArm64()
    iosSimulatorArm64()
    iosX64()

    // Tier 2
    linuxX64()
    linuxArm64()
    watchosSimulatorArm64()
    watchosArm64()
    tvosSimulatorArm64()
    tvosArm64()
    iosArm64()

    // Tier 3
    mingwX64()
    watchosDeviceArm64()

    addDeprecatedAndroidNativeTargets()
}

// Deprecated since Kotlin 2.5.0, see
// https://kotlinlang.org/docs/native-target-support.html
@Suppress("DEPRECATION")
fun KotlinMultiplatformExtension.addDeprecatedAndroidNativeTargets() {
    androidNativeArm32()
    androidNativeArm64()
    androidNativeX86()
    androidNativeX64()
}

fun Project.isDependOnKtor(): Boolean = this.name == "ktobs-ktor" || isTests()

fun Project.isTests(): Boolean = this.name == "tests"

fun VersionCatalog.getVersion(name: String) =
    projectLibs.findVersion(name).get().requiredVersion

fun VersionCatalog.getJavaVersion(name: String) =
    JavaLanguageVersion.of(getVersion(name))
