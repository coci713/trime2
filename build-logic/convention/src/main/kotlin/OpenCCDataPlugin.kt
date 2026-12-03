/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

import org.gradle.api.DefaultTask
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.Delete
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.kotlin.dsl.register

class OpenCCDataPlugin : Plugin<Project> {
    companion object {
        const val INSTALL_TASK = "installOpenCCData"
        const val CLEAN_TASK = "cleanOpenCCData"
    }

    private val Project.dataBaseDir
        get() = file("src/main/jni/OpenCC/data")

    private val Project.dataInstallDir
        get() = assetsDir.resolve("shared/opencc")

    override fun apply(target: Project) {
        registerInstallTask(target)
        registerCleanTask(target)
    }

    private fun registerInstallTask(project: Project) {
        val task =
            project.tasks.register<InstallOpenCCDataTask>(INSTALL_TASK) {
                inputDir.set(project.dataBaseDir)
                outputDir.set(project.dataInstallDir)
            }
        // make sure OpenCC data have been installed before generating data checksums
        project.tasks.getByName(DataChecksumsPlugin.TASK).dependsOn(task)
    }

    private fun registerCleanTask(project: Project) {
        project
            .tasks.register<Delete>(CLEAN_TASK) {
                delete(project.dataInstallDir)
            }.also {
                project.cleanTask.dependsOn(it)
            }
    }

    abstract class InstallOpenCCDataTask : DefaultTask() {
        // ★★ 2026-10-09 本地定制（中文2 自编译版）★★
        // 上游这个任务从 OpenCC 子模块（app/src/main/jni/OpenCC/data）拷原始词典，
        // 再用 python3 跑 merge.py / reverse.py 生成 TWPhrases 等派生词典。
        // 但：(1) 子模块在浅克隆里是空的；(2) Windows 上没有 python3；
        //      (3) app/src/main/assets/shared/ 那 10 个文件在上游是 **git 符号链接**
        //          （mode 120000），本机 core.symlinks=false ⇒ 被检出成「内容是相对路径」
        //          的 42 字节文本文件，直接打包会把 rime 数据全弄坏。
        // 对策：把官方 APK 里现成的 assets/shared/**（含 opencc/ 全量）抽出来放进源码目录，
        //       本任务在缺少真实数据子目录时直接跳过，产物与官方包字节一致。
        // 注意：@Optional 对「属性已赋值但目录不存在」的 @InputDirectory **不生效**
        //       （Gradle 仍会报 input_file_does_not_exist），所以目录本身必须存在
        //       （已建空的 app/src/main/jni/OpenCC/data/），跳过判定改看真实子目录。
        @get:Optional
        @get:PathSensitive(PathSensitivity.NAME_ONLY)
        @get:InputDirectory
        abstract val inputDir: DirectoryProperty

        @get:OutputDirectory
        abstract val outputDir: DirectoryProperty

        private val input by lazy { inputDir.get().asFile }

        private val output by lazy { outputDir.get().asFile }

        companion object {
            private val DICTS_RAW =
                arrayOf(
                    "STCharacters",
                    "STPhrases",
                    "TSCharacters",
                    "TSPhrases",
                    "TWVariants",
                    "TWVariantsRevPhrases",
                    "HKVariants",
                    "HKVariantsRevPhrases",
                    "JPVariants",
                    "JPShinjitaiCharacters",
                    "JPShinjitaiPhrases",
                )

            private val DICTS_GENERATED = arrayOf("TWPhrases", "TWPhrasesRev", "TWVariantsRev", "HKVariantsRev", "JPVariantsRev")
        }

        @TaskAction
        fun execute() {
            // ★ 本地定制：没有真实的 OpenCC 子模块数据（缺 dictionary/ 子目录）时直接跳过，
            //   assets/shared/opencc 已由本地预置，无需再生成。
            if (!input.resolve("dictionary").isDirectory) {
                logger.lifecycle("installOpenCCData: 跳过（${input.path} 无 dictionary/，使用预置的 assets/shared/opencc）")
                return
            }
            input.run {
                resolve("config")
                    .listFiles { f -> f.extension == "json" }
                    ?.forEach { f -> f.copyTo(output.resolve(f.name), overwrite = true) }

                val dictionary = resolve("dictionary")
                for (raw in DICTS_RAW) {
                    val basename = "$raw.txt"
                    dictionary.resolve(basename).copyTo(output.resolve(basename), overwrite = true)
                }

                val merge = resolve("scripts/merge.py").absolutePath
                val reverse = resolve("scripts/reverse.py").absolutePath

                fun merge(
                    sources: List<String>,
                    outputFilePath: String,
                ) {
                    project.providers.exec {
                        workingDir = output
                        commandLine = listOf("python3", merge) + sources + outputFilePath
                    }
                }

                fun reverse(
                    source: String,
                    outputFilePath: String,
                ) {
                    project.providers.exec {
                        workingDir = output
                        commandLine = listOf("python3", reverse, source, outputFilePath)
                    }
                }
                for (generated in DICTS_GENERATED) {
                    val outputFile = output.resolve("$generated.txt")
                    if (generated == "TWPhrases") {
                        val sources =
                            arrayOf("TWPhrasesIT", "TWPhrasesName", "TWPhrasesOther").map {
                                dictionary.resolve("$it.txt").absolutePath
                            }
                        merge(sources, outputFile.name)
                    } else {
                        val sourceName = generated.substringBefore("Rev")
                        val source =
                            if (sourceName == "TWPhrases") {
                                output
                            } else {
                                dictionary
                            }.resolve("$sourceName.txt")
                        reverse(source.absolutePath, outputFile.name)
                    }
                }
            }
        }
    }
}
