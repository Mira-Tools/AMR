# AMR

明日方舟专用的 Android Mod 管理器。

## 功能

- 通过 Root、Porter、Shizuku 或 Sui 读写游戏资源
- 在部位页点未选版本的「与使用中对比」，直接查看当前版本和候选版本。支持上下并列、透明度叠图、双指同步缩放和差异高亮。点「定位」可跳到差异处。可匹配的单页小人能在同一姿势和图集间切换。版本对比读取未增强的原始贴图，结果不会触发选择或删除。
- 图片、模型和音频不必先打包成 AB。先连接游戏并下载对应资源，再从文件选择器多选，或导入文件夹、压缩包。AMR 按文件名在游戏资源清单里找到对应的原版，写进一份本地快照，之后和导入的 AB 一样按部位使用。含 AB 的包仍把图片当封面。
  - PNG 用游戏里贴图或精灵图的名称命名，干员立绘、小人、动态立绘、剧情立绘和 CG、名片、主页背景、敌人都可以。干员图片支持 `illust_char_003_kalts_2.png`、`build_char_…`、`front_char_…`、`back_char_…`，`#`、`@` 和 `_` 等价，半身图的 `b` 后缀单独匹配。同目录的 `[alpha]`、`[alphe]` 或 `_alpha` 遮罩取红通道，也识别旧版 `干员ID__texture_服装ID[alpha].png`。精灵图尺寸不同但比例一致时会缩放到原尺寸。
  - 改过的骨骼连同图集和各页图片一起导入，会成为一个新的模型版本：`.atlas` 加同名 `.skel`（或 JSON 骨骼），图片按图集里写的页名放在同一文件夹。页数可以比原版多。战斗小人正反面同名，文件名加 `front_`、`back_`，或分别放进 `front`、`back` 文件夹。骨骼须为 Spine 3.8。
  - 音频支持 WAV、OGG、MP3。语音按编号命名（`CN_001.wav` 或 `001.wav`），放进以干员 ID 或名称命名的文件夹，也识别 PC 包里的 `mod.ini`。手机上装了几种语音时会问用于哪几种；为没有安装的语言做的语音包，可以改用到已安装的语言。音乐和音效按游戏里的文件名对应。
  - UABE / UABEA 的 `.emip` 按里面记录的文件路径和资源 ID 套用。
  - 一个名称在游戏里有多处时，先看所在文件夹，仍不能确定就询问；太多时提示放进对应名称的文件夹。
