plugins {
    alias(libs.plugins.android.application)
}

// 签名通过环境变量 KS_FILE / KS_PASS / KS_ALIAS 配置，默认读取项目根目录 ../release.keystore
android {
    namespace = "com.ty.wechatlivephotounlock"
    compileSdk = 37
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "com.ty.wechatlivephotounlock"
        minSdk = 26
        targetSdk = 37
        versionCode = 57
        versionName = "2.17.0"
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
    // libxposed API 102 已随仓库附带（app/libs），构建不再依赖 Maven 网络解析。
    compileOnly(files("libs/libxposed-api-102.0.0.jar"))
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}
