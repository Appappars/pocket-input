plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "dev.pocketinput"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.pocketinput"
        minSdk = 28
        targetSdk = 34
        versionCode = 42
        versionName = "0.6.0"
    }

    buildTypes {
        debug {
            versionNameSuffix = "-agent-dev"
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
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
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.zxing.core)
    implementation(libs.google.arcore)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation("cz.adaptech.tesseract4android:tesseract4android:4.9.0")
    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(libs.junit)
}
