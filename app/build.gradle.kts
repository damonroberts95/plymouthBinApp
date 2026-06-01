import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun localOrEnv(key: String): String =
    System.getenv(key) ?: localProps.getProperty(key) ?: ""

// Distribution flag: pass `-PplayStore=true` to build a Play-Store-safe variant
// (no GitHub Releases auto-updater, no off-store APK download path).
val playStore: Boolean = (project.findProperty("playStore") as String?) == "true"

// Every release build (bundle/assemble *Release) auto-increments APP_VERSION_CODE
// in gradle.properties so each Play upload is strictly higher — Play rejects a
// reused code. Debug builds read the current value without bumping. The bump is
// written to disk; commit it alongside the release.
val isReleaseBuild: Boolean = gradle.startParameter.taskNames.any { n ->
    val l = n.lowercase()
    (l.contains("bundle") || l.contains("assemble")) && l.contains("release")
}
val resolvedVersionCode: Int = run {
    val current = (project.findProperty("APP_VERSION_CODE") as String).toInt()
    if (!isReleaseBuild) return@run current
    val next = current + 1
    val props = rootProject.file("gradle.properties")
    props.writeText(
        props.readText().replaceFirst(Regex("(?m)^APP_VERSION_CODE=\\d+"), "APP_VERSION_CODE=$next")
    )
    logger.lifecycle("Auto-bumped APP_VERSION_CODE: $current -> $next")
    next
}

android {
    namespace = "com.plymouthbins.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.plymouthbins.app"
        minSdk = 26
        targetSdk = 36
        versionCode = resolvedVersionCode
        versionName = project.findProperty("APP_VERSION_NAME") as String

        // Auto-updater + GitHub-release APK download must be disabled for Play
        // submissions — Play forbids non-Play update channels.
        buildConfigField("boolean", "ENABLE_UPDATER", "${!playStore}")
        buildConfigField("String", "DISTRIBUTION", "\"${if (playStore) "playstore" else "github"}\"")
    }

    signingConfigs {
        create("release") {
            // Credentials read from env vars OR local.properties (which is gitignored).
            // No defaults baked into source or APK.
            val ksPath = System.getenv("PLYMOUTH_KEYSTORE")
                ?: rootProject.file("release.keystore").takeIf { it.exists() }?.absolutePath
            if (ksPath != null) {
                storeFile = file(ksPath)
                storePassword = localOrEnv("PLYMOUTH_KS_PASS")
                keyAlias = localOrEnv("PLYMOUTH_KEY_ALIAS")
                keyPassword = localOrEnv("PLYMOUTH_KEY_PASS")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    composeOptions { kotlinCompilerExtensionVersion = "1.5.8" }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = false
    }
    lint {
        // False positive on a Compose-only app: this check demands androidx.fragment
        // ≥1.3.0 for registerForActivityResult, but there are no Fragments here —
        // MainActivity is a ComponentActivity. AGP 8.9 lint started flagging it.
        disable += "InvalidFragmentVersionForActivityResult"
    }

    applicationVariants.all {
        val variant = this
        outputs.all {
            val output = this as com.android.build.gradle.internal.api.BaseVariantOutputImpl
            output.outputFileName = "PlymouthBins-${variant.versionName}-${variant.buildType.name}.apk"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.02.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.activity:activity-compose:1.8.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.7.0")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.material:material:1.6.4")  // for pullRefresh modifier
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.navigation:navigation-compose:2.7.7")

    implementation("androidx.work:work-runtime-ktx:2.9.0")

    implementation("androidx.datastore:datastore-preferences:1.0.0")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    implementation("androidx.glance:glance-appwidget:1.0.0")
    implementation("androidx.glance:glance-material3:1.0.0")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // Google Play in-app updates. Used only in the Play Store build
    // (BuildConfig.ENABLE_UPDATER == false). On sideloaded / non-Play installs
    // the API is a no-op, so it is safe to ship in all build variants.
    implementation("com.google.android.play:app-update:2.1.0")
    implementation("com.google.android.play:app-update-ktx:2.1.0")

    // Google Play Billing — voluntary donation tiers (£1–£10 fixed products).
    // Donations are exempt from the Play Billing mandate, but using Billing keeps
    // the whole flow in-app and Play-compliant. Slider snaps to these tiers;
    // £0 simply dismisses (no purchase). Products must exist in Play Console:
    //   donate_1, donate_2, donate_3, donate_5, donate_10 (in-app, consumable).
    implementation("com.android.billingclient:billing-ktx:7.1.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.7.3")
    testImplementation("org.json:json:20231013")
}
