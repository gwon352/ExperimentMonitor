plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.example.experimentmonitor"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.example.experimentmonitor"
        minSdk = 26
        targetSdk = 37
        versionCode = 30103
        versionName = "3.1.0-alpha03"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Keep the field signing identity outside source control. Other machines
    // can build an unsigned field APK without falling back to the debug key.
    val fieldKeyDir = file(System.getProperty("user.home")).resolve(".android/experimentmonitor-field")
    val fieldStore = fieldKeyDir.resolve("field.p12")
    val fieldPass = fieldKeyDir.resolve("field.pass")
    val fieldSigner = if (fieldStore.isFile && fieldPass.isFile) {
        signingConfigs.create("field") {
            storeFile = fieldStore
            storeType = "PKCS12"
            storePassword = fieldPass.readText().trim()
            keyAlias = "em-field"
            keyPassword = storePassword
        }
    } else null

    buildTypes {
        // Default Studio and field builds coexist with the lab's existing V2.
        debug { applicationIdSuffix = ".v31test" }
        create("field") {
            initWith(getByName("release"))
            applicationIdSuffix = ".v31field"
            isDebuggable = false
            signingConfig = fieldSigner
            matchingFallbacks += listOf("release")
        }
        // Explicit opt-in. Only a build signed with the V2 signing key can update that app.
        if (providers.gradleProperty("includeV2Update").orNull == "true") {
            create("v2Update") {
                initWith(getByName("debug"))
                applicationIdSuffix = ""
                matchingFallbacks += listOf("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures { compose = true }
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.10.01"))
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    val camera = "1.6.2"
    implementation("androidx.camera:camera-core:$camera")
    implementation("androidx.camera:camera-camera2:$camera")
    implementation("androidx.camera:camera-lifecycle:$camera")
    implementation("androidx.camera:camera-view:$camera")
    implementation("androidx.exifinterface:exifinterface:1.4.1")
    testImplementation("junit:junit:4.13.2")
}
