# Karman（卡门线）设计系统规范

> 提炼自 Helix（v1.8.195 基线），可直接作为独立设计规范文档复制到其他 Web / Hybrid / 桌面端项目中复用。

---

## 1. 核心美学哲学（4 条铁律）

1. **「光」与「物」严格分离**
   - **炫彩是「光」**：柔和五站光谱只用于**包线、轨道、主按钮描边、选中环**，绝不拿来做常规按钮或卡片的大面积填充。
   - **白 / 冰是「物」**：界面面体永远克制、零色偏（中性灰白或冰透玻璃），不染青蓝、不发黄发暖。
2. **四档白层级 + `#FFFFFF` 是稀缺资源**
   - 大面积白面**不用 `#FFFFFF`**，而是通过 **槽灰 → 壳白 → 纸白** 的微差拉出物理高低层次。
   - `#FFFFFF` 只留给「受光位置」：浮起按钮的表面、1px 顶部亮丝、底部汇光、正文内容纸面。
3. **玻璃感 = 亮度编排，禁用灰线**
   - 通透感来自 **闭合纯白亮丝（亮度沿圈：顶 `0.95` → 中 `0.52` → 底 `0.35`）+ 极低雾感渐变 + 贴身中性软影**。
   - **严禁**任何生硬的灰色边框、银框、交界灰线（例如 `border: 1px solid #ccc`）。
4. **四级状态语言（一眼分清主次）**
   - **未选 / 容器底槽**：素面沉降（槽灰 `--k-track`）。
   - **已选（n 选 1）**：白身 + 顶亮丝 + 微阴影浮起（**绝不用黑底**）。
   - **主动作（每个面板/弹窗唯一）**：白身 + 五站炫彩包线。
   - **取消 / 弱次要**：幽灵态（无底无框，只留灰字）。

---

## 2. 基础 Design Tokens（CSS 变量）

直接复制到新项目全局样式的 `:root` 中即可使用：

```css
:root {
  /* 1. 三档核心中性白（零色偏） */
  --k-track: #efeff2;   /* 槽灰：分段器外槽 / 滑杆底槽 / 双层按钮托盘 / 画布底板 */
  --k-shell: #f8f8f8;   /* 壳白：弹窗 / 面板 / 侧栏 / 常规卡片容器 */
  --k-paper: #ffffff;   /* 纸白：受光浮起按钮 / 滑块 / 亮丝 / 内容纸面 */

  /* 2. 文字与图标（去纯黑，用极深暖炭灰） */
  --k-ink:    #1c1917;  /* 主文字 / 激活图标 */
  --k-ink-2:  #57534e;  /* 次级文字 / 常规图标 */
  --k-muted:  #78716c;  /* 未选中文字 / 占位说明 */
  --k-danger: #dc2626;  /* 危险操作（删除/清空） */

  /* 3. 卡门线标志性「光」：柔和五站炫彩光谱（各站向白掺约 62% 降饱和） */
  --k-spectrum: linear-gradient(
    135deg,
    #fddeef 0%,
    #fef6d3 28%,
    #c8f6e4 52%,
    #d6e9fe 76%,
    #e9e3fd 100%
  );

  /* 4. 玻璃白三段面渐变（无托盘的独立白胶囊） */
  --k-glass-white: linear-gradient(180deg, #fbfbfb 0%, #f8f8f8 55%, #f4f4f4 100%);

  /* 5. 母贝材质（仅限极少数特色圆泡/徽章，常规平面控件禁用） */
  --k-pearl-base: linear-gradient(180deg, #fefdf9 0%, #faf6ee 55%, #f5efe4 100%);

  /* 6. 圆角与弹簧阻尼动效 */
  --k-radius-pill: 999px;
  --k-radius-card: 12px;
  --k-radius-panel: 18px;
  --k-ease: cubic-bezier(.22, 1, .36, 1);
}
```

### 配套暗夜皮肤参考：Terminus（端点星）

结构代码完全不变，只需在 `html[data-skin="dark"]` 覆写变量与亮丝透明度：

