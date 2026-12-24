plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "dev.cloudtv.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.cloudtv.bridge"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = true
        warningsAsErrors = true
        // Raising the target to 37 makes ACCESS_LOCAL_NETWORK mandatory and needs its own test pass.
        disable += "OldTargetApi"
        // The app deliberately has no androidx.core dependency.
        disable += "UseKtx"
        disable += "ButtonStyle"
        // New library versions must not break a reproducible build.
        disable += listOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion")
    }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.play.services.auth)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
}
