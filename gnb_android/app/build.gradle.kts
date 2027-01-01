import groovy.json.JsonSlurper
import java.util.Properties
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Version labels describe the selected release inputs, not a separate mobile updater.
val releaseInputs = JsonSlurper().parseText(
    providers.fileContents(rootProject.layout.projectDirectory.file("../release-inputs.json")).asText.get()
) as Map<*, *>
val componentVersions = releaseInputs["components"] as Map<*, *>

// ── 版本号：发版由 CI/脚本用 -PverName= / -PverCode= 注入，日常构建走默认值 ──
// versionCode 单调递增、不可回退（Android 用新包覆盖旧包的唯一依据）。
val verName: String = (findProperty("verName") as String?)
    ?: System.getenv("MYNET_ANDROID_VERSION_NAME")
    ?: (releaseInputs["version"] as String)
val verCode: Int = ((findProperty("verCode") as String?)
    ?: System.getenv("MYNET_ANDROID_VERSION_CODE")
    ?: (releaseInputs["build"] as Number).toString()).toInt()

require(verCode in (releaseInputs["build"] as Number).toInt()..2100000000) {
    "Android versionCode cannot precede the locked build or exceed 2100000000"
}

// ── 签名材料不入库：由发版机上的 keystore.properties 提供 ──
//   MYNET_ANDROID_KEYSTORE_PROPS=/opt/mynet-club/secrets/android/keystore.properties
// 缺省路径按发版机约定（/opt/mynet-club/{mynet_android,secrets}）。
// 文件不存在时 release 构建「可以构建但未签名」，发布脚本会直接拒绝，避免误发调试包。
val keystorePropsFile: File = System.getenv("MYNET_ANDROID_KEYSTORE_PROPS")
    ?.let { File(it) }
    ?: File(rootProject.projectDir.parentFile.parentFile, "secrets/android/keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.isFile) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}
val hasReleaseKey: Boolean = keystoreProps.getProperty("storeFile")?.isNotBlank() == true
val keystoreStoreFile: File? = keystoreProps.getProperty("storeFile")?.let { File(it) }

android {
    namespace = "club.mynet.gnb"
    compileSdk = 35

    buildFeatures { buildConfig = true }
    defaultConfig {
        applicationId = "club.mynet.gnb"
        minSdk = 26
        targetSdk = 35
        versionCode = verCode
        versionName = verName
        val buildId = releaseInputs["release_build"] as String
        require(buildId.matches(Regex("[0-9a-f]{8}")))
        val releaseBuild = if (verName == releaseInputs["version"]) buildId else "dev"
        buildConfigField("String", "RELEASE_BUILD", "\"$releaseBuild\"")
        resValue("string", "mynet_product_name",
            if (verName == releaseInputs["version"]) releaseInputs["display_name"] as String else "MyNet v$verName")
        for (key in listOf("agent", "gnb", "gnb_protocol", "utc")) {
            val locked = componentVersions[key] as String
            require(locked.matches(Regex("""[0-9]+[.][0-9]+[.][0-9]+(-[a-zA-Z0-9.-]+)?""")))
            val value = if (key == "utc" && System.getenv("MYNET_UTC_ROOT").isNullOrBlank()) "未嵌入" else locked
            resValue("string", "mynet_version_$key", value)
        }

        ndk {
            abiFilters += "arm64-v8a"
        }

        externalNativeBuild {
            cmake {
                cFlags += listOf("-DGNB_ANDROID_BUILD=1")
                val gnbRoot = System.getenv("MYNET_GNB_ROOT")
                    ?: providers.exec {
                        commandLine("sh", rootProject.file("../scripts/pinned_gnb.sh"))
                    }.standardOutput.asText.get().trim()
                // rsync -a can replace headers with older mtimes. Include the
                // worker queue ABI in the native build key for every object.
                val queue = file("$gnbRoot/src/gnb_worker_queue_data.h")
                val queueHash = MessageDigest.getInstance("SHA-256")
                    .digest(queue.readBytes()).joinToString("") { "%02x".format(it) }
                cFlags += "-DMYNET_QUEUE_ABI_$queueHash=1"
                val utcRoot = System.getenv("MYNET_UTC_ROOT").orEmpty()
                arguments += "-DMYNET_UTC_ROOT=$utcRoot"
                arguments += listOf("-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON", "-DMYNET_GNB_ROOT=$gnbRoot")
            }
        }
    }

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = keystoreStoreFile
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasReleaseKey) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation(files("libs/zxing-core-3.5.3.jar"))
}
