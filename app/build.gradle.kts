import java.security.KeyStore
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "dev.cloudtv.app"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "dev.cloudtv.bridge"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Google refuses the login of an app it does not know, so Drive is only for builds that their owner registered.
        buildConfigField("boolean", "GOOGLE_DRIVE", providers.gradleProperty("googleDrive").getOrElse("false"))
    }

    // Offers the languages found in res/ in Android's per-app language setting. English is the default.
    androidResources {
        generateLocaleConfig = true
    }

    // The release key is not in the repository. Without it, a release is built but stays unsigned.
    val releaseKeystore = providers.environmentVariable("RELEASE_KEYSTORE").orNull
    if (!releaseKeystore.isNullOrEmpty()) signingConfigs.create("release") {
        storeFile = file(releaseKeystore)
        storePassword = providers.environmentVariable("RELEASE_PASSWORD").get()
        keyAlias = "couchlight"
        keyPassword = storePassword
    }

    buildTypes {
        debug {
            // Android interprets debuggable apps, which makes every animation stutter. Build with
            // -Psmooth to judge how the app feels. It also shrinks the code exactly like a release, so
            // the optimised code can be tried on a phone. Device tests need the normal debug build.
            val smooth = providers.gradleProperty("smooth").isPresent
            isDebuggable = !smooth
            isMinifyEnabled = smooth
            isShrinkResources = smooth
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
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

    lint {
        abortOnError = true
        warningsAsErrors = true
        // Raising the target to 37 makes ACCESS_LOCAL_NETWORK mandatory and needs its own test pass.
        disable += "OldTargetApi"
        // Plain platform calls are clear enough here.
        disable += "UseKtx"
        disable += "ButtonStyle"
        // New library versions must not break a reproducible build.
        disable += listOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion")
    }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.play.services.auth)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
}

// TranslationsTest reads these files directly, so a change to them must run it again.
tasks.withType<Test>().configureEach {
    inputs.files(fileTree("src") { include("*/res/values*/strings.xml") }).withPathSensitivity(PathSensitivity.RELATIVE)
}

/** Prints what Google asks for to let builds from this computer use Google Drive. */
abstract class DriveSetup : DefaultTask() {
    @get:InputFile
    abstract val keystore: RegularFileProperty

    @get:Input
    abstract val packageName: Property<String>

    @TaskAction
    fun show() {
        // Android's tools give every debug key this alias and password.
        val key = KeyStore.getInstance(keystore.get().asFile, "android".toCharArray()).getCertificate("androiddebugkey")
        val sha1 = MessageDigest.getInstance("SHA-1").digest(key.encoded).joinToString(":") { "%02X".format(it) }
        println(
            """
            Google asks for these two (docs/GOOGLE_DRIVE.md explains where):

              Package name             ${packageName.get()}
              SHA-1 certificate        $sha1

            They belong to this computer's key, ${keystore.get().asFile}
            Keep a copy of that file. With another key, Google Drive has to be set up again.
            """.trimIndent(),
        )
    }
}

tasks.register<DriveSetup>("driveSetup") {
    description = "Prints what Google asks for to let builds from this computer use Google Drive."
    group = "help"
    dependsOn("validateSigningDebug") // Creates the key when there is none.
    keystore = layout.file(provider { android.signingConfigs.getByName("debug").storeFile })
    packageName = android.defaultConfig.applicationId
}
