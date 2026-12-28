plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room)
}

val shelfPulseRoomMigrationFixture = providers.gradleProperty("shelfpulseRoomMigrationFixture").map { it == "true" }.orElse(false)
val modelFreeBuild = providers.gradleProperty("modelFree").orNull == "true"
val shelfPulseManualMarkerFixture = providers.gradleProperty("shelfpulseManualMarkerFixture").map { it == "true" }.orElse(false)
require(!shelfPulseManualMarkerFixture.get() || (!shelfPulseRoomMigrationFixture.get() &&
    modelFreeBuild && gradle.startParameter.taskNames == listOf(":app:assembleDebug", ":app:assembleDebugAndroidTest"))) {
    "Manual marker fixture is allowed only for its isolated model-free debug instrumentation assemble tasks"
}

require(!shelfPulseRoomMigrationFixture.get() ||
    (modelFreeBuild && gradle.startParameter.taskNames == listOf(":app:assembleDebug", ":app:assembleDebugAndroidTest"))) {
    "Room migration fixture is allowed only for the model-free debug instrumentation assemble tasks"
}

android {
    if (shelfPulseManualMarkerFixture.get()) {
        sourceSets.getByName("androidTest").java.srcDir("src/cloudManualMarkerModesTest/java")
    }
    if (shelfPulseRoomMigrationFixture.get()) {
        sourceSets.getByName("androidTest").java.srcDir("src/cloudRoomMigrationTest/java")
        sourceSets.getByName("androidTest").assets.srcDir("schemas")
    }
    namespace = "com.shelfpulse.ai"
    compileSdk = 35
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "com.shelfpulse.ai"
        minSdk = 26
        targetSdk = 35
        // Manual successor is a distinct proposed release profile. Weighted
        // development remains at its historical, non-issuable code 14.
        versionCode = if (modelFreeBuild) 15 else 14
        versionName = if (modelFreeBuild) "2.5.1" else "2.5.0"
        buildConfigField("boolean", "MODEL_FREE", modelFreeBuild.toString())

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters.add(if (shelfPulseRoomMigrationFixture.get() || shelfPulseManualMarkerFixture.get()) "x86_64" else "arm64-v8a")
        }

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

    if (modelFreeBuild) {
        // Separate opt-in build path: never merge the main model asset directory.
        sourceSets.getByName("main").assets.setSrcDirs(listOf("src/modelFree/assets"))
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            // Normal CI remains debug-signed; gated packaging creates an unsigned input.
            signingConfig = if (providers.gradleProperty("otaUnsigned").orNull == "true") null
                else signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            if (shelfPulseRoomMigrationFixture.get() || shelfPulseManualMarkerFixture.get()) applicationIdSuffix = ".emulator"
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
        if (shelfPulseRoomMigrationFixture.get() || shelfPulseManualMarkerFixture.get()) jniLibs.useLegacyPackaging = true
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

room {
    schemaDirectory("$projectDir/schemas")
}

dependencies {
    if (shelfPulseManualMarkerFixture.get()) {
        androidTestImplementation("androidx.test.ext:junit:1.2.1")
        androidTestImplementation("androidx.test:runner:1.6.2")
        androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
        androidTestImplementation(platform(libs.compose.bom))
        androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    }
    if (shelfPulseRoomMigrationFixture.get()) {
        androidTestImplementation("androidx.test.ext:junit:1.2.1")
        androidTestImplementation("androidx.test:runner:1.6.2")
        androidTestImplementation("androidx.room:room-testing:2.6.1")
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
