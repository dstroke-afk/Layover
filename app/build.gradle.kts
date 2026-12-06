import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) {
        file.inputStream().use { load(it) }
    }
}

fun localProp(key: String, defaultValue: String = ""): String {
    val value = localProps.getProperty(key)?.trim().orEmpty()
    return if (value.isNotEmpty()) value else defaultValue
}

fun quoteForBuildConfig(value: String): String {
    val escaped = value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
    return "\"$escaped\""
}

android {
    namespace = "com.intj.layover"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.intj.layover"
        minSdk = 31
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField(
            "String",
            "LAYOVER_SIGNALING_URL",
            quoteForBuildConfig(
                localProp(
                    "layover.signaling.url",
                    "wss://representatives-viewer-tomato-activities.trycloudflare.com"
                )
            )
        )
        buildConfigField(
            "String",
            "LAYOVER_STUN_URL",
            quoteForBuildConfig(localProp("layover.ice.stun.url", "stun:stun.l.google.com:19302"))
        )
        buildConfigField(
            "String",
            "LAYOVER_TURN_UDP_URL",
            quoteForBuildConfig(localProp("layover.ice.turn.udp.url", "turn:global.relay.metered.ca:443?transport=udp"))
        )
        buildConfigField(
            "String",
            "LAYOVER_TURN_TCP_URL",
            quoteForBuildConfig(localProp("layover.ice.turn.tcp.url", "turn:global.relay.metered.ca:443?transport=tcp"))
        )
        buildConfigField(
            "String",
            "LAYOVER_TURN_USERNAME",
            quoteForBuildConfig(localProp("layover.ice.turn.username", ""))
        )
        buildConfigField(
            "String",
            "LAYOVER_TURN_PASSWORD",
            quoteForBuildConfig(localProp("layover.ice.turn.password", ""))
        )
    }

    buildTypes {
        release {
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.okhttp)
    implementation(libs.stream.webrtc.android)
    implementation(libs.androidx.datastore.preferences)
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
