plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

val atlasKeystorePath = System.getenv("ATLAS_SIGNING_STORE_FILE")
val atlasKeyAlias = System.getenv("ATLAS_SIGNING_KEY_ALIAS")
val atlasKeystorePassword = System.getenv("ATLAS_SIGNING_STORE_PASSWORD")
val atlasKeyPassword = System.getenv("ATLAS_SIGNING_KEY_PASSWORD")
val selectedTestBuildType = providers.gradleProperty("atlasTestBuildType").orElse("debug").get()

val hasAtlasSigning = listOf(
    atlasKeystorePath,
    atlasKeyAlias,
    atlasKeystorePassword,
    atlasKeyPassword
).all { !it.isNullOrBlank() }

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

android {
    namespace = "org.atlas.prototype"
    compileSdk = 35
    testBuildType = selectedTestBuildType

    defaultConfig {
        applicationId = "org.atlas.prototype"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    if (hasAtlasSigning) {
        signingConfigs {
            create("atlasStable") {
                storeFile = file(atlasKeystorePath!!)
                storePassword = atlasKeystorePassword!!
                keyAlias = atlasKeyAlias!!
                keyPassword = atlasKeyPassword!!
            }
        }
    }

    buildTypes {
        getByName("debug") {
            if (hasAtlasSigning) {
                signingConfig = signingConfigs.getByName("atlasStable")
            }
        }
        create("sandbox") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".sandbox"
            isDebuggable = true
            matchingFallbacks += listOf("debug")
        }
        create("processRecovery") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".processrecovery"
            isDebuggable = true
            matchingFallbacks += listOf("debug")
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    implementation("androidx.work:work-runtime-ktx:2.10.1")
    testImplementation("androidx.work:work-testing:2.10.1")
    ksp("androidx.room:room-compiler:2.6.1")
    testImplementation("androidx.room:room-testing:2.6.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("junit:junit:4.13.2")

    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("junit:junit:4.13.2")
}
