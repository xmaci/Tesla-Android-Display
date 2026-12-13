import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Official builds are signed with the private release key kept OUT of the repo (keystore.properties +
// keystore/release.keystore, git-ignored; on CI from the repository secrets). Without it the public dev key
// is used, and the licence check refuses such a build (License.SIGNER_SHA256).
val relProps = Properties().apply {
    val f = rootProject.file("keystore.properties"); if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.xmaci.tesladroid"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.xmaci.tesladroid"   // same package and key as 0.x/1.x: installs over them
        minSdk = 33
        targetSdk = 35
        versionCode = 324
        versionName = "2.0.0-alpha25"
        ndk { abiFilters += setOf("arm64-v8a") }
    }

    signingConfigs {
        create("dev") {
            storeFile = rootProject.file("keystore/dev.keystore")
            storePassword = "tesladroid"; keyAlias = "dev"; keyPassword = "tesladroid"
        }
        if (relProps.getProperty("storeFile") != null) create("rel") {
            storeFile = rootProject.file(relProps.getProperty("storeFile"))
            storePassword = relProps.getProperty("storePassword")
            keyAlias = relProps.getProperty("keyAlias")
            keyPassword = relProps.getProperty("keyPassword")
        }
    }
    val official = signingConfigs.findByName("rel") ?: signingConfigs.getByName("dev")
    buildTypes {
        getByName("debug") { signingConfig = official; buildConfigField("boolean", "SKIP_SIGNER", "true") }
        release {
            isMinifyEnabled = false
            signingConfig = official
            buildConfigField("boolean", "SKIP_SIGNER", "false")
        }
    }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources.excludes += setOf("META-INF/versions/**", "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA") }
    testOptions { unitTests.isReturnDefaultValues = true }
    // The car page is served from the APK's assets.
    sourceSets["main"].assets.srcDirs("../../web/car")
    applicationVariants.all {
        outputs.all {
            (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl).outputFileName =
                "TeslaDroid-${versionName}.apk"
        }
    }
}

dependencies {
    // Wireless-debugging pairing + ADB over TLS to the phone's own adbd (Apache-2.0)
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    implementation("org.bouncycastle:bcpkix-jdk15to18:1.81")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
