-- ★ 2026-12-03 抄官方 0.9.5「液体玻璃 · 银灰」的配色与底图，改写成本 fork 兼容版。
--
-- 背景：官方 liquid_glass_silver 靠 liquid_glass=true 加一整套 glass_* 参数
-- （glass_refraction/glass_bevel/glass_ior/glass_press_depth/glass_highlight/
--  glass_softness/glass_rest_inset/glass_preview/glass_items/glass_item/
--  glass_panel_styles/glass_dynamic/...）由 LiquidGlassFrameLayout（667 行，
--  依赖 Android 12 的 RuntimeShader）渲染，本 fork 没有这套渲染管线，
--  那些字段写进来只会被忽略。所以这里只抄「配色 + 底图 + 圆角/留白」这一层，
--  用 fork 已有的 半透明键帽 + 细白边框 + 极淡阴影 去逼近玻璃的浮起感。
--  所有字段都对齐本 fork 现有 theme/light/main.lua 的写法，避免未知字段。
--
-- 底图来源：官方 0.9.5 release 的
--   styles/liquid_glass_silver/images/{lens_keyboard,lens_bar}.png
-- 已拷入 assets/themes/default/images/（fork 不支持 style 目录内的 images/ 子目录）。

name = "液体玻璃 · 银灰"
author = "nirenr"
version = "1.0"
description = "按官方 0.9.5 液体玻璃银灰配色改写（fork 兼容字段）"

-- 全局背景：官方 0xFFF2F4F8（冷调浅灰白）
background = 0xFFF2F4F8

-- 键盘
keyboard = {
    height = 240,
    -- 官方用厚透镜键盘底图
    background = "lens_keyboard.png",
}

-- 默认按键样式
key = {
    -- 正文：官方 0xFF343C48（深灰蓝）
    text_color = 0xFF343C48,
    text_size = 20,
    -- 官方 0x10FFFFFF（6% 白）配玻璃折射；fork 无折射，提到 16% 才看得出键面
    background = 0x28FFFFFF,
    corner_radius = 12,
    -- 细白边模拟玻璃的实体轮廓
    stroke_color = 0x59FFFFFF,
    stroke_width = 1,
    -- 官方 elevation = 0，靠玻璃内阴影做层次；fork 用极淡外阴影替代
    elevation = 1,
    shadow_color = 0x14000000,
    long_click_time = 1000,
    repeat_click_time = 200,
}
-- 官方 glass_rest_inset=0.9 + margins=0：贴边、增大可见键面
key.margins = {
    left = 0,
    top = 0,
    right = 0,
    bottom = 0,
}
key.hint = {
    show = true,
    -- 官方 hint text_color = 0xFF596474, text_size = 9
    text_color = 0xFF596474,
    text_size = 9,
}
key.long_click = {
    show = true,
    text_color = 0xFF596474,
    text_size = 9,
    vibration_enabled = true,
}
key.pressed = {
    scale_x = 1.0,
    scale_y = 1.0,
    -- 官方 pressed.background = 0x18FFFFFF（9% 白）
    background = 0x33FFFFFF,
    text_color = 0xFF343C48,
    hint = { text_color = 0xFF343C48 },
    long_click = { text_color = 0xFF343C48 },
}
-- 按键向上预览（官方 preview.glass_preview=true，fork 用普通半透明背景）
key.preview = {
    width = 64,
    height = 64,
    scale_x = 1.5,
    scale_y = 1.35,
    text_color = 0xFF343C48,
    text_size = 28,
    background = 0xE8F2F4F8,
    corner_radius = 16,
    stroke_color = 0x66FFFFFF,
    stroke_width = 1,
    elevation = 8,
    shadow_color = 0x33000000,
}

space = table.clone(key)
space.text_size = 16
space.corner_radius = 17
space.preview = nil

-- 回车：官方 enter.glass_tint=0.09 / background=0x18FFFFFF
enter = table.clone(key)
enter.text_size = 16
enter.background = 0x33FFFFFF
enter.pressed.background = 0x3DFFFFFF
enter.pressed.text_color = 0xFF343C48
enter.preview = nil

enter2 = table.clone(enter)
enter2.corner_radius = 22
enter2.preview = nil

-- 功能键：官方 functional.glass_tint=0.04
functional = table.clone(key)
functional.text_size = 16
functional.background = 0x1AFFFFFF
functional.preview = nil

