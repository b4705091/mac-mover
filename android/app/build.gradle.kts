plugins {
    id("com.android.application")
}

android {
    namespace = "dev.macmover.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.macmover.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    sourceSets {
        getByName("main") {
            // The relay core is plain Java shared with the desktop test relay;
            // the Mac client is served to the Macs straight from the APK's assets.
            java.directories.add("../../relay/src/main/java")
            assets.directories.add("../../client")
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
}
