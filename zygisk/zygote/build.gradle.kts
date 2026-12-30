import com.v7878.zygisk.gradle.ZygoteLoader
import org.gradle.process.ExecOperations
import javax.inject.Inject

plugins {
    alias(libs.plugins.agp.app)
    alias(libs.plugins.kotlin)
    alias(libs.plugins.zygoteloader)
}

val appPackageName: String by rootProject.extra
val moduleId: String by rootProject.extra
val moduleVersionName: String by rootProject.extra
val moduleVersionCode: Int by rootProject.extra

android {
    namespace = "$appPackageName.zygote"
    compileSdk = 36
    ndkVersion = (findProperty("duckusbNdk") as String?) ?: "29.0.14206865"

    defaultConfig {
        applicationId = namespace
        minSdk = 29
        targetSdk = 36
        versionCode = moduleVersionCode
        versionName = moduleVersionName

        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

zygisk {
    packages(ZygoteLoader.PACKAGE_SYSTEM_SERVER)

    id = moduleId
    name = "DuckUSB (Zygisk)"
    author = "XxxY"
    description = "Hides USB debugging, wireless debugging and Developer Options from chosen apps, and suppresses the USB debugging notification."
    entrypoint = "$appPackageName.zygote.ZygoteEntry"
    updateJson = "https://raw.githubusercontent.com/Bouteillepleine/DuckUSB/master/zygisk/update.json"
    archiveName = "DuckUSB-Zygisk-$moduleVersionName"
    attachNativeLibs = true
    isAddVariantToArchiveName = true
}

// The @jdwp-control holder started by post-fs-data.sh. Built from source with the NDK's own
// clang, then shipped as an asset, which ZygoteLoader places at the module root.
abstract class JdwpHoldTask : DefaultTask() {
    @get:InputFile
    abstract val source: RegularFileProperty

    @get:Input
    abstract val ndkPath: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Inject
    abstract val execOps: ExecOperations

    @TaskAction
    fun build() {
        val os = System.getProperty("os.name").lowercase()
        val host = when {
            os.contains("windows") -> "windows-x86_64"
            os.contains("mac") -> "darwin-x86_64"
            else -> "linux-x86_64"
        }
        val exe = if (host.startsWith("windows")) ".exe" else ""
        val clang = File(ndkPath.get(), "toolchains/llvm/prebuilt/$host/bin/clang$exe")
        val targets = mapOf(
            "arm64-v8a" to "aarch64-linux-android29",
            "armeabi-v7a" to "armv7a-linux-androideabi29",
        )
        for ((abi, triple) in targets) {
            val out = outputDir.file("bin/$abi/duckusb-jdwp").get().asFile
            out.parentFile.mkdirs()
            execOps.exec {
                commandLine(
                    clang.absolutePath, "--target=$triple", "-O2", "-Wall", "-Werror", "-s",
                    "-o", out.absolutePath, source.get().asFile.absolutePath,
                )
            }
        }
    }
}

abstract class BundleManagerTask : DefaultTask() {
    @get:InputFile
    abstract val managerApk: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        out.mkdirs()
        managerApk.get().asFile.copyTo(File(out, "manager.apk"), overwrite = true)
    }
}

val jdwpHold = tasks.register<JdwpHoldTask>("buildJdwpHold") {
    source.set(layout.projectDirectory.file("src/main/native/jdwp_hold.c"))
    ndkPath.set(provider { android.ndkDirectory.absolutePath })
    outputDir.set(layout.buildDirectory.dir("generated/jdwphold"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(jdwpHold, JdwpHoldTask::outputDir)
        val cap = variant.name.replaceFirstChar { it.uppercase() }
        val signed = findProperty("duckusbManagerApk") as String?
        val managerDir = rootProject.layout.projectDirectory.dir("zygisk/app/build/outputs/apk/${variant.name}")
        val bundle = tasks.register<BundleManagerTask>("bundle${cap}Manager") {
            if (signed != null) {
                managerApk.set(rootProject.layout.projectDirectory.file(signed))
            } else {
                dependsOn(":zygisk:app:assemble$cap")
                managerApk.fileProvider(project.provider {
                    val dir = managerDir.asFile
                    File(dir, "app-${variant.name}.apk").takeIf { it.exists() }
                        ?: File(dir, "app-${variant.name}-unsigned.apk")
                })
            }
            outputDir.set(layout.buildDirectory.dir("generated/manager/${variant.name}"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(bundle, BundleManagerTask::outputDir)
    }
}

dependencies {
    implementation(projects.common)
    implementation(libs.androidx.annotation.jvm)
    implementation(libs.r8.annotations)
}