| 语义角色 | Karman（浅色） | Terminus（暗夜微靛炭夜） |
| :--- | :--- | :--- |
| 底槽 `--k-track` | `#efeff2` | `#0c0f17` |
| 壳面 `--k-shell` | `#f8f8f8` | `#151926` |
| 浮起件 / 滑块 | `#ffffff` | `#232a40` |
| 主文字 `--k-ink` | `#1c1917` | `#e8edf8` |
| 次级文字 `--k-muted` | `#78716c` | `#94a3b8` |
| 五站炫彩 `--k-spectrum` | `#fddeef → #fef6d3 → #c8f6e4 → #d6e9fe → #e9e3fd` | `#6f86e8 → #b07ce8 → #e689a6 → #e8be82 → #72c7c2` |
| 顶部亮丝 | `rgba(255, 255, 255, .95)` | `rgba(220, 234, 255, .24)` |

---

## 3. 核心按钮 / 胶囊 / 控件完整 CSS 配方

### 3.1 双层胶囊按钮（常规动作主力）

> 视觉特征：纯白浮起胶囊 + 外圈 `3px` 槽灰托盘，无需额外包裹 DOM。

```css
.k-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  padding: 7px 14px;              /* 小号：5px 11px；圆形图标钮：34×34px + padding:0 */
  border: none;
  border-radius: var(--k-radius-pill);
  font-size: 13px;
  font-weight: 500;
  color: var(--k-ink);
  background: var(--k-paper);
  cursor: pointer;
  box-shadow:
    0 1.5px 5px rgba(28, 25, 23, .11),   /* 贴身中性软影 */
    0 0 0 0.5px rgba(28, 25, 23, .05),   /* 极细发丝轮廓 */
    0 0 0 3px var(--k-track);            /* 外层槽灰托盘 */
  transition: transform .12s var(--k-ease), background .14s ease, box-shadow .14s ease;
}

.k-btn:active {
  transform: scale(.97);
  background: var(--k-track);
}

.k-btn.danger {
  color: var(--k-danger);
  font-weight: 600;
}

.k-btn:disabled {
  opacity: .45;
  pointer-events: none;
}
```

### 3.2 主动作炫彩包线胶囊（每面板唯一）

> 视觉特征：纯白内芯 + `1.8px` 柔和五站炫彩边框，用双层 `background-clip` 实现，兼容任意圆角。

```css
.k-btn-primary {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  padding: 8px 16px;
  border: 1.8px solid transparent;
  border-radius: var(--k-radius-pill);
  font-size: 13.5px;
  font-weight: 600;
  color: var(--k-ink);
  background:
    linear-gradient(var(--k-paper), var(--k-paper)) padding-box,
    var(--k-spectrum) border-box;
  box-shadow: 0 1.5px 5px rgba(28, 25, 23, .10);
  cursor: pointer;
  transition: transform .12s var(--k-ease);
}

.k-btn-primary:active {
  transform: scale(.97);
}
```

### 3.3 幽灵次要按钮（取消 / 弱操作）

```css
.k-btn-ghost {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  padding: 7px 14px;
  border: none;
  border-radius: var(--k-radius-pill);
  font-size: 13px;
  font-weight: 500;
  color: var(--k-muted);
  background: transparent;
  cursor: pointer;
}

.k-btn-ghost:active {
  background: var(--k-track);
  color: var(--k-ink);
}
```

### 3.4 双层分段器胶囊（n 选 1 / 图标动作组）

> 视觉特征：外层 `3px` 内边距槽灰托盘 + 内层纯白浮起滑块（可配合 `.k-seg-ind` 实现弹簧滑动过渡）。

