import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

// 签名信息放在工程根目录的 keystore.properties（不进仓库）。
// 正式构建使用 -PrequireReleaseSigning=true；普通开发仍允许未签名 release。
val keystorePropsFile = rootProject.file("keystore.properties")
check(!keystorePropsFile.exists() || keystorePropsFile.isFile) {
    "keystore.properties must be a regular file"
}
val keystoreProps = Properties().apply {
    if (keystorePropsFile.isFile) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}
val requiredSigningProperties = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
val missingSigningProperties = requiredSigningProperties.filter {
    keystoreProps.getProperty(it).isNullOrBlank()
}
val requireReleaseSigning = when (providers.gradleProperty("requireReleaseSigning").orNull) {
    null, "false" -> false
    "true" -> true
    else -> throw GradleException("requireReleaseSigning must be true or false")
}
if (keystorePropsFile.isFile && missingSigningProperties.isNotEmpty()) {
    throw GradleException(
        "keystore.properties is incomplete; missing: ${missingSigningProperties.joinToString()}",
    )
}
val releaseStoreFile = if (keystorePropsFile.isFile) {
    rootProject.file(keystoreProps.getProperty("storeFile"))
} else {
    null
}
if (releaseStoreFile != null && (!releaseStoreFile.isFile || !releaseStoreFile.canRead())) {
    throw GradleException("Release signing storeFile must be a readable regular file")
}
val hasReleaseSigning = releaseStoreFile != null
if (requireReleaseSigning && !hasReleaseSigning) {
    throw GradleException("Release signing is required; provide a complete keystore.properties and original keystore")
}

android {
    namespace = "com.mindfulfocus"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.mindfulfocus"
        minSdk = 26
        targetSdk = 35
        versionCode = 5
        versionName = "1.0.4"

        vectorDrawables { useSupportLibrary = true }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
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

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)

    // Compose
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.navigation:navigation-compose:2.8.4")

    // Core / lifecycle
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")

    // Persistence
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    // Serialization for persisting session snapshots / settings
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")

    // Media / audio
    implementation("androidx.media:media:1.7.0")

    // Tooling
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
