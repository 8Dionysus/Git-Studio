import java.util.Properties

buildscript { dependencies { classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.5.0") } }
plugins {
    id("com.android.application") version "9.5.3"
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0"
}
val signingProperties = providers.environmentVariable("GIT_STUDIO_SIGNING_PROPERTIES").orNull?.let { file(it) }
val publicClientId = providers.environmentVariable("GIT_STUDIO_GITHUB_CLIENT_ID").orElse("").get().also {
    require(it.isEmpty() || it.matches(Regex("[A-Za-z0-9_.-]{8,128}")))
}
val appSlug = providers.environmentVariable("GIT_STUDIO_GITHUB_APP_SLUG").orElse("").get().also {
    require(it.isEmpty() || it.matches(Regex("[A-Za-z0-9-]{1,100}")))
}
val key = Properties().apply { signingProperties?.reader()?.use(::load) }
android {
    namespace = "work.maister.gitstudio"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    buildToolsVersion = "37.0.0"
    buildFeatures { buildConfig = true }
    defaultConfig {
        buildConfigField("String", "GITHUB_CLIENT_ID", "\"" + publicClientId + "\"")
        buildConfigField("String", "GITHUB_APP_SLUG", "\"" + appSlug + "\"")
        applicationId = "work.maister.gitstudio"
        minSdk = 34
        targetSdk = 36
        versionCode = 2
        versionName = "0.2"
        ndk { abiFilters += providers.gradleProperty("abi").getOrElse("arm64-v8a") }
    }
    signingConfigs.create("own") {
        storeFile = signingProperties?.parentFile?.resolve("polka.p12")
        storePassword = key.getProperty("password")
        keyAlias = "polka"
        keyPassword = key.getProperty("password")
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            if (signingProperties != null) signingConfig = signingConfigs["own"]
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_21; targetCompatibility = JavaVersion.VERSION_21 }
    lint { checkReleaseBuilds = false }
}
kotlin { compilerOptions { optIn.addAll(
    "androidx.compose.foundation.ExperimentalFoundationApi", "androidx.compose.material3.ExperimentalMaterial3Api"
) } }
dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-core:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.google.guava:guava:33.3.1-android")
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
}
