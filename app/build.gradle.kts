plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "vip.traerelay.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "vip.traerelay.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 4
        versionName = "0.1.3"
    }

    signingConfigs {
        create("release") {
            storeFile = file("../ci/release.keystore")
            storePassword = "traerelay"
            keyAlias = "traerelay"
            keyPassword = "traerelay"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module")
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    // JVM 单元测试里 Android 的 org.json 是空壳，换成真实实现才能验证解析逻辑。
    testImplementation("org.json:json:20240303")
}
