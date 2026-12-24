plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val licenseAssets = tasks.register<Sync>("licenseAssets") {
    from(rootProject.file("..")) {
        include("LICENSE", "LICENSES/**")
    }
    into(layout.buildDirectory.dir("generated/licenseAssets"))
}

android {
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/licenseAssets"))
    namespace = "com.skyphone.overlay"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.skydroid.voice"
        minSdk = 33
        targetSdk = 36
        versionCode = 15
        versionName = "0.1.0-alpha15"
    }

    buildFeatures { aidl = true }
    androidResources { noCompress += "onnx" }

    buildTypes {
        debug {
            applicationIdSuffix = ".test"
            isDebuggable = false
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation(files("libs/sherpa-onnx-2.0.4.aar"))
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    implementation("androidx.browser:browser:1.8.0")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("io.getstream:stream-webrtc-android:1.3.10")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}

tasks.named("preBuild") { dependsOn(licenseAssets) }
