import com.vanniktech.maven.publish.AndroidSingleVariantLibrary
import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.SourcesJar

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.maven.publish)
}

val versionNameProp = providers.gradleProperty("VERSION_NAME").get()
val versionCodeProp = providers.gradleProperty("VERSION_CODE").get().toLong()

android {
    namespace = "dev.ujhhgtg.selfhook"
    compileSdk = libs.versions.compileSdk.get().toInt()
    ndkVersion = libs.versions.ndk.get()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")

        buildConfigField("String", "FRAMEWORK_VERSION", "\"$versionNameProp\"")
        buildConfigField("long", "FRAMEWORK_VERSION_CODE", "${versionCodeProp}L")
    }

    buildFeatures { buildConfig = true }

    compileOptions {
        sourceCompatibility = JavaVersion.toVersion(libs.versions.jdk.get())
        targetCompatibility = JavaVersion.toVersion(libs.versions.jdk.get())
    }
}

kotlin { jvmToolchain(libs.versions.jdk.get().toInt()) }

val androidAbis = mapOf("arm64-v8a" to "aarch64-linux-android")

val cargoBuildAndroid =
    tasks.register<CargoBuildTask>("cargoBuildAndroid") {
        configureNativeCrate(rootDir)
        targets.putAll(androidAbis)
        ndkDirectory.set(androidComponents.sdkComponents.ndkDirectory.map { it.asFile.path })
        sdkDirectory.set(androidComponents.sdkComponents.sdkDirectory.map { it.asFile.path })
        cmakeVersion.set(libs.versions.cmake)
        androidApiLevel.set(libs.versions.minSdk.get().toInt())
        outputDirectory.set(layout.buildDirectory.dir("generated/cargo/jniLibs"))
    }

androidComponents.onVariants { variant ->
    variant.sources.jniLibs?.addGeneratedSourceDirectory(
        cargoBuildAndroid,
        CargoBuildTask::outputDirectory,
    )
}

dependencies {
    implementation(libs.androidx.annotation)

    testImplementation(libs.junit4)

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}

mavenPublishing {
    configure(
        AndroidSingleVariantLibrary(
            javadocJar = JavadocJar.Empty(),
            sourcesJar = SourcesJar.Sources(),
            variant = "release",
        ),
    )
    pom {
        name = "SelfHook"
        description =
            "In-process Android ART hooking library with a libxposed API 102-compatible Kotlin API (arm64-v8a)."
    }
}
