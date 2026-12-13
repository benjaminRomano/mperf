plugins {
    id("com.android.application")
}

val layoutExperiment = providers.gradleProperty("mperf.layout").isPresent

android {
    namespace = "com.bromano.mperf.fixture"
    compileSdk { version = release(37) }

    defaultConfig {
        applicationId = "com.bromano.mperf.fixture"
        minSdk = 23
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }

    providers.gradleProperty("mperf.profileDir").orNull?.let { profileDir ->
        require(layoutExperiment)
        sourceSets.getByName("release").baselineProfiles.srcDir(profileDir)
    }

    buildTypes {
        release {
            isDebuggable = false
            isMinifyEnabled = layoutExperiment
            if (layoutExperiment) proguardFiles("layout.pro")
            signingConfig = signingConfigs.getByName("debug")
        }
    }
}

dependencies {
    implementation("androidx.tracing:tracing:2.0.5")
}
