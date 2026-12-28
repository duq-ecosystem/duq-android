import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import java.io.ByteArrayOutputStream
import javax.inject.Inject

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

@CacheableTask
abstract class BuildGoBridgeAarTask : DefaultTask() {
    @get:Inject
    abstract val execOperations: ExecOperations

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val goSources: ConfigurableFileCollection

    @get:Internal
    abstract val bridgeDir: DirectoryProperty

    @get:Internal
    abstract val sdkDirectory: DirectoryProperty

    @get:Input
    abstract val androidApi: Property<Int>

    @get:Input
    abstract val javaPkg: Property<String>

    @get:OutputFile
    abstract val outputAar: RegularFileProperty

    @TaskAction
    fun buildAar() {
        val out = outputAar.get().asFile
        out.parentFile.mkdirs()

        val currentPath = System.getenv("PATH").orEmpty()
        val pathEntries = currentPath.split(File.pathSeparator).filter { it.isNotEmpty() }
        val baseBins = (listOf("/usr/local/go/bin", "/usr/local/bin") + pathEntries).distinct()
        val goExe = baseBins.asSequence()
            .map { File(it, "go") }
            .firstOrNull { it.isFile && it.canExecute() }
            ?: error("go binary not found in PATH")

        val gopathProbe = ByteArrayOutputStream()
        execOperations.exec {
            environment("PATH", baseBins.joinToString(File.pathSeparator))
            commandLine(goExe.absolutePath, "env", "GOPATH")
            standardOutput = gopathProbe
            isIgnoreExitValue = true
        }
        val gopath = System.getenv("GOPATH")?.takeIf { it.isNotBlank() }
            ?: gopathProbe.toString(Charsets.UTF_8).trim()
        val fullBins = (listOfNotNull(if (gopath.isNotEmpty()) "$gopath/bin" else null) + baseBins).distinct()
        val fullPath = fullBins.joinToString(File.pathSeparator)
        val gomobileExe = fullBins.asSequence()
            .map { File(it, "gomobile") }
            .firstOrNull { it.isFile && it.canExecute() }
            ?: error("gomobile binary not found in PATH")
        val sdkPath = System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }
            ?: sdkDirectory.get().asFile.absolutePath

        execOperations.exec {
            workingDir(bridgeDir.get().asFile)
            environment("PATH", fullPath)
            environment("ANDROID_HOME", sdkPath)
            environment("CGO_LDFLAGS", "-Wl,-z,max-page-size=16384")
            commandLine(
                gomobileExe.absolutePath,
                "bind",
                "-ldflags=-checklinkname=0",
                "-target=android/arm64,android/amd64",
                "-androidapi=${androidApi.get()}",
                "-javapkg=${javaPkg.get()}",
                "-o",
                out.absolutePath,
                ".",
            )
        }
    }
}

val goBridgeDir = rootProject.file("go-bridge")
val buildGoBridgeAar = tasks.register<BuildGoBridgeAarTask>("buildGoBridgeAar") {
    goSources.from(fileTree(goBridgeDir) { include("*.go", "go.mod", "go.sum") })
    bridgeDir.set(goBridgeDir)
    sdkDirectory.set(androidComponents.sdkComponents.sdkDirectory)
    androidApi.set(26)
    javaPkg.set("ai.duq.node")
    outputAar.set(layout.buildDirectory.file("gobridge/nodemobile.aar"))
}

val releaseKeystore = providers.environmentVariable("ANDROID_KEYSTORE_FILE").orNull
    ?.let { file(it) }
    ?.takeIf { it.isFile }

val appVersionCode = providers.environmentVariable("ANDROID_VERSION_CODE").orNull?.toIntOrNull() ?: 1
val appVersionName = providers.environmentVariable("ANDROID_VERSION_NAME").orNull
    ?.takeIf { it.isNotBlank() }
    ?: "0.1.0-dev"

android {
    namespace = "ai.duq.node"
    compileSdk = 37

    defaultConfig {
        applicationId = "ai.duq.node"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
    }

    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = providers.environmentVariable("ANDROID_KEYSTORE_PASSWORD").get()
                keyAlias = providers.environmentVariable("ANDROID_KEY_ALIAS").get()
                keyPassword = providers.environmentVariable("ANDROID_KEY_PASSWORD").get()
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName(if (releaseKeystore != null) "release" else "debug")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation(files(buildGoBridgeAar.flatMap { it.outputAar }).apply { builtBy(buildGoBridgeAar) })
    implementation(libs.androidx.core)
    implementation(libs.androidx.activity.compose)
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.concentus)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.okhttp.mockwebserver)
}
