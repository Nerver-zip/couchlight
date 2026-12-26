import java.security.KeyStore
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val dropboxKeyPattern = Regex("^[a-z0-9]{10,32}$")
val localPropsText = providers.fileContents(rootProject.layout.projectDirectory.file("local.properties")).asText.orElse("")
val dropboxKeyFromLocal = localPropsText.map { text ->
    text.lineSequence()
        .map { it.trim() }
        .firstOrNull { !it.startsWith("#") && it.startsWith("DROPBOX_APP_KEY=") }
        ?.substringAfter('=')
        ?.trim()
        .orEmpty()
}
val dropboxAppKey = providers.gradleProperty("DROPBOX_APP_KEY").map { it.trim() }
    .orElse(dropboxKeyFromLocal.filter { it.isNotEmpty() })
    .orElse(providers.environmentVariable("DROPBOX_APP_KEY").map { it.trim() })
    .orElse("")
    .get()
val requireDropbox = providers.gradleProperty("requireDropbox").map { it.toBoolean() }.getOrElse(false)
val isValidDropboxKey = dropboxKeyPattern.matches(dropboxAppKey)
val isSyntheticDropboxKey = dropboxAppKey.startsWith("synthetic")

if (requireDropbox && (!isValidDropboxKey || isSyntheticDropboxKey)) {
    throw GradleException(
        "Official release requires a valid DROPBOX_APP_KEY (set GitHub repository variable " +
            "DROPBOX_APP_KEY or local.properties; never use a synthetic key or app secret).",
    )
}
if (!requireDropbox && dropboxAppKey.isNotEmpty() && !isValidDropboxKey) {
    throw GradleException(
        "Invalid DROPBOX_APP_KEY format: expected 10-32 lowercase alphanumeric characters " +
            "(Dropbox public app key, not app secret or db- prefix).",
    )
}

val appId = "dev.cloudtv.bridge"
val dropboxRedirectUri = if (dropboxAppKey.isNotEmpty()) "db-$dropboxAppKey://$appId/oauth2redirect" else ""

android {
    namespace = "dev.cloudtv.app"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = appId
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Google refuses the login of an app it does not know, so Drive is only for builds that their owner registered.
        buildConfigField("boolean", "GOOGLE_DRIVE", providers.gradleProperty("googleDrive").getOrElse("false"))
        // Dropbox uses PKCE with a public app key; empty disables Dropbox cleanly in unconfigured builds.
        buildConfigField("boolean", "DROPBOX", "${dropboxAppKey.isNotEmpty()}")
        buildConfigField("String", "DROPBOX_APP_KEY", "\"$dropboxAppKey\"")
        buildConfigField("String", "DROPBOX_REDIRECT_URI", "\"$dropboxRedirectUri\"")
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
    implementation(libs.androidx.browser)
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

/** Emits the Dropbox OAuth redirect activity manifest only when DROPBOX_APP_KEY is configured. */
abstract class GenerateDropboxManifest : DefaultTask() {
    @get:Input
    abstract val appKey: Property<String>

    @get:Input
    abstract val host: Property<String>

    @get:OutputFile
    abstract val manifestFile: RegularFileProperty

    @TaskAction
    fun generate() {
        val key = appKey.get()
        val redirectHost = host.get()
        manifestFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText(
                """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                    <application>
                        <activity
                            android:name="dev.cloudtv.app.DropboxAuthCallbackActivity"
                            android:exported="true"
                            android:launchMode="singleTask"
                            android:excludeFromRecents="true"
                            android:noHistory="true"
                            android:theme="@android:style/Theme.Translucent.NoTitleBar">
                            <intent-filter>
                                <action android:name="android.intent.action.VIEW" />
                                <category android:name="android.intent.category.DEFAULT" />
                                <category android:name="android.intent.category.BROWSABLE" />
                                <data
                                    android:scheme="db-$key"
                                    android:host="$redirectHost"
                                    android:path="/oauth2redirect" />
                            </intent-filter>
                        </activity>
                    </application>
                </manifest>
                """.trimIndent() + "\n",
            )
        }
    }
}

if (dropboxAppKey.isNotEmpty()) {
    androidComponents.onVariants { variant ->
        val taskName = "generate${variant.name.replaceFirstChar { it.uppercase() }}DropboxManifest"
        val taskProvider = tasks.register<GenerateDropboxManifest>(taskName) {
            appKey.set(dropboxAppKey)
            host.set(appId)
            manifestFile.set(layout.buildDirectory.file("generated/dropboxManifest/${variant.name}/AndroidManifest.xml"))
        }
        variant.sources.manifests.addGeneratedManifestFile(taskProvider, GenerateDropboxManifest::manifestFile)
    }
}
