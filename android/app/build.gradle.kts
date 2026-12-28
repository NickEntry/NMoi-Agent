import java.io.File
import org.gradle.api.tasks.Sync
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// 第三方声明随每个产物走（D106）：在**签名之前**就把声明放进 assets/notices/。
// 目录是 Gradle 生成的，不提交副本——副本迟早和 THIRD-PARTY-NOTICES.md 漂移，
// 到时候"声明里写着"和"包里真正带的"就是两份东西了。
val repoRoot = rootProject.projectDir.parentFile
// 注意层级：`assets.srcDir(X)` 里的 X **就是** assets 根，所以文件必须放在 X/notices/ 下，
// 进包才是 assets/notices/…。第一版把它放到 X 根上，结果进包成了 assets/THIRD-PARTY-NOTICES.md
// ——闸当场报了"缺少 assets/notices/…"，这就是那道闸存在的理由。
// 模型快照随包走（D201 第三片）：资源更新页要读它，读不到就成了一条假路径。
// **不提交副本**：唯一一份在 `data/models.snapshot.json`（构建期由 scripts/fetch_models.py 刷新），
// 这里只是把它同步进 assets 的 `model-data/`，跟声明那一套同一个理由——副本迟早漂移。
val modelDataAssetsRoot = layout.buildDirectory.dir("generated/model-data-assets")
val syncModelData by tasks.registering(Sync::class) {
    from(repoRoot.resolve("data/models.snapshot.json")) { into("model-data") }
    into(modelDataAssetsRoot)
}

val noticesAssetsRoot = layout.buildDirectory.dir("generated/assets")
val syncNotices by tasks.registering(Sync::class) {
    from(repoRoot.resolve("THIRD-PARTY-NOTICES.md")) { into("notices") }
    from(repoRoot.resolve("LICENSES")) { into("notices/LICENSES") }
    // 本项目自己的 GPL-3.0-only 全文也要随包走（D128）：应用内「开源许可」把它排在第一行，
    // 用户拿到 APK 之后不该还需要上网才能读到自己的权利。
    from(repoRoot.resolve("LICENSE")) { into("notices") }
    into(noticesAssetsRoot)
}

// 固定签名（D170）。四样环境变量齐了就签名，缺任何一样就安静地退回 debug 签名。
//
// 为什么非要固定：Android 的 debug keystore 是**构建机自己生成**的，每个 CI runner 一把新钥匙，
// 于是两次构建出来的包签名不同——第二个包装不上去，只能先卸载（会话库、设置全丢）。
// 固定之后，以后每个包都能直接覆盖安装。
//
// 名字用 NMOI_*：CI 里那 4 个 secret 叫 ANDROID_*（见 docs/signing.md），注入时改名成这四个，
// 这样仓库里既不出现口令，也不会把 secret 名写死在两处。
val signingPath = System.getenv("NMOI_KEYSTORE_PATH")
val fixedSigning = !signingPath.isNullOrBlank() && File(signingPath).isFile

// 版本号是构建时可填的选项（D628）：CI 用 `-PversionName` / `-PversionCode` 传，
// 不传就是 1.0 / 1。平时不动这两个默认值，发版时由用户指定。
val versionNameOverride = (project.findProperty("versionName") as String?)?.takeIf { it.isNotBlank() }
val versionCodeOverride = (project.findProperty("versionCode") as String?)?.toIntOrNull()