- 散图快照应用时只移植已确认的贴图及配套透明通道。游戏更新后会重新验证目标。一个目录的同包贴图归为一个 MOD，存储空间需要计入快照大小。
- 可导入 Android AB 和 Windows 贴图 MOD。跨平台仅移植能定位到相同游戏资源的贴图，保留 Android 的材质、脚本、骨骼与图集。Windows 的 DXT1、DXT5、BC4、BC5 和 BC7 会转换成游戏自己使用的 ASTC，MOD 里已是 Android 格式的贴图原样保留。分部位应用会再次核对两端的资源归属。修改骨骼或重排图集的 PC 包、无法唯一匹配的贴图、超出内存预算的转换会报错，原包留在库里。
- 替换了贴图的立绘完整显示。游戏按原图的轮廓裁切精灵图，AMR 会让精灵图显示整张新贴图，任意同比例尺寸都可以。MOD 自带改过的精灵图时以作者的为准。
- 「设置 → 资源高清化」默认开启，用 AI 模型把使用中的 MOD 贴图放大到最多 2 倍，最长边不超过 4096。MOD 先按原贴图生效，高清贴图在后台逐张生成，关闭游戏后自动写入。可选「质量」和「快速」两种模型。关闭总开关会撤销游戏内高清并保留使用中的 MOD。可在角色页、部位页和资源包页单独关闭，总开关或角色开关重新打开时，原先关闭的部位依然关闭。
- 「处理更多贴图」可把范围扩大到收藏的干员、有 MOD 的干员或全部游戏贴图，开始前列出文件数、占用空间和预计时间，默认只在充电时进行，可随时停止，已完成的保留。手机较热时会暂停片刻。
- 生成过的高清贴图按内容保存，游戏更新、切换 MOD 和预览时直接复用。占用上限和清理在「资源高清化」页。存储空间不足时 MOD 照常写入，只是不带高清贴图。
- 「高清前后」对照同一张贴图的原图和高清结果，已写入时读取游戏里的实际文件。还没生成的可以在这里直接生成当前这一张，会显示进度。可直接预览未启用的 MOD，不会因此改变选择。图标、头像等按像素使用的贴图、没有记录尺寸的图集、共享遮罩和已经足够大的贴图保持原样。
- 导入 zip、7z、rar、tar（含 gz、xz、zst、bz2）、文件夹或 `.ab`，导入时可改名。分卷（`.7z.001`、`.part1.rar`、`.r00`、`.z01`）一次选中全部即可，扫描和文件夹会自动找齐；藏在图片或视频后面的压缩包也能识别。压缩包直接从原位置读取，不先复制，边解压边导入，空间不够时会先说明还差多少。
- 每个 `.ab` 自动按部位拆开，一个部位的一个版本是一个 MOD，按干员和内容类型（原皮、皮肤、动态立绘、语音等）归类；语音、名片、界面、音频等不能拆的整个存为一个版本。导入完会问一次要不要全部用上
- 在「剧情」里按主线章节、活动、集成战略和干员密录查看 CG 与立绘。几个剧情共用的资源切换前可查看关联剧情。没有可靠名称的资源保留原文件名。
- 导入记录：每次导入单独成组，导错了可以整批删除。导入时选择「保留新增」换下的旧版列在页面下方，可以放回或删除
- 导入、应用和恢复随时可以停止，按钮在进度对话框、底部进度条和通知里。应用会先写完当前文件，已完成的保留，没轮到的选择恢复原状
- 游戏更新后，全部文件恢复完成时自动清理旧版本的原文件备份，每个文件保留的份数可在设置里改
- 导入大整合包时进度对话框可以收起，进度留在实况通知和首页右上角
- 干员和剧情详情按部位列出。原皮分为各精英阶段立绘、战斗小人和基建小人；皮肤按名称归组，同一套皮肤的动态立绘即使在另一个 AB 也排在一起；剧情图集按图片列出。语音等没有部位的文件按文件列出。
- 点开一个部位，可以逐个预览游戏原版和每个 MOD 的版本，立绘可缩放和全屏，小人和动态立绘可播放各个动作。点「使用」立即生效，选「游戏原版」单独还原这个部位。每个部位最多使用一个版本，换一个就替下原来的，其他部位不受影响。
- 游戏里有的部位不管有没有 MOD 都会列出，没有的标「暂无 MOD」，点进去可以看游戏原版：干员是各套立绘、小人和剧情立绘，剧情是它用到的 CG、背景和立绘。剧情背景单独成组，章节 CG 按「章节-序号」命名。
- 操作进行中不会弹出询问（未改动的 MOD、游戏里没有的文件等），同一时间只显示一个询问。删除 MOD 时先从游戏文件里取出再删除，两步在同一次操作里完成。
- 「分类」页点标题切换干员、剧情、名片、界面主题、音乐音效和其他。每个分类默认只列有 MOD 的，切到「全部」会列出游戏里这一类的所有对象，剧情也一样；没有 MOD 的标「暂无 MOD」，点进去看游戏原版。预备干员和剧情里借用的小队成员归在干员里。
- 干员列表和干员搜索结果按 MOD 数量从多到少排列。数量相同时，累计点击次数多的干员排在前面。次数只在本机记录，重启后保留。
- 名片、主题、背景、敌人、音乐等对象显示游戏里的名称，取不到时显示去掉 `[uc]` 标记的文件名。
- 列表的筛选在一行里：左边是「有 MOD / 全部 / 使用中」，右边的菜单按另一种分法筛选——干员按职业，剧情按主线、活动等类型，名片、界面、音乐音效等按文件种类（音效分为剧情、敌人、干员、活动等）。
- 干员和剧情的页面顶部有「游戏内资源」，打开后是游戏里现在的样子（使用中的 MOD 也算在内），名片等单个文件的页面也有。名片的图片先按主图、长版、短版、竖图分，再在图片下方选第几张。
- 图集 MOD 的封面优先用它实际改动的图，详情也从这张图开始并标出改动过的图；剧情列表的封面取这个剧情自己的图。名片的图片按主图、长版、短版和竖图命名。
- 部位索引和列表缩略图按需读取并缓存。合成时按游戏当前资源检查容器、平台、对象类型和依赖，保留其他对象及新版新增的资源。共用改动对象的部位存为一个版本，一起切换，页面上会注明。无法安全对应的文件会跳过并提示。
- 游戏更新后自动修复：以新版资源包为底重新应用 MOD，更新新增的内容会保留
- 编辑 MOD 时可左右滑动查看大图，点星标设为封面，点叉号移除，也可批量添加图片。长按部位页和列表里的版本可以刷新、编辑或删除，刷新时保留自选图片
- 在卡片和全屏预览中左右滑动，先切换精英阶段、视角或表情，到头再切换外层标签。放大后单指拖动图片
- 全屏预览带着卡片上的各级标签：立绘、视角这类在上方，表情和动作在下方，可直接点选；左右滑动时页面跟手翻动。动作、表情这类很多的选项排成一行横向滚动，末尾的按钮展开全部，选中后收起。
- 内置 AB 预览器：MOD、游戏内某个干员的资源和任意 `.ab` 文件都能直接查看——播放动态立绘（含登场与半身像）和战斗、基建小人的各个动作，查看立绘、剧情立绘的表情差分和其他贴图，播放语音与音乐；只读取，不复制文件
- 中英文界面，支持实况通知、预测性返回和快捷设置磁贴

