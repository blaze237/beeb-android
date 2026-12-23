plugins { id("com.android.application") }
android {
    namespace = "org.beebplayer.android"
    compileSdk = 37
    defaultConfig { applicationId = "org.beebplayer.android"; minSdk = 25; targetSdk = 36; resValue("string", "app_name", "Beeb"); versionCode = 7; versionName = "0.1.6"; testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Public client ID of the GitHub OAuth app used for "Sign in with GitHub" sync (device flow; no secret). Empty hides sync.
        buildConfigField("String", "GITHUB_CLIENT_ID", "\"" + providers.environmentVariable("BEEB_GITHUB_CLIENT_ID").orElse(providers.gradleProperty("beebGithubClientId")).orElse("").get() + "\"")
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17; isCoreLibraryDesugaringEnabled = true }
    buildFeatures { buildConfig = true; resValues = true }
    val keyPath = providers.environmentVariable("BEEB_KEYSTORE_PATH").orNull
    signingConfigs {
        if (keyPath != null) create("localRelease") {
            storeFile = file(keyPath)
            storePassword = providers.environmentVariable("BEEB_KEYSTORE_PASSWORD").orNull
            keyAlias = providers.environmentVariable("BEEB_KEY_ALIAS").orElse("beeb").get()
            keyPassword = providers.environmentVariable("BEEB_KEYSTORE_PASSWORD").orNull
        }
    }
    buildTypes { debug { applicationIdSuffix = ".debug"; resValue("string", "app_name", "Beeb Preview") }; release { isMinifyEnabled = false; if (keyPath != null) signingConfig = signingConfigs.getByName("localRelease") } }
}
dependencies {
    implementation("androidx.tvprovider:tvprovider:1.1.0")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.11.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.1")
    implementation("androidx.media3:media3-ui:1.11.1")
    implementation("androidx.media3:media3-session:1.11.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.11.1")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    testImplementation("org.json:json:20250517")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
}
