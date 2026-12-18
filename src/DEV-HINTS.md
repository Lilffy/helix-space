# Helix Space 灰色提示登记表（DEV-HINTS）

Wind 2026-11-02 定：界面里的灰色说明文字多数是开发期给自己看的，日后给别人用时
偏啰嗦。**先不删**，统一登记在此，将来一次性清理。清理机制已就位：这类元素
统一带 `dev-hint` 类，届时给 `<body>` 加 `no-dev-hints` 即可整体隐藏（CSS 规则
已在 app.css 中），再逐条删代码。

**新约定**：以后新增任何灰色说明/提示文字，必须带 `dev-hint` 类并登记到本表。

## A 类 · 开发进度 / 路线图（最该删，纯开发信息）

| 提示 | 位置 |
|---|---|
| 英语角「点读」卡说明（…识别管线接入中） | 英语角插件（app.js EnglishCornerPlugin） |
| 英语角「每日练习」卡说明（推送投递方式还没定…） | 英语角插件 |
| 副屏 PDF 加载后的只读说明条（…点交换钮换到主屏） | renderSecondDoc 尾注（已打标） |
| 笔迹转录未上线说明（Handwriting transcription comes next…） | app.js 圈问 T 预览（v0.40 起，原 OCR 笔迹卡同条迁移） |

## B 类 · 操作说明（用户上手后即冗余）

| 提示 | 位置 |
|---|---|
| 分屏选择窗分隔行「Second note (read-only, swappable with main)」 | secondPicker（已打标） |
| 页面设置小字「Template & spacing: this page only · Paper: whole notebook」 | index.html .pop-note（已打标） |
| 公式编辑器入口说明（把光标放进公式里点…） | app.js 公式相关弹窗 |
| MD 改文本弹窗的排版警告（改完保存会立即重新排版…） | mdTextEditModal |
| MD 追加页弹窗说明（把 Markdown 内容粘贴到这里…） | app.js 追加 MD 页弹窗 |
| 设置里 AI 接口的直连说明（Requests go straight to…） | AI 设置弹窗 |
| B 站外壳首页一行小字（Open in built-in player · Parts & UP spaces） | index.html .bili-home-hint（已打标） |
| 浏览器起始页底部小字（Use the button at the bottom right…） | browser-home.html .hint（已打标） |
| 函数绘图插件说明（Plot up to 6 curves…参数滑杆/隐式方程） | Graph Plotter 插件（app.js PlotterPlugin） |
| 公式编辑器线性输入说明（Linear input: type as written…） | openTexEditor 线性模式行（v1.7.0，已打标） |

## C 类 · 状态行（信息量低，可考虑收进图标/悬浮提示）

| 提示 | 位置 |
|---|---|
| AI 输入框下方上下文行（Context: … / Strong context off: …） | index.html #ai-note（已打标） |
| AI 面板顶部上下文状态行（强/弱上下文切换时的说明） | app.js aiSend / syncAiNote |
| 图库空状态说明（Browser screenshots are saved here） | 图库视图 |

## D 类 · 空状态（建议保留，不算啰嗦）

No Q&A yet / No other notes yet / No saved words yet / No notebooks yet /
英语角「单词本」卡的空状态文案等——属于正常产品空状态，清理时默认保留，
除非 Wind 另行指定。
- [B] Telepic 发送方面板配对说明「Both devices on the same Wi-Fi…」（.ec-card-note.dev-hint，telepic 插件 render）
- [B] Telepic 接收方收件箱说明「Insert adds each photo as a full page…」（.ec-card-note.dev-hint，telepic 插件 render）
- [C] Telepic 面板底部事件行 .tp-log（最近 5 条发送/接收/配对事件）
- [B] Library 枢纽 Plugins 分区说明「Plugins also live beside a document in split view…」（.ec-card-note.dev-hint，renderHub）
- [D] Library 枢纽 Agent files 空状态「Nothing here yet…」（.tor-empty，renderHub）
- [B] PPT 转换进度窗简化说明「Slides are rendered on-device into a real PDF with a text layer. Charts, SmartArt and animations are simplified.」（importPptx 弹窗内灰字，保真边界提示）
- [B] Bilibili 插件卡说明（.ec-card-note.dev-hint，BilibiliPlugin render：未播放时是功能说明、播放中显示当前视频与进度）
- [B] File export 页签底部说明（.ec-card-note.dev-hint，renderHub exports 分支：Tap a file to share it…）
- [D] File export 空状态（.tor-empty，renderHub exports 分支：Nothing exported yet…）
- [D] 新建弹窗导入区空状态「No files chosen yet. Multi-select is fine…」（app.js renderPendingFiles，v0.69.0 首登、v0.74.0 已按转化网络落地改文案）
- [D] 文件树浮层空状态（.tree-empty.dev-hint，v1.8.0：文件夹无文件「Empty」/最近为空「Nothing yet」/未开文档时大纲「No document open」；v1.8.7 增：树内搜索无结果「No matches」）——正常产品空状态，清理时默认保留
- [D] 文件夹首页标签空状态「No files in this folder yet」（#home-empty.empty-hint.dev-hint，v1.8.0）——正常产品空状态，清理时默认保留
- [B] 标记模式顶部提示条（#mark-hint.dev-hint，v1.8.45：Mark mode: tap any control to capture it…）
- [D] 链接选择器文件搜索无结果「No files match.」（openLinkPicker 内 p.dev-hint，v1.8.76）——正常产品空状态，清理时默认保留
- [B] Section B 插件面板说明「Paste an English article (800–1500 words works best)…」（.ec-card-note.dev-hint，SectionBPlugin render，v1.8.80）
- [B] Vocabulary 插件面板说明「Words scanned with the Tap & Read pen collect here. The built-in ECDICT dictionary gives a default meaning…」（.ec-card-note.dev-hint，VocabularyPlugin render，v1.8.95，v1.8.107 改文案）
- [D] Vocabulary 空状态「No saved words yet. Tap a word in Tap & Read to save it.」（.ec-card-note.dev-hint，VocabularyPlugin render，v1.8.95）——正常产品空状态，清理时默认保留
- [B] 点读确认条提示「Tap words to mark · Vocabulary adds the marked」（.vocab-hint.dev-hint，#vocab-bar，v1.8.95，v1.8.108 改文案）
- [A] 设置弹窗原生书写对比开关说明「Compare stylus feel: Native draws directly on an Android overlay…」（#ink-eng-seg 下方 p.dev-hint，openSettings，v1.8.128）
- [B] 设置抽屉 Helix_Work 系统目录说明「无损镜像到系统根目录：文件夹 1:1 对应，改过的 PDF 保留原文件并生成可见 .pdf.helix 批注文件，现有数据库保留不删除。」（.hx-work-note.dev-hint，openSettings，v1.8.228）