```css
.k-seg {
  position: relative;
  display: inline-flex;
  align-items: center;
  padding: 3px;
  gap: 2px;
  border-radius: var(--k-radius-pill);
  background: var(--k-track);
  box-sizing: border-box;
}

.k-seg > button {
  position: relative;
  z-index: 1;
  padding: 5px 12px;              /* 图标组可改为 width:34px; height:30px; padding:0 */
  border: none;
  border-radius: var(--k-radius-pill);
  background: transparent;
  font-size: 12.5px;
  font-weight: 500;
  color: var(--k-muted);
  cursor: pointer;
  transition: color .15s ease, background .15s ease, box-shadow .15s ease;
}

.k-seg > button.active {
  background: var(--k-paper);
  color: var(--k-ink);
  font-weight: 600;
  box-shadow:
    0 1.5px 5px rgba(28, 25, 23, .11),
    0 0 0 0.5px rgba(28, 25, 23, .04);
}

/* 可选：弹簧滑动指示胶囊（由 JS 动态设置 left/transform 与 width） */
.k-seg > .k-seg-ind {
  position: absolute;
  top: 3px;
  bottom: 3px;
  left: 0;
  z-index: 0;
  border-radius: var(--k-radius-pill);
  background: var(--k-paper);
  pointer-events: none;
  box-shadow:
    0 1.5px 5px rgba(28, 25, 23, .11),
    0 0 0 0.5px rgba(28, 25, 23, .05);
  transition: transform 220ms var(--k-ease), width 220ms var(--k-ease);
  will-change: transform, width;
}
.k-seg.has-ind > button.active {
  background: transparent;
  box-shadow: none;
}
```

### 3.5 双层胶囊滑动条（Slider）

> 视觉特征：`12px` 槽灰托盘 + 内嵌 `8px` 纯白填充进度条（通过行内变量 `--p: 50%` 驱动）+ `16px` 纯白浮起圆柄。

```css
.k-slider {
  -webkit-appearance: none;
  appearance: none;
  width: 100%;
  height: 12px;
  padding: 2px;
  box-sizing: border-box;
  border-radius: var(--k-radius-pill);
  background:
    linear-gradient(90deg, var(--k-paper) 0 var(--p, 0%), transparent var(--p, 0%)) content-box,
    var(--k-track);
  outline: none;
  cursor: pointer;
}

.k-slider::-webkit-slider-runnable-track {
  height: 8px;
  border-radius: var(--k-radius-pill);
  background: transparent;
}

.k-slider::-webkit-slider-thumb {
  -webkit-appearance: none;
  appearance: none;
  width: 16px;
  height: 16px;
  margin-top: -4px;
  border-radius: 50%;
  background: var(--k-paper);
  border: 0.5px solid rgba(28, 25, 23, .08);
  box-shadow:
    0 1.5px 5px rgba(28, 25, 23, .22),
    inset 0 1px 0 rgba(255, 255, 255, .95);
}
```

### 3.6 冰透光学玻璃悬浮长胶囊（工具栏 / 常驻栏 / 浮层条）

> 按信息可读性分两档：**高透冰晶版**适合悬浮工具栏和侧边常驻栏；**白雾浮条版**适合带文字的悬浮操作条、Toast、弹出菜单。

```css
/* A. 冰晶高透悬浮栏（横向工具栏 height:42px / 竖向常驻栏 width:42px） */
.k-glass-bar {
  display: inline-flex;
  align-items: center;
  height: 42px;
  padding: 4px 10px;
  gap: 6px;
  border-radius: var(--k-radius-pill);
  background: linear-gradient(180deg, rgba(255,255,255,.14), rgba(242,248,255,.06));
  border: 1px solid rgba(255,255,255,.78);
  -webkit-backdrop-filter: blur(12px) saturate(190%) brightness(1.06);
  backdrop-filter: blur(12px) saturate(190%) brightness(1.06);
  box-shadow:
    inset 0 1px 1px rgba(255,255,255,.95),      /* 顶部纯白亮丝 */
    inset 0 -1px 1px rgba(220,238,255,.45),     /* 底部柔回光 */
    0 6px 20px rgba(15,23,42,.06),              /* 扩散环境影 */
    0 1px 2px rgba(15,23,42,.03);               /* 贴身接触影 */
}

/* B. 悬浮操作条 / 气泡标签（文字可读性优先） */
.k-glass-pill {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 6px 14px;
  border-radius: var(--k-radius-pill);
  background: linear-gradient(180deg, rgba(255,255,255,.86), rgba(244,245,249,.76));
  border: 1px solid rgba(255,255,255,.92);
  -webkit-backdrop-filter: blur(10px) saturate(140%);
  backdrop-filter: blur(10px) saturate(140%);
  box-shadow:
    inset 0 1px 0 rgba(255,255,255,.95),
    0 8px 22px rgba(24,24,27,.14),
    0 1.5px 4px rgba(24,24,27,.08);
}

/* C. 悬浮卡片面板（如侧边文件树 / 抽屉面板） */
.k-glass-panel {
  border-radius: var(--k-radius-panel);
  background: linear-gradient(180deg, rgba(255,255,255,.64), rgba(248,249,252,.54));
  border: 1px solid rgba(255,255,255,.80);
  -webkit-backdrop-filter: blur(22px) saturate(180%) brightness(1.02);
  backdrop-filter: blur(22px) saturate(180%) brightness(1.02);
  box-shadow:
    inset 0 1px 0 rgba(255,255,255,.94),
    0 14px 36px rgba(15,23,42,.11),
    0 2px 6px rgba(15,23,42,.05);
}
```

