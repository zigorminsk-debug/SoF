plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Номер сборки приходит из CI: -PbuildNumber=NNN
val buildNumber = (project.findProperty("buildNumber") as String?)?.toIntOrNull() ?: 0

android {
    namespace = "dev.sof.messenger"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.sof.messenger"
        minSdk = 26
        targetSdk = 34
        versionCode = 1000 + buildNumber
        versionName = "1.0.$buildNumber"
        buildConfigField("String", "BUILD_NUMBER", "\"$buildNumber\"")
        buildConfigField("int", "PROTOCOL_VERSION", "1")
    }

    buildFeatures {
        buildConfig = true
    }

    // Kotlin на JDK 17 по умолчанию компилирует в 17, поэтому Java-задачи выставлены так же,
    // иначе Gradle падает на «Inconsistent JVM-target compatibility».
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            // Подписанный релиз настраивается локально через keystore.properties;
            // CI собирает debug APK, чтобы не хранить ключи в репозитории.
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        resources.excludes += setOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*")
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Google Push (только приём побудок). google-services.json НЕ требуется:
    // FirebaseApp инициализируется в рантайме параметрами из настроек приложения.
    implementation(platform("com.google.firebase:firebase-bom:33.1.2"))
    implementation("com.google.firebase:firebase-messaging")

    testImplementation("junit:junit:4.13.2")
}
