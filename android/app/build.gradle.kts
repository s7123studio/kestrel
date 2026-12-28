plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.kestrel.linux"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.kestrel.linux"
        minSdk = 35
        targetSdk = 36
        versionCode = 10000
        versionName = "1.0.0-alpha.1"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources {
        noCompress += listOf("tgz", "zst")
    }

    packaging {
        jniLibs {
            // Extract 16KB-aligned native helper executables (libproot.so, libkestrel_guestd.so,
            // libkctl.so) into nativeLibraryDir so Android 15/16 SELinux permits execve().
            // Every ELF binary is still strictly 16KB PT_LOAD aligned via verify_16kb_alignment.py.
            useLegacyPackaging = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":core-bridge"))
    implementation(project(":core-adb"))
    implementation(project(":core-avf"))
    implementation(project(":core-saf"))

    val composeBom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
}