## 下载与要求

在 [Releases](../../releases) 下载 APK。

- Android 12 及以上
- 具备 Root 权限，或已启用 Porter、Shizuku、Sui 中的一种
- 支持官服、B 服、国际服、日服、韩服和繁中服

### 更新 AMR

打开应用会自动检查新版，也可以在「设置」中手动检查。看到新版后，点「更新并重启」才会下载安装。AMR 会校验安装包和签名，保留设置及 MOD。若系统要求确认，请按系统提示操作。若系统限制自动重启，点更新完成通知或重新打开 AMR 即可。

升级后首次打开会列出上次使用以来的改动。旧版没有版本记录时，AMR 会参考本机操作日志，无法确定旧版本时只显示本次改动。「设置 → 关于 → 近期更新」可离线回看最近五版。

### 连接与授权

- [Porter](https://github.com/d4rken-org/porter/releases) 启动服务后，在 AMR 的「连接与授权」点「授权并使用 Porter」。AMR 通过原生 SDK 连接，无需安装 Porter Compatibility。
- [Shizuku](https://github.com/thedjchi/Shizuku/releases) 可通过无线调试或 Root 启动。已启用 [Sui](https://github.com/XiaoTong6666/Sui/releases) 的设备使用同一个入口，AMR 会自动识别 Sui，并显示实际的 root 或 shell 身份。
- 「自动选择」优先复用上次成功的方式。点某个方式的「使用」会固定该方式，重新开启「自动选择」即可恢复自动切换。

## 构建

```shell
./gradlew :app:assembleRelease
```

高清化的引擎和模型来自 [Arknights-Mod-Tools](https://github.com/Mira-Tools/Arknights-Mod-Tools)，放在子模块 `vendor/arknights-tools`。只需要它的 `native/upscale` 和 `vendor/ncnn`：

```shell
git submodule update --init vendor/arknights-tools
git -C vendor/arknights-tools submodule update --init --recursive vendor/ncnn
```

也可以用 `-Pamr.tools=<目录>` 指向另一份检出。引擎由 SDK 里的 CMake 和 NDK 编译。没有引擎时调试版仍可构建，高清化显示为不可用；正式版会拒绝打包。

`native/` 是 Rust 库，内含 ASTC 编解码、各种贴图格式的读取和 UnityFS 的多线程压缩，构建需要 Rust 的 `aarch64-linux-android` 目标。`-Pamr.native` 会为本机编译同一个库，让测试走手机上的代码：

```shell
./gradlew :unity:test :app:testDebugUnitTest -Pamr.native
./gradlew :unity:test -Pamr.native -Pamr.originals=<未修改的 Android 资源包目录>
```

签名配置从 `local.properties` 或环境变量读取，共四项：`AMR_KEYSTORE_PATH`、`AMR_KEYSTORE_PASSWORD`、`AMR_KEY_ALIAS`、`AMR_KEY_PASSWORD`。

界面可以不装到手机上直接在电脑上预览：`preview` 模块用 Compose Desktop 渲染同一套界面代码，数据是示例数据。

```shell
./gradlew :preview:run
./gradlew :preview:run --args="shots build/shots sheets"
```

第一条打开一个手机大小的窗口（F1 切换语言，F2 切换深浅色，F3 切换场景，Esc 返回）；第二条把各页面渲染成截图，加 `dark`、`en`、`noglass` 可换主题、语言和关闭玻璃效果。

发版时修改 `app/build.gradle.kts` 中的 `versionName`，同步更新 [English](docs/updates/en.md)、[简体中文](docs/updates/zh.md) 和 [繁體中文](docs/updates/zh-Hant.md)。各文件按版本从新到旧保留最近五版。每条改动写一句话，合并同类小改动。

用 `node tools/release-notes.cjs X.Y.Z` 预览本版说明。推送 `vX.Y.Z` 标签后，GitHub Actions 会构建、签名并发布。Release 只列出本版改动，先英文再简体中文，中间用分隔线隔开，底部链接到各语言的更新历史。

### 低内存回归

`app/src/debug` 的 `DynamicImportProbe` 在 Android 上运行真实的导入、预览和应用代码。它在新建的测试目录里模拟游戏文件访问，对照原包检查应用结果、重复应用和还原。测试入口只编进调试包。

用一台独立测试模拟器，准备与其 ABI 一致的 `libamr_native.so`、调试 APK 和三个输入文件。将 MOD 的原始 AB 放入 `dynamic.zip`，用 `original.ab` 保存未修改的游戏原包，`index.json` 保留对应版本的 `versionId` 和仅含该文件的 `abInfos`（`name`、`abSize`、`md5`）。资源文件只存放在本地。确保测试进程的 ART 堆上限是 256 MiB，入口会在运行前检查。

在模拟器 shell 中，工作目录包含只读的 `debug.apk`、`lib/libamr_native.so` 和存放输入文件的 `case` 目录时，可执行

```sh
CLASSPATH="$PWD/debug.apk" LD_LIBRARY_PATH="$PWD/lib" app_process64 \
  -Djava.library.path="$PWD/lib" /system/bin org.qaqrevival.amr.DynamicImportProbe \
  "$PWD/debug.apk" "$PWD/case" 0
```

末尾数字是额外预留的堆内存量，单位为 MiB。每个阶段报告耗时、Java 堆采样峰值、结束用量和原生堆采样峰值。抽样间隔目标为 2 ms，极短的峰值可能漏采。预览检查会绘制快照和 60 帧动画。应用时保留打开的预览，应用后的独立回读另计为 `verify`。测试不会启动游戏或修改游戏目录。

### MOD 库的存放

库在 `Android/data/org.qaqrevival.amr/files/library`，按「分类 / 对象 / 部位 / 版本」分文件夹，没有部位的省掉部位一层：

```
operators/char_002_amiya/art-char_002_amiya_2/<版本>/
albums/avg_img_20_0/cg-20_i06/<版本>/
namecards/nc_as2024_dreamer/<版本>/
```

分类有 `operators`、`npcs`、`albums`、`pictures`、`namecards`、`interface`、`audio`、`other`。每个版本的文件夹里是 `version.json`、它自己的 AB 和 `previews/`。拆出来的 AB 只含这个部位的全部对象，套到游戏文件上的结果与用原来的整个 AB 只取这个部位相同。

旧版的库在升级后第一次打开时自动整理，中途被关掉下次接着做。能直接归位的文件只移动不复制；要拆成几个版本的原 AB 留一份备份，「设置 → 旧 MOD 库备份」显示占用，可以恢复旧库或删除备份。原来启用的选择会带过来，同一部位启用过几个的，留下当时显示的那个。

### 设备资源索引

AMR 从所选客户端的资源清单、游戏 APK 和下载目录读取剧情脚本与数据表，按服务器缓存引用和名称。切回应用、检查游戏更新或在设置里同步时，只有改变的包需要读取。脚本包内按内容摘要复用未变化的条目。游戏尚未下载完整时沿用上次成功的索引，首次读取前使用内置数据。已有 MOD 通过游戏路径和资源 ID 重新关联，无需重新导入或重绘预览。

### 更新内置备用名称

剧情关联来自 [ArknightsGameData](https://github.com/Kengxxiao/ArknightsGameData) 国服的剧情回顾、集成战略和剧情脚本。用 `python tools/update_resources.py <zh_CN/gamedata 目录>` 生成内置索引，同时更新音乐、敌人、主页背景、主题和名片名称。旧版 CG 图集的纹理 ID 对照保存在 `tools/story_atlases.json`，取自 Android 资源包的 `BundleInspector.summarize` 结果。仅当全部改动对象都能对应到图片时，才按具体图片缩小剧情范围。

### 用游戏资源测试

单元测试默认不需要游戏文件，用到真实资源的会跳过。`-Pamr.samples=<Android AB 目录>` 打开散图、模型、`.emip` 和整次导入的测试，`-Pamr.bundles=<StreamingAssets/AB/Windows 目录>` 打开音频的测试，`-Pamr.nativeTest=<动态库>` 让解压走 `native` 在电脑上编译出的库（`cargo build --release`）

### 更新 Windows 原版贴图索引

使用未修改的 Windows 游戏资源执行 `./gradlew :unity:stockIndex "-Pamr.pc=<StreamingAssets/AB/Windows 目录>"`。生成的 `stock_pc.bin` 只保存资源标识和压缩载荷的摘要。使用 `python tools/update_png_index.py pc.jsonl` 从 QAQR 原版扫描记录生成 `stock_png.bin`，记录格式见脚本。两份索引都不包含图片。未知来源仅按相同尺寸下完全一致的像素判定等价，压缩误差也可能被保留。导入去重仍按目标路径和完整文件摘要判断。已有 MOD 可通过「刷新」重新检查。

## 声明

AMR 是社区工具，与鹰角网络无关，不提供任何游戏资源。修改游戏文件有风险，后果请自行承担。

还原游戏音频用到的 Vorbis 头表转换自 [python-fsb5](https://github.com/HearthSim/python-fsb5)（MIT）。BC 贴图解码使用 [bcdec_rs](https://github.com/ScanMountGoat/image_dds)（MIT），ETC 使用 [texture2ddecoder](https://github.com/UniversalGameExtraction/texture2ddecoder)（MIT / Apache-2.0），ASTC 编解码使用 [astc-encoder](https://github.com/ARM-software/astc-encoder)（Apache-2.0）。高清化引擎使用 [ncnn](https://github.com/Tencent/ncnn)（BSD-3-Clause），模型来源见工具仓库。Spine 骨骼读取与播放为按格式自行实现。

解压 7z、LZMA、XZ 使用 [sevenz-rust2](https://github.com/hasenbanck/sevenz-rust) 与 [lzma-rust2](https://github.com/hasenbanck/lzma-rust2)（Apache-2.0），Zstandard 使用 [ruzstd](https://github.com/KillingSpark/zstd-rs)（MIT）。`.emip` 的格式参考 [UABEA](https://github.com/nesrak1/UABEA)（MIT）。

[MIT](LICENSE)
