plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// Package the repo-root license texts as assets so the About screen can
// show both full texts. Releases ship only the APK, so a "see COPYING"
// pointer in the app would reach nobody. The repo-root files stay the
// one copy of each text; these generated assets are copies of them.
abstract class CopyLicenseAssets : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val licenseFiles: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        // Start from an empty directory so a renamed or removed license
        // file does not keep shipping from an earlier build.
        val out = outputDir.get().asFile
        out.deleteRecursively()
        out.mkdirs()
        licenseFiles.forEach { it.copyTo(File(out, it.name)) }
    }
}

val copyLicenseAssets by tasks.registering(CopyLicenseAssets::class) {
    licenseFiles.from(rootProject.file("COPYING"), rootProject.file("LICENSE"))
}

android {
    namespace = "io.github.cia3ds"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "io.github.somecomputerguy.cia3dsnds"
        minSdk = 24
        targetSdk = 35
        versionCode = 25
        versionName = "1.0.7"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }

        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DANDROID_STL=c++_static",
                    "-DCMAKE_BUILD_TYPE=Release",
                )
                cppFlags += "-std=c++17"
                cFlags += "-std=c11"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("../native/CMakeLists.txt")
            version = "4.1.2"
        }
    }

    signingConfigs {
        create("release") {
            val storeFilePath = System.getenv("CIA3DS_KEYSTORE")
                ?: project.findProperty("cia3ds.keystore") as String?
            val storePass = System.getenv("CIA3DS_KEYSTORE_PASSWORD")
                ?: project.findProperty("cia3ds.keystore.password") as String?
            val keyAliasName = System.getenv("CIA3DS_KEY_ALIAS")
                ?: project.findProperty("cia3ds.key.alias") as String?
            val keyPass = System.getenv("CIA3DS_KEY_PASSWORD")
                ?: project.findProperty("cia3ds.key.password") as String?
            if (storeFilePath != null && storePass != null && keyAliasName != null && keyPass != null) {
                storeFile = file(storeFilePath)
                storePassword = storePass
                keyAlias = keyAliasName
                keyPassword = keyPass
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources.excludes += setOf(
            "/META-INF/{AL2.0,LGPL2.1}",
            "/META-INF/DEPENDENCIES",
        )
        // libcia3ds.so contains the entire native engine; do not strip more than default.
    }
}

// Registered as a generated asset source so every task that reads assets
// (merge, lint) depends on the copy.
androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(copyLicenseAssets, CopyLicenseAssets::outputDir)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.kotlinx.coroutines.android)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.material3.adaptive.navigation.suite)

    debugImplementation(libs.androidx.compose.ui.tooling)
}
