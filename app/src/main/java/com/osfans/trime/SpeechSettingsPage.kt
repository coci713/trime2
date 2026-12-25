/*
 * SPDX-FileCopyrightText: 2026 nirenr
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.osfans.trime

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.osfans.trime.util.Function

/**
 * 语音转文字设置页（2026-11-22，分组照豆包输入法「语音转文字」页）。
 *
 * <p>分组（2026-11-24 精简）：智能编辑（智能文字整理 + 连续语音两个开关）/ 口水词去除模式。
 * 用户要求去掉「分段方式」「标点展示」两组——没必要，按默认（智能标点 + 分段空行）走即可，
 * 底层 DoubaoRecognizer 仍读 voice_punc_type / voice_para_blank 的已存偏好，不写死。
 *
 * <p>★ 2026-11-22：分段方式、标点展示、口水词去除这三组**不是整理接口的参数** ——
 * 实测把 `show_punc_type` / `format_space_at_newline` 放进 text_organization 的
 * body 或 query，8 种组合输出完全一样（被忽略）。
 * 它们属于**语音识别请求**：豆包把这些键塞在 StartSession 的 `extra` 里
 * （见 DoubaoRecognizer.buildSessionPayload），由 ASR 在出字时就按这个口径处理。
 * 所以这三组选项改的是 ASR 请求，不是润色请求。
 *
 * <p>★ 2026-11-23：口径从豆包 1.5.6 的 `classes.dex` 反汇编逐条核对（不再靠猜）：
 * <ul>
 *   <li>标点：`VoiceInputSettingsFragment.b0` 里四项顺序 = 智能/空格/句末/全部，
 *       存 `voice_input_punctuation_setting` 0..3；ASR 侧映射为
 *       `show_punc_type`：**0(智能) → 4**，1/2/3 原样透传。</li>
 *   <li>分段：两项 → `voice_paragraph_keep_blank_line` Boolean（默认 true）→
 *       `format_space_at_newline` 以 int 1/0 送。</li>
 *   <li>口水词：两项「正常/激进」→ `voice_input_words_model_setting` 字符串
 *       `"normal"`/`"jump"` → ASR 侧只送 **`strong_ddc`（boolean）**，
 *       即 `"jump" == true`。（早先误用的 `enable_text_filter` 其实是
 *       「开了语音保存时固定写 false」的另一个开关，与口水词无关。）</li>
 * </ul>
 */
@Composable
internal fun SpeechSettingsPage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val pref = Function.getPref(ctx)

    Scaffold { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .statusBarsPadding(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 28.dp),
        ) {
            // 标题栏
            item {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回")
                    }
                    Text(
                        "语音转文字",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                }
            }

            // ── 智能文字整理 ────────────────────────────────────────────────
            // ★ 2026-11-24：去掉多余的「智能编辑」外层标题——这组本来就是智能文字整理本身。
            item { SectionHeader("智能文字整理") }
            item {
                SettingsCard {
                    var polish by remember {
                        mutableStateOf(Function.loadBoolean(ctx, "voice_auto_polish", true))
                    }
                    IconSwitchRow(
                        icon = Icons.Outlined.AutoFixHigh,
                        title = "智能文字整理",
                        summary = "自动排版、精炼表达、规范标点（语音键上滑润色 / 下滑撤销）",
                        checked = polish,
                        onCheckedChange = {
                            polish = it
                            Function.saveBoolean(ctx, "voice_auto_polish", it)
                        },
                    )
                }
            }

            // ── 股票名称校正（上屏前本地词库同音纠错）─────────────────────
            item { SectionHeader("股票名称校正") }
            item {
                SettingsCard {
                    var correct by remember {
                        mutableStateOf(Function.loadBoolean(ctx, "voice_stock_correct", true))
                    }
                    IconSwitchRow(
                        icon = Icons.Outlined.AutoFixHigh,
                        title = "A 股名称同音校正",
                        summary = "内置约 5200 只 A 股名称；豆包识别错股票名时自动纠正后上屏",
                        checked = correct,
                        onCheckedChange = {
                            correct = it
                            Function.saveBoolean(ctx, "voice_stock_correct", it)
                            TrimeService.getInstance()?.reloadVoiceDict()
                        },
                    )
                    RowDivider()
                    Text(
                        "自定义词：/sdcard/Documents/rime/voice_words.txt（标准词 = 误识词1, 误识词2）· 点击重载",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { TrimeService.getInstance()?.reloadVoiceDict() }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    )
                }
            }

            // ── 连续语音（独立一组，不归在智能文字整理里）──────────────────
            // 开关语义：关（默认）= 停顿 2 秒自动结束；开 = 一直收音，点语音键才结束。
            item { SectionHeader("连续语音") }
            item {
                SettingsCard {
                    var hold by remember {
                        mutableStateOf(Function.loadBoolean(ctx, "voice_hold_to_talk", false))
                    }
                    IconSwitchRow(
                        icon = Icons.Outlined.RecordVoiceOver,
                        title = "连续语音",
                        summary = "开启后一直收音，需点语音键结束；关闭时停顿 2 秒自动结束",
                        checked = hold,
                        onCheckedChange = {
                            hold = it
                            pref.edit()
                                .putBoolean("voice_hold_to_talk", it)
                                .putInt("voice_stop_secs", 2)
                                .apply()
                        },
                    )
                }
            }

            // ── 口水词去除模式 ──────────────────────────────────────────────
            item { SectionHeader("口水词去除模式") }
            item {
                SettingsCard {
                    // strong_ddc：存字符串 normal/jump（对齐豆包 voice_input_words_model_setting）。
                    // 老版本存的是 int 1/2，这里做一次兼容迁移，避免升级后读崩。
                    var oral by remember {
                        val v = pref.all["voice_oral_mode"]
                        mutableStateOf(
                            when {
                                v is String -> v
                                v is Int && v == 2 -> "jump"
                                else -> "normal"
                            }
                        )
                    }
                    RadioRow("正常模式", oral == "normal") {
                        pref.edit().putString("voice_oral_mode", "normal").apply(); oral = "normal"
                    }
                    RowDivider()
                    RadioRow("激进模式", oral == "jump") {
                        pref.edit().putString("voice_oral_mode", "jump").apply(); oral = "jump"
                    }
                }
            }
        }
    }
}

/** 单选行：标题 + 右侧 RadioButton，整行可点。 */
@Composable
private fun RadioRow(title: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            fontSize = 15.sp,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        RadioButton(selected = selected, onClick = onClick)
    }
}
