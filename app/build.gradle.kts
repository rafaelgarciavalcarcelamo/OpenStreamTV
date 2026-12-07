import java.net.URI
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.openstream.tv"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.openstream.tv"
        minSdk = 23
        targetSdk = 36
        versionCode = 23
        versionName = "0.16.0"

        buildConfigField("String", "UPDATE_CHANNEL", "\"stable\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    val fireTvPlaybackPreview = providers.gradleProperty("fireTvPlaybackPreview").orNull == "true"
    val fireTvLegacyUpgrade = providers.gradleProperty("fireTvLegacyUpgrade").orNull == "true"
    require(!fireTvPlaybackPreview || !fireTvLegacyUpgrade) { "Choose one Fire TV update channel" }

    buildFeatures { buildConfig = true }
    flavorDimensions += "device"
    productFlavors {
        create("tv") {
            dimension = "device"
            versionCode = 29
            versionName = "0.17.5-fire-tv"
            manifestPlaceholders["openStreamTvLabel"] = if (fireTvPlaybackPreview) "OpenStream Fire TV Audio" else "OpenStream TV"
            if (fireTvPlaybackPreview) applicationIdSuffix = ".firetvaudiopreview"
            val channel = when {
                fireTvPlaybackPreview -> "fire-tv-preview"
                fireTvLegacyUpgrade -> "fire-tv-legacy"
                else -> "stable"
            }
            buildConfigField("String", "UPDATE_CHANNEL", "\"$channel\"")
            buildConfigField("boolean", "IS_MOBILE", "false")
        }
        create("mobile") {
            dimension = "device"
            applicationIdSuffix = ".mobile"
            buildConfigField("boolean", "IS_MOBILE", "true")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    val releaseStoreFile = System.getenv("OPENSTREAM_RELEASE_STORE_FILE")
    val releaseStorePassword = System.getenv("OPENSTREAM_RELEASE_STORE_PASSWORD")
    val releaseKeyPassword = System.getenv("OPENSTREAM_RELEASE_KEY_PASSWORD")
    val releaseKeyAlias = System.getenv("OPENSTREAM_RELEASE_KEY_ALIAS") ?: "openstreamtv"
    if (fireTvLegacyUpgrade) {
        require(!releaseStoreFile.isNullOrBlank() && file(releaseStoreFile).isFile &&
            !releaseStorePassword.isNullOrBlank() && !releaseKeyPassword.isNullOrBlank()
        ) { "Legacy Fire TV builds require the original signing configuration" }
    }
    if (
        !releaseStoreFile.isNullOrBlank() &&
        !releaseStorePassword.isNullOrBlank() &&
        !releaseKeyPassword.isNullOrBlank() &&
        file(releaseStoreFile).isFile
    ) {
        signingConfigs.create("production") {
            storeFile = file(releaseStoreFile)
            storePassword = releaseStorePassword
            keyAlias = releaseKeyAlias
            keyPassword = releaseKeyPassword
        }
        buildTypes.named("release") {
            signingConfig = signingConfigs.getByName("production")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

// Media3 does not ship its FFmpeg decoder in Google's Maven repository.
// This build pins the compatible LGPL audio-only AAR and checks every input before use.
val ffmpegAudioAar = layout.buildDirectory.file("verified-dependencies/media3-decoder-ffmpeg-1.10.1.aar")
val prepareTvFfmpegAudio by tasks.registering {
    val upstream = "https://raw.githubusercontent.com/Prairie-Server/prairie-android/4572bb24b8acd504ca57df4375c5c679667163ee/android-shared/libs/media3-decoder-ffmpeg-1.10.1.aar"
    val expectedSha256 = "8b07dee59e97ec821a11fb2cf30de5aa345ee4815869794e226067ae6412491d"
    inputs.property("upstream", upstream)
    inputs.property("expectedSha256", expectedSha256)
    outputs.file(ffmpegAudioAar)
    doLast {
        val target = ffmpegAudioAar.get().asFile
        target.parentFile.mkdirs()
        val tmp = target.resolveSibling("${target.name}.part")
        try {
            val connection = URI(upstream).toURL().openConnection().apply {
                connectTimeout = 15_000
                readTimeout = 30_000
            }
            connection.getInputStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
            val digest = MessageDigest.getInstance("SHA-256").digest(tmp.readBytes())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            check(digest == expectedSha256) { "Unexpected SHA-256 for the TV FFmpeg decoder" }
            tmp.copyTo(target, overwrite = true)
        } finally {
            tmp.delete()
        }
    }
}

dependencies {
    "tvImplementation"(files(prepareTvFfmpegAudio))
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.media3:media3-exoplayer:1.10.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.10.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.10.1")
    implementation("androidx.media3:media3-ui:1.10.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
}
