import org.gradle.api.tasks.bundling.Zip

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val pezoRepoRoot = rootProject.projectDir.parentFile

val packagePezoSelfSource by tasks.registering(Zip::class) {
    description = "Packages Pezo's open source tree into assets/pezo_self_source.zip for on-device self-understanding and evolution."
    group = "pezo"
    archiveFileName.set("pezo_self_source.zip")
    destinationDirectory.set(layout.projectDirectory.dir("src/main/assets"))
    includeEmptyDirs = false

    from(pezoRepoRoot) {
        include("Cargo.toml")
        include("crates/**")
        include("android/app/build.gradle.kts")
        include("android/app/src/main/AndroidManifest.xml")
        include("android/app/src/main/java/**")
        include("android/app/src/main/res/**")
        include("docs/**")
        include(".github/workflows/**")
        include("registry/mcp_catalog.json")

        exclude("**/target/**")
        exclude("**/build/**")
        exclude("**/.git/**")
        exclude("**/.gradle/**")
        exclude("**/.kotlin/**")
        exclude("**/jniLibs/**")
        exclude("**/*.apk")
        exclude("**/*.aab")
        exclude("**/*.so")
        exclude("**/*.zip")
        exclude("**/*.keystore")
        exclude("**/*.jks")
        exclude("**/.env*")
        exclude("**/assets/pezo_self_source.zip")
        exclude("**/assets/glibc-min-*.tar.xz")
    }
}

tasks.named("preBuild") {
    dependsOn(packagePezoSelfSource)
}

android {
    namespace = "com.pezo.agent"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.pezo.agent"
        minSdk = 26
        targetSdk = 28
        versionCode = 9
        versionName = "0.8.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    val releaseKeystorePath = System.getenv("PEZO_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
    val releaseKeystorePassword = System.getenv("PEZO_KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }
    val releaseKeyAlias = System.getenv("PEZO_KEY_ALIAS")?.takeIf { it.isNotBlank() }
    val releaseKeyPassword = System.getenv("PEZO_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
    val hasReleaseSigning = releaseKeystorePath != null &&
        file(releaseKeystorePath).isFile &&
        releaseKeystorePassword != null &&
        releaseKeyAlias != null &&
        releaseKeyPassword != null

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseKeystorePath!!)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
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

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.maxHeapSize = "2048m"
            it.systemProperty(
                "robolectric.dependency.repo.url",
                "https://maven-central.storage-download.googleapis.com/maven2",
            )
            it.systemProperty("robolectric.dependency.repo.id", "google-maven-central")
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.drawerlayout:drawerlayout:1.2.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("io.coil-kt:coil:2.7.0")
    implementation("io.coil-kt:coil-svg:2.7.0")
    implementation("io.noties.markwon:core:4.6.2")
    implementation("io.noties.markwon:ext-tables:4.6.2")
    implementation("io.noties.markwon:ext-strikethrough:4.6.2")
    implementation("io.noties.markwon:linkify:4.6.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
    testImplementation("org.json:json:20240303")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core-ktx:1.6.1")
    testImplementation("androidx.work:work-testing:2.9.1")
}