-- 候选栏：官方 background = "lens_bar.png", elevation = 0, corner_radius = 14
candidate = {
    height = 50,
    background = "lens_bar.png",
    elevation = 0,
    shadow_color = 0x00000000,
    text_color = 0xFF343C48,
    text_size = 19,
}
candidate.pressed = {
    -- 官方 pressed.background = 0x24FFFFFF
    background = 0x33FFFFFF,
    text_color = 0xFF343C48,
    corner_radius = 14,
    ripple_color = 0x1A000000,
}
candidate.comment = {
    text_size = 10,
    text_color = 0xFF596474,
}
candidate.comment.pressed = {
    text_size = 10,
    text_color = 0xFF596474,
}
-- 栏底板只显示背景，普通项目透明（官方 barKey 思路）
candidate.key = {
    background = 0x00000000,
    text_color = 0xFF343C48,
    text_size = 16,
    corner_radius = 14,
    elevation = 0,
    shadow_color = 0x00000000,
    margins = { left = 3, top = 5, right = 3, bottom = 5 },
}
candidate.key.pressed = {
    scale_x = 1.0,
    scale_y = 1.0,
    background = 0x33FFFFFF,
    text_color = 0xFF343C48,
}

-- 候选面板：官方 expanded 保留普通背景（不接玻璃高亮策略）
candidate.expanded = {
    height = 50,
    background = 0xFFF2F4F8,
    text_color = 0xFF343C48,
    text_size = 19,
}
candidate.expanded.filter_bar = {
    gravity = "left",
    show = true,
}
candidate.expanded.tool_bar = {
    gravity = "right",
    keys = { "hide", "page_up", "page_down", "char_filter", "BackSpace" },
}
candidate.expanded.pressed = {
    -- 官方 expanded.pressed.background = 0xFFD2D8D7
    background = 0xFFD2D8D7,
    text_color = 0xFF343C48,
    ripple_color = 0x1A000000,
}
candidate.expanded.comment = {
    text_size = 10,
    text_color = 0xFF596474,
}
candidate.expanded.key = {
    text_color = 0xFF343C48,
    text_size = 16,
    background = 0x1AFFFFFF,
    corner_radius = 10,
    stroke_color = 0x33FFFFFF,
    stroke_width = 1,
    elevation = 1,
    shadow_color = 0x14000000,
}
candidate.expanded.key.pressed = {
    scale_x = 1.0,
    scale_y = 1.0,
    background = 0x33FFFFFF,
    text_color = 0xFF343C48,
}

-- 符号面板
symbol = table.clone(candidate.expanded)
symbol.key = table.clone(key)
symbol.key.text_size = 20
symbol.text = table.clone(key)
symbol.text.preview = nil
symbol.tab_bar = {
    gravity = "top",
    height = 40,
    background = 0x00000000,
    text_color = 0xFF343C48,
    indicator_color = 0xFF343C48,
}
symbol.tool_bar = {
    gravity = "right",
    keys = { "hide", "page_up", "page_down", "BackSpace" },
}

-- 剪贴板
clipboard = table.clone(candidate.expanded)
clipboard.item = table.clone(key)
clipboard.item.text_size = 14
clipboard.item.background = 0x14FFFFFF
clipboard.item.corner_radius = 10
clipboard.item.stroke_color = 0x33FFFFFF
clipboard.item.stroke_width = 1
clipboard.item.margins = { left = 2, top = 2, right = 2, bottom = 2 }
clipboard.item.padding = { left = 8, top = 10, right = 8, bottom = 10 }
clipboard.item.pressed = {
    scale_x = 1.0,
    scale_y = 1.0,
    background = 0x28FFFFFF,
    text_color = 0xFF343C48,
}
clipboard.item.preview = nil
clipboard.phrase = table.clone(clipboard.item)
clipboard.tab_bar = table.clone(symbol.tab_bar)

-- 工具栏
toolbar = table.clone(candidate)
toolbar.key = table.clone(key)
toolbar.key.background = 0x00000000
toolbar.key.text_size = 16
toolbar.key.corner_radius = 14
toolbar.key.margins = { left = 3, top = 5, right = 3, bottom = 5 }
toolbar.key.pressed = table.clone(key.pressed)
toolbar.key.preview = nil

-- 拼音栏（preedit）
preedit = {
    text_size = 18,
    text_color = 0xFF343C48,
    background = 0xFFF2F4F8,
}

height = keyboard.height + candidate.height