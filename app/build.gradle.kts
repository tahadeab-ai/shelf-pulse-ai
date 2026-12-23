plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

// Opt-in test build only. Normal APKs remain ARM64 with the unchanged package ID.
val shelfPulseStartupSmoke = providers.gradleProperty("shelfpulseStartupSmoke").map { it == "true" }.orElse(false)
// Independent recovery APK acceptance only; never affect ARM64 or normal builds.
val shelfPulseRecoveryFixture = providers.gradleProperty("shelfpulseRecoveryFixture").map { it == "true" }.orElse(false)
require(!shelfPulseRecoveryFixture.get() || shelfPulseStartupSmoke.get()) {
    "A recovery fixture requires the isolated emulator package."
}

android {
    if (shelfPulseStartupSmoke.get()) {
        sourceSets.getByName("androidTest").java.srcDir("src/cloudStartupTest/java")
    }

    namespace = "com.shelfpulse.ai"
    compileSdk = 35
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "com.shelfpulse.ai"
        minSdk = 26
        targetSdk = 35
        versionCode = 13
        versionName = "2.4.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        externalNativeBuild {
            cmake {
                cppFlags("-std=c++17 -O3")
                arguments(
                    "-DANDROID_STL=c++_static",
                    "-DANDROID_ARM_NEON=ON",
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON"
                )
            }
        }
    }

    buildTypes {
        release {
            ndk.abiFilters.add("arm64-v8a")
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            val smoke = shelfPulseStartupSmoke.get()
            ndk.abiFilters.add(if (smoke) "x86_64" else "arm64-v8a")
            if (smoke) {
                applicationIdSuffix = ".emulator"
            }
            isDebuggable = true
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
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
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }
}

androidComponents {
    // Only the isolated x86 debug package may have the next version. Even
    // running a release task with these test flags cannot alter ARM64 metadata.
    onVariants(selector().withBuildType("debug")) { variant ->
        if (shelfPulseRecoveryFixture.get()) {
            variant.outputs.forEach {
                it.versionCode.set(14)
                it.versionName.set("2.4.0-emulator-recovery")
            }
        }
    }
}

dependencies {
    if (shelfPulseStartupSmoke.get()) {
        androidTestImplementation("androidx.test.ext:junit:1.2.1")
        androidTestImplementation("androidx.test:runner:1.6.2")
        androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
    }

    // Core & Lifecycle
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.exifinterface)
    implementation(libs.androidx.security.crypto)
    // Supply Tink 1.8.0 annotation classes to R8; do not suppress missing-class errors.
    runtimeOnly(libs.tink.error.prone.annotations)
    runtimeOnly(libs.tink.jsr305)

    // Jetpack Compose & Material 3
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    debugImplementation(libs.compose.ui.tooling)

    // CameraX
    implementation(libs.camerax.core)
    implementation(libs.camerax.camera2)
    implementation(libs.camerax.lifecycle)
    implementation(libs.camerax.view)

    // Room Database
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    // Coroutines
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)

    // Barcode Scanning (zxing-cpp)
    implementation(libs.zxing.cpp)

    // WorkManager (Offline Sync Queue)
    implementation(libs.work.runtime.ktx)

    // Unit Testing
    testImplementation(libs.junit)
    testImplementation(libs.truth)
    testImplementation(libs.turbine)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation("org.json:json:20240303")
}
