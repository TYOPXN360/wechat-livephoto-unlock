plugins {
    alias(libs.plugins.android.application)
}

// 签名通过环境变量 KS_FILE / KS_PASS / KS_ALIAS 配置，默认读取项目根目录 ../release.keystore
android {
    namespace = "com.ty.mm.livephoto.unlock"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.ty.mm.livephoto.unlock"
        minSdk = 26
        targetSdk = 36
        versionCode = 56
        versionName = "2.16.1"
    }

    signingConfigs {
        create("release") {
            storeFile = file(System.getenv("KS_FILE") ?: "../release.keystore")
            storePassword = System.getenv("KS_PASS") ?: "android"
            keyAlias = System.getenv("KS_ALIAS") ?: "livephoto"
            keyPassword = System.getenv("KS_PASS") ?: "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles("proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            // libxposed 模块元数据必须打包进 APK，其余资源全部排除
            merges += "META-INF/xposed/*"
            excludes += "**"
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    compileOnly(libs.libxposed.api)
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}