### 3.7 卡片 / 缩略图选中炫彩包线

> 用柔和五站炫彩边框 + 外侧微晕替代传统生硬黑框或蓝色焦点框。

```css
.k-card-selected {
  border: 2.6px solid transparent;
  border-radius: var(--k-radius-card);
  background:
    linear-gradient(var(--k-paper), var(--k-paper)) padding-box,
    var(--k-spectrum) border-box;
  box-shadow:
    0 6px 18px rgba(15, 23, 42, .12),
    0 0 0 3px rgba(233, 227, 253, .45),
    inset 0 0 0 1px rgba(255, 255, 255, .92);
}
```

### 3.8 胶囊输入框

```css
.k-input {
  width: 100%;
  box-sizing: border-box;
  padding: 9px 14px;
  border: none;
  border-radius: var(--k-radius-pill);
  background: var(--k-track);
  color: var(--k-ink);
  font-size: 13.5px;
  outline: none;
}

.k-input:focus {
  background: var(--k-paper);
  box-shadow:
    0 1.5px 6px rgba(28, 25, 23, .08),
    0 0 0 2px var(--k-track);
}
```

---

## 4. 图标、排版与微交互规范

- **线性矢量图标**：统一使用 SVG，不用 emoji 或字符充当图标；线宽统一 `1.8px`（小号 `15px` 图标可用 `1.6px`），端点 `stroke-linecap="round" stroke-linejoin="round"`。
- **折角图标**：保留外轮廓圆角，折角位置斜切，不画内侧翻页折线。
- **常用尺寸速查**：
  - 悬浮工具栏高度 / 常驻栏宽度：`42px`
  - 常规圆形图标钮：`34×34px`（内图标 `18~19px`）
  - 紧凑开关圆形钮：`28×28px`（内图标 `15px`）
  - 胶囊内边距：主按钮 `8px 16px`、常规按钮 `7px 14px`、紧凑按钮 `5px 11px`
- **微交互反馈**：
  - 按下微缩：`transform: scale(.97)`（`120ms`）
  - 非法输入轻抖（如非法色号粘贴）：`260ms` 水平轻抖（`0 → -5px → +5px → -3px → 0`）
  - 抽屉展开：`170ms cubic-bezier(.22, 1, .36, 1)`，从 `opacity: 0; translateY(-4px) scale(.985)` 展开

---

## 5. 移植到新项目的避坑清单

1. **性能红线**：`backdrop-filter: blur(10~22px)` 只给小面积悬浮组件（工具栏、药丸、浮层卡片）使用；大面积滚动列表、内容底板保持实色 `--k-shell` / `--k-track`，避免高刷屏（120Hz）掉帧。
2. **炫彩克制**：不要把 `--k-spectrum` 用作常规按钮背景或大卡片底色；同一屏内炫彩包线只出现在「当前焦点 / 唯一主动作 / 装饰边缘」，否则会立刻显得花哨廉价。
3. **动态 SVG 渐变 ID 必须唯一**：如果用内联 SVG 绘制炫彩渐变描边，动态渲染多个实例时必须给 `<linearGradient id="...">` 拼上唯一序号，避免隐藏 DOM 中的同名渐变导致整页描边消失。
4. **不要往中性白里加色偏**：玻璃白 `#FBFBFB → #F4F4F4` 必须保持 R=G=B 零色偏；带暖黄或带青灰的底色在小尺寸胶囊上会显得发脏。
