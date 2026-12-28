/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
@file:Suppress("UnstableApiUsage")

import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    id("com.osfans.trime.app-convention")
    id("com.osfans.trime.native-app-convention")
    id("com.osfans.trime.data-checksums")
    id("com.osfans.trime.native-cache-hash")
    id("com.osfans.trime.opencc-data")
    alias(libs.plugins.aboutlibraries)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlin.parcelize)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.osfans.trime"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
// 1. 定义签名配置
    signingConfigs {
        // 使用 findProperty 避免属性缺失时直接崩溃
        val keyPath = project.findProperty("signKeyFile") as? String

        if (!keyPath.isNullOrBlank()) {
            create("myCustomConfig") {
                storeFile = file(keyPath) // 关键：必须用 file() 包裹路径
                storePassword = project.findProperty("signKeyStorePwd") as? String
                keyAlias = project.findProperty("signKeyAlias") as? String
                keyPassword = project.findProperty("signKeyPwd") as? String
            }
        }
    }
    defaultConfig {
        applicationId = "com.nirenr.trime"
        minSdk = 21
        targetSdk = 35
        versionCode = 111
        versionName = "1.1.1"

        multiDexEnabled = true
        buildConfigField("String", "BUILDER", "\"${project.builder}\"")
        buildConfigField("long", "BUILD_TIMESTAMP", project.buildTimestamp)
        buildConfigField("String", "BUILD_COMMIT_HASH", "\"${project.buildCommitHash}\"")
        buildConfigField("String", "BUILD_GIT_REPO", "\"${project.buildGitRepo}\"")
        buildConfigField("String", "BUILD_VERSION_NAME", "\"${project.buildVersionName}\"")

        // --- 新增：注入 APP_KEY ---
        // ★★ 2026-10-09 本地定制（中文2 自编译版）★★
        // 原写法 buildConfigField("String", "API_KEY", appKey) 是**错的**：
        // buildConfigField 的类型参数只是「给 AGP 做校验用」，值会被**原样**塞进生成的
        // BuildConfig.java，String 类型必须自带引号。原样传入会生成
        //     public static final String API_ID = 6734879590;   ← javac: 整数太大
        //     public static final String API_KEY = vnqFSHaCCrutXCvr; ← javac: 找不到符号
        // 本文件上面 BUILDER / BUILD_COMMIT_HASH 那几行本来就是 `"\"${...}\""` 的写法，
        // 这里改成同款，保持一致。
        // （上游开发者是把引号写进自己的 gradle.properties 里的，所以没暴露这个问题。）
        var appKey = project.findProperty("API_KEY") as String
        buildConfigField("String", "API_KEY", "\"$appKey\"")
        var appId = project.findProperty("API_ID") as String
        buildConfigField("String", "API_ID", "\"$appId\"")
        // -------------------------
    }

    base {
        // https://www.norio.be/blog/archivesBaseName-removed-from-gradle9.html
        archivesName = "${defaultConfig.applicationId}-${defaultConfig.versionName}"
    }

    buildTypes {
        release {
            // ★ 2026-10-12：用户要求瘦身。实测官方 release 10.01MB vs 本地关 R8 后 14.79MB，
            //   差距 88% 来自 dex（官方 4.33MB 单 dex / 本地 15.16MB 双 dex），故改回上游默认。
            //   历史坑：2026-10-10 本机 JVM 跑 R8 崩过（hs_err EXCEPTION_ACCESS_VIOLATION、
            //   停在 :app:minifyReleaseWithR8、daemon 消失）→ 若再崩，先删 hs_err_pid*.log 重跑。
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // 2. 引用它
            signingConfig = signingConfigs.getByName("myCustomConfig")
            resValue("string", "trime_app_name", "@string/app_name_release")
        }
        debug {
            // 2. 引用它
            signingConfig = signingConfigs.getByName("myCustomConfig")
            resValue("string", "trime_app_name", "@string/app_name_debug")
        }
        all {
            // remove META-INF/version-control-info.textproto
            @Suppress("UnstableApiUsage")
            vcsInfo.include = false
        }
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
        // ★ 2026-11-03：设置菜单 Compose 化（参照 Xime）
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    kotlin {
        compilerOptions {
            // https://youtrack.jetbrains.com/issue/KT-55947
            jvmTarget.set(JvmTarget.JVM_11)
            // https://youtrack.jetbrains.com/issue/KT-73255/Change-defaulting-rule-for-annotations
            freeCompilerArgs.add("-Xannotation-default-target=param-property")
        }
    }

    // hack workaround lint gradle 8.0.2
    lint {
        checkReleaseBuilds = false
    }

    testOptions {
        unitTests.all {
            it.useJUnitPlatform()
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    packaging {
        resources {
            excludes +=
                setOf(
                    "/META-INF/*.version",
                    "/META-INF/*.kotlin_module", // cannot be excluded actually
                    "/META-INF/androidx/**",
                    "/DebugProbesKt.bin",
                    "/kotlin-tooling-metadata.json",
                )
        }
    }
}

kotlin {
    sourceSets.configureEach {
        kotlin.srcDir(layout.buildDirectory.dir("generated/ksp/$name/kotlin"))
    }
}

aboutLibraries {
    collect {
        configPath.set(file("licenses").takeIf { it.exists() })
        fetchRemoteLicense.set(false)
        fetchRemoteFunding.set(false)
        includePlatform.set(false)
    }
    export {
        excludeFields.set(
            setOf("generated", "developers", "organization", "scm", "funding", "content"),
        )
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

android.applicationVariants.all {
    val variantName = name.replaceFirstChar { it.uppercase() }
    tasks.findByName("generateDataChecksums")?.also {
        tasks.getByName("merge${variantName}Assets").dependsOn(it)
    }
}

dependencies {
    // Markwon 核心库（必须引入）
    implementation("io.noties.markwon:core:4.6.2")
    // 如果你后续需要渲染像常用的：删除线、表格、任务列表等扩展语法（可选）
    // implementation "io.noties.markwon:ext-strikethrough:4.6.2"
    // implementation "io.noties.markwon:ext-tables:4.6.2"
    // noopus 版 = 剔除了 classes.jar 里 com/vivo/speechsdk/module/opus/ 的同名 Opus 类，
    // 避免 dex 双 Opus 遮蔽我们手写的 JNI 封装（会导致 encode 编译正确但运行 NoSuchMethodError）
    implementation(files("libs/com.vivo.speechsdk.asr_tts_5.2.4.00_external_noopus.aar"))
    ksp(project(":codegen"))
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.jar", "*.aar"))))
    // 1.0.7 的 SvgBackgroundDrawable 需要 androidsvg（上游 tag 未声明该依赖，需自行补齐）
    implementation("com.caverock:androidsvg-aar:1.4")
    implementation(libs.kotlinx.coroutines)
    //implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.autofill)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.navigation.fragment)
    implementation(libs.androidx.navigation.ui)
    implementation(libs.androidx.paging.runtime.ktx)
    implementation(libs.androidx.preference)
    implementation(libs.androidx.recyclerview)
    //ksp(libs.androidx.room.compiler)
    //implementation(libs.androidx.room.runtime)
    //implementation(libs.androidx.room.ktx)
    //implementation(libs.androidx.room.paging)
    implementation(libs.androidx.viewpager2)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.flexbox)
    //implementation(libs.bravh)
    //implementation(libs.kaml)
    //implementation(libs.timber)
    //implementation(libs.xxpermissions)
    //ksp(libs.kotlin.inject.compiler)
    //implementation(libs.kotlin.inject.runtime)
    //implementation(libs.splitties.bitflags)
    //implementation(libs.splitties.systemservices)
    //implementation(libs.splitties.views.dsl)
    //implementation(libs.splitties.views.dsl.constraintlayout)
    //implementation(libs.splitties.views.dsl.coordinatorlayout)
    //implementation(libs.splitties.views.dsl.recyclerview)
    //implementation(libs.splitties.views.recyclerview)
    implementation(libs.aboutlibraries.core)
    //implementation(libs.iconics.core)
    //implementation(libs.community.material.typeface) {
    //    artifact { type = "aar" }
    //}
    implementation("com.squareup.okhttp3:okhttp:4.9.1")
    implementation("com.google.code.gson:gson:2.8.6")
    // ★ 2026-11-03：设置菜单 Compose 化（参照 Xime）
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    debugImplementation(libs.androidx.compose.ui.tooling)
    // Testing
    //testImplementation(libs.junit)
    //testImplementation(libs.kotest.runner.junit5)
    //testImplementation(libs.kotest.assertions.core)
    //androidTestImplementation(libs.junit)
}

configurations {
    all {
        // remove Baseline Profile Installer or whatever it is...
        exclude(group = "androidx.profileinstaller", module = "profileinstaller")
    }
}