android {
    // D116：namespace 就是 Kotlin 包名，全小写；applicationId 也用它，三者完全一致。
    // （以前 namespace 与 applicationId 故意大小写不同，结果 alias 类名按错的拼了就闪退。）
    namespace = "com.nmoi.agent"
    compileSdk = 34

    defaultConfig {
        // D116：applicationId 改成全小写 com.nmoi.agent，与 namespace / Kotlin 包名完全一致。
        // D102 原本写着"同一阶段内不许换"——这次是有意换的一次：两个名字大小写不同，
        // 只要有一处按错的那个拼（JNI 别名、深链、渠道配置……）就是运行期才炸。
        // 代价是换了一个装机身份：旧包必须卸载重装，数据全丢（现在是骨架阶段，库里本来没数据）。
        // **从此以后这个名字不能再动**（要动就得再卸载一次，还得处理老用户的迁移）。
        applicationId = "com.nmoi.agent"
        minSdk = 26
        targetSdk = 34
        versionCode = versionCodeOverride ?: 1
        versionName = versionNameOverride ?: "1.0"
        // 唱歌引擎（D637）：`ort` 走 load-dynamic，只认 arm64-v8a 的 libonnxruntime.so。
        // 不写这一行，AAR 自带的 x86 / x86_64 / armeabi-v7a 也会进包，白涨十几 MB。
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    // 声明进 assets/notices/（由上面的 syncNotices 生成）。assets 在合并阶段就进包，
    // 签名只是对最终 zip 盖章，所以"签名前打包"这件事在这里天然成立——
    // 真正要防的是"忘了放"和"放了个旧副本"，前者由这条 srcDir 保证，后者由不提交副本保证。
    sourceSets.getByName("main").assets.srcDir(noticesAssetsRoot)
    // 快照挂在另一个目录下（`model-data/models.snapshot.json`）：它跟"随包走的声明"
    // 不是一类东西，混在一个 assets 根里以后会越塞越多。
    sourceSets.getByName("main").assets.srcDir(modelDataAssetsRoot)

    // 隔离环境那三个预编译二进制（D166）。**不能放 `src/main/jniLibs/`**：那个目录被
    // `.gitignore` 忽略了（CI 的 `cargo ndk -o …/jniLibs` 会往里写 libnmoi_ffi.so），
    // 放进去等于提交一个空目录。所以单开一个目录再挂进 jniLibs——
    // 两边的产物在打包时合并，APK 里都是 `lib/arm64-v8a/`。
    sourceSets.getByName("main").jniLibs.srcDir("src/main/jniLibs-prebuilt")

    buildFeatures {
        compose = true
        // 骨架阶段没有 BuildConfig 需求；开着会随包带一份常量，关掉等真要用再开。
        buildConfig = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    signingConfigs {
        if (fixedSigning) {
            create("fixed") {
                storeFile = File(signingPath!!)
                storePassword = System.getenv("NMOI_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("NMOI_KEY_ALIAS")
                keyPassword = System.getenv("NMOI_KEY_PASSWORD")
            }
        }
    }

    // 单测里 `android.util.Log` 是桩：默认会抛 "Stub!"，于是任何经过 `NLog` 的代码都测不了。
    // 打开它之后桩返回默认值（0/null），日志调用变成空操作——测试要验的是文件与状态，
    // 不是日志。这**只影响单测**，产物里的行为一个字都不变。
    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    buildTypes {
        debug {
            // 不混淆：骨架阶段要能看懂堆栈，混淆留到 release 那一版再说。
            isMinifyEnabled = false
            // 有固定签名就用它（D170）。没有就走 AGP 的默认 debug key —— 那只适合本机随手试。
            signingConfig = if (fixedSigning) {
                signingConfigs.getByName("fixed")
            } else {
                signingConfigs.getByName("debug")
            }
        }
        release {
            // R8 开（D635）。规则在 `proguard-rules.pro`：JNI 那一层（`NativeBridge` 的
            // 类名与方法名就是 .so 里的符号名）必须整类保留，改名就是 UnsatisfiedLinkError。
            // 资源也缩（D638）：代码里没有按名字现查资源（`getIdentifier` 一个都没有），
            // 清单 / XML / Compose 引用到的资源会被 shrinker 留着，其余丢掉。
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // 非 debuggable（AGP 默认）。签名与 debug 用同一把（D628）：
            // 两个包同 applicationId 同签名，可以互相覆盖安装，真机上直接切 debug / release 对比性能。
            signingConfig = if (fixedSigning) {
                signingConfigs.getByName("fixed")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            // **必须是 true**（D166）：隔离环境那三个二进制要"落在 nativeLibraryDir 里"才跑得起来。
            // Android 10（targetSdk 29+）起，App 私有目录里的文件**不许 exec**（W^X）——
            // 真机上就是那句 `Cannot run program "…/files/envir/bin/proot": error=13, Permission denied`。
            // 只有 APK 里 `lib/<abi>/` 下的东西会被装到可执行的 nativeLibraryDir，而安装器
            // **只按 `.so` 后缀**挑文件、不检查内容，所以三个二进制就按 lib*.so 的名字放进去。
            // 代价：这 13 MB 的 libnmoi_ffi.so 也会被解出来（多占一份设备存储），换来的是整个隔离环境能跑。
            useLegacyPackaging = true
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // Compose 用 BOM 管版本，下面这些不许写版本号。
    implementation(platform("androidx.compose:compose-bom:2024.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.2")
    // 显式声明 androidx.core（跟协程那条同一个理由）：`WindowCompat` 在这里，
    // 状态栏图标深浅要靠它。现在编得过只是因为它被 activity-compose 顺带拖进来了。
    implementation("androidx.core:core-ktx:1.13.1")
    // 显式声明协程：`Dispatchers.IO` 现在只靠 Compose 的传递依赖能编过，
    // 哪天上游把这条依赖挪走，编译会在一个很奇怪的地方断掉。
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // 唱歌引擎（D637）：Rust 侧的 `ort` 用 load-dynamic，运行时 dlopen 这个 AAR 带进来的
    // `lib/arm64-v8a/libonnxruntime.so`。版本必须与 `ort-sys` 的 ONNXRUNTIME_VERSION 对齐
    // （`ort 2.0.0-rc.9` ↔ ONNX Runtime 1.20.0；rc.10 要 1.22.0）。
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // 纯逻辑的单测（JVM，不需要设备）。JUnit 还留着：下一个纯逻辑件（预设四态、
    // 占位符校验之类）照样只能靠它在本机钉边界——真机撞出来的错法往往不显眼。
    testImplementation("junit:junit:4.13.2")
    // JVM 单测里 `org.json` 是 android.jar 的桩（方法返回默认值/空对象）：草稿读写
    // 要测 JSON 就得有一份真实现。只在单测 classpath 里，产物不带它（D598）。
    testImplementation("org.json:json:20231013")

    // 注意：这一版还没有 JNI。会话列表来自写死的占位数据（见 ui/PlaceholderData.kt），
    // 接 Rust 核心走 crates/jni + cargo-ndk，是下一步的事。
}

// 打包前必须先把声明同步出来：preBuild 是所有 assemble 变体的公共前置。
tasks.named("preBuild") {
    dependsOn(syncNotices)
    dependsOn(syncModelData)
}
