plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.hinnka.mycamera"
    compileSdk = 36
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "id.azx.azxcam"
        minSdk = 30
        targetSdk = 36
        // versionCode otomatis per build CI (harus selalu naik di Play Console):
        //   1) VERSION_CODE eksplisit dari pipeline (paling aman; mis. `git rev-list --count HEAD`), atau
        //   2) 175 + GITHUB_RUN_NUMBER / BUILD_NUMBER (175 = versionCode terakhir yang sudah dirilis),
        //   3) 175 untuk build lokal.
        val baseVersionCode = 175
        val explicitVersionCode = System.getenv("VERSION_CODE")?.toIntOrNull()
        val ciRunNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: System.getenv("BUILD_NUMBER"))?.toIntOrNull()
        versionCode = explicitVersionCode ?: ciRunNumber?.let { baseVersionCode + it } ?: baseVersionCode
        versionName = "1.0.0-alpha1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        
        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                arguments += "-DCMAKE_SHARED_LINKER_FLAGS=-Wl,-z,max-page-size=16384"
                // Build the JNI library and its dependencies, excluding libjpeg tools/tests.
                targets += "my-native-lib"
            }
        }
    }

    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        create("release") {
            // CI: environment variable (KEYSTORE_PATH, KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD).
            // Lokal: tetap bisa lewat gradle.properties (RELEASE_STORE_FILE, dst.) seperti sebelumnya.
            fun secret(env: String, prop: String): String? =
                System.getenv(env)?.takeIf { it.isNotBlank() } ?: (project.findProperty(prop) as? String)
            val storeFileProp = secret("KEYSTORE_PATH", "RELEASE_STORE_FILE")
            if (storeFileProp != null) {
                storeFile = file(storeFileProp)
                storePassword = secret("KEYSTORE_PASSWORD", "RELEASE_STORE_PASSWORD")
                keyAlias = secret("KEY_ALIAS", "RELEASE_KEY_ALIAS")
                keyPassword = secret("KEY_PASSWORD", "RELEASE_KEY_PASSWORD") ?: storePassword
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Tanpa keystore, signingConfig "release" kosong dan assembleRelease gagal dengan error
            // yang membingungkan; lebih baik hasilkan APK unsigned + peringatan jelas.
            val releaseSigning = signingConfigs.getByName("release")
            if (releaseSigning.storeFile != null) {
                signingConfig = releaseSigning
            } else {
                logger.warn("Release signing: KEYSTORE_PATH/KEYSTORE_PASSWORD tidak di-set -> APK release TIDAK ditandatangani")
            }
            // Simbol native (JNI libmy-native-lib) untuk stack trace crash di Play Console.
            ndk { debugSymbolLevel = "SYMBOL_TABLE" }
        }
    }

    lint {
        // Keep fatal lint analysis off the Release packaging path.
        checkReleaseBuilds = false
    }

    flavorDimensions += "channel"
    productFlavors {
        create("dev") {
            dimension = "channel"
            applicationId = "id.azx.azxcam.dev"
        }
        create("google") {
            dimension = "channel"
        }
        create("default") {
            dimension = "channel"
        }
        create("samsung") {
            dimension = "channel"
            applicationId = "com.samsung.android.scan3d"
        }
        create("meitu") {
            dimension = "channel"
            applicationId = "com.meitu.meiyancamera"
        }
    }

    // Guard: varian release untuk Play (flavor default/google) HARUS tetap id.azx.azxcam.
    // Flavor dev/samsung/meitu memang memakai applicationId lain dan jangan dipublikasikan ke Play.
    check(defaultConfig.applicationId == "id.azx.azxcam") {
        "defaultConfig.applicationId harus id.azx.azxcam, ditemukan: ${defaultConfig.applicationId}"
    }
    listOf("default", "google").forEach { flavorName ->
        check(productFlavors.getByName(flavorName).applicationId == null) {
            "Flavor '$flavorName' tidak boleh meng-override applicationId"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources {
        noCompress += "tflite"
    }

    sourceSets {
        getByName("dev") {
            java {
                srcDir("src/default/java")
            }
            manifest.srcFile("src/default/AndroidManifest.xml")
        }
        getByName("samsung") {
            java {
                srcDir("src/default/java")
            }
            manifest.srcFile("src/default/AndroidManifest.xml")
        }
        getByName("meitu") {
            java {
                srcDir("src/default/java")
            }
            manifest.srcFile("src/default/AndroidManifest.xml")
        }
    }
    
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

dependencies {

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.appcompat)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.recyclerview)
    
    // ViewModel Compose
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    
    // Material Icons Core
    implementation(libs.androidx.material.icons.core)
    
    // Coil for image loading
    implementation(libs.coil.compose)

    // Telephoto for large image viewing with zoom support
    implementation("me.saket.telephoto:zoomable-image-coil:0.18.0")
    
    // Navigation Compose
    implementation(libs.androidx.navigation.compose)
    
    // ExifInterface for writing EXIF metadata
    implementation(libs.androidx.exifinterface)

    // HEIC export through the platform image encoder
    implementation(libs.androidx.heifwriter)
    
    // DataStore for user preferences
    implementation("androidx.datastore:datastore-preferences:1.0.0")
    implementation(libs.androidx.animation.core)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.okhttp)
    implementation(libs.gson)

    // Bugly for default flavor
    "defaultImplementation"(libs.bugly.crashreport)
    "samsungImplementation"(libs.bugly.crashreport)
    "meituImplementation"(libs.bugly.crashreport)
    "devImplementation"(libs.bugly.crashreport)

    // Billing for google flavor
    "googleImplementation"(libs.google.billing)
    "googleImplementation"(libs.google.billing.ktx)

    // Reorderable for drag-and-drop list reordering
    implementation("sh.calvin.reorderable:reorderable:2.4.3")

    // Media3 for video playback and export
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    implementation(libs.media3.effect)
    implementation(libs.media3.transformer)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)

    // LiteRT: Interpreter for CPU models, CompiledModel for GPU-accelerated models
    implementation("com.google.ai.edge.litert:litert:2.3.2")
    implementation("com.google.ai.edge.litert:litert-gpu:2.3.2")
    implementation("com.google.ai.edge.litert:litert-support:2.3.2")
}
