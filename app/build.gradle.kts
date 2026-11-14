import java.util.Properties

plugins {
    id("com.android.application")
}

// 签名信息从 local.properties 或环境变量读，不进版本库
val localProps = Properties()
val localPropsFile = rootProject.file("local.properties")
if (localPropsFile.exists()) {
    localPropsFile.inputStream().use { stream -> localProps.load(stream) }
}
val storePath: String? = localProps.getProperty("fmnet.storeFile") ?: System.getenv("FMNET_STORE_FILE")
val storePass: String? = localProps.getProperty("fmnet.storePassword") ?: System.getenv("FMNET_STORE_PASSWORD")
val keyAliasName: String? = localProps.getProperty("fmnet.keyAlias") ?: System.getenv("FMNET_KEY_ALIAS")
val keyPass: String? = localProps.getProperty("fmnet.keyPassword") ?: System.getenv("FMNET_KEY_PASSWORD")
val hasSigning = storePath != null && storePass != null && keyAliasName != null && keyPass != null

android {
    namespace = "io.github.eta.fmnet"
    compileSdk = 37

    defaultConfig {
        applicationId = "io.github.eta.fmnet"
        minSdk = 26
        targetSdk = 37
        versionCode = 3
        versionName = "1.1"
    }

    signingConfigs {
        if (hasSigning) {
            create("eta") {
                storeFile = rootProject.file(storePath!!)
                storePassword = storePass
                keyAlias = keyAliasName
                keyPassword = keyPass
            }
        }
    }

    buildTypes {
        getByName("debug") {
            if (hasSigning) signingConfig = signingConfigs.getByName("eta")
        }
        getByName("release") {
            isMinifyEnabled = false
            if (hasSigning) signingConfig = signingConfigs.getByName("eta")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += setOf(
            "META-INF/versions/**",
            "module-info.class",
            "META-INF/*.SF",
            "META-INF/*.DSA",
            "META-INF/*.RSA",
            "META-INF/LICENSE*",
            "META-INF/NOTICE*",
            "META-INF/DEPENDENCIES",
        )
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    val libs = rootProject.layout.projectDirectory.dir("libs")
    compileOnly(files(libs.file("xposed-stub.jar")))

    implementation("com.hierynomus:smbj:0.13.0")
    implementation("com.hierynomus:asn-one:0.6.0")
    implementation("net.engio:mbassador:1.3.0")
    implementation("org.slf4j:slf4j-api:2.0.9")
    implementation("org.bouncycastle:bcprov-jdk18on:1.75")
}
