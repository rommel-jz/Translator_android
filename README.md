# Translator_android（应用名：译盒）

一个**个人自用**的 Android 游戏翻译与工具应用（应用显示名「译盒」）：在手机上把游戏原文翻译为中文，输出可导入 MTool 的翻译文件；同时内置**压缩包解压**辅助功能，方便处理游戏压缩包；远期探索“直接生成中文版应用/游戏”。

> 仅个人自用，不对外发布、不分发汉化包。

## 一、我要做什么（需求说明）

### 核心目标

1. **生成 MTool 可导入的翻译文件（首要目标）**
   - 在手机上选择游戏原文文件（即 MTool 可导入/导出的那种格式）
   - 自动识别格式、提取待翻译文本
   - 调用翻译接口译为简体中文
   - 导出保持原结构的中文翻译文件，可直接导入 MTool 使用

2. **压缩包解压（辅助功能）**
   - 支持常见格式：`zip`、`rar`、`7z`，以及 `tar`、`gz`、`bz2`、`xz` 等
   - 支持**分卷压缩包**：如 `.part1.rar`、`.part2.rar`；`.7z.001`、`.7z.002`；`.zip.001` / `.z01` 等
   - 支持**加密压缩包**：弹窗输入密码后解压
   - **后台解压**：切到后台仍继续，通知栏显示进度，可取消
   - 操作方便：选择压缩包 → 选择输出目录 → 一键解压，自动检测同目录分卷
   - 密码辅助（可选）：输入密码；可尝试常用密码字典（仅用于自己有权限的压缩包）

3. **直接汉化应用/游戏，生成中文版（远期探索目标）**
   - 把一个应用/游戏的文本提取、翻译并回填，产出中文版应用或中文补丁
   - 优先级较低，先做可行性验证，见下文评估

### 翻译方式

- **主用**：DeepSeek API（`https://api.deepseek.com`，OpenAI 兼容接口，由使用者自己填写 API Key）
- **备用**：免费翻译服务或自建 LibreTranslate（作为可选回退，避开不稳定的非官方爬取接口）

### 输入与输出

| 项目 | 说明 |
|---|---|
| 翻译输入 | MTool 可导入/导出的翻译文件格式（以 JSON 键值对为主，**具体结构以实测样例为准**）；后续扩展 `txt`、`json`、`csv`、`xml`、`srt` 等常见文本格式 |
| 翻译输出 | 与输入结构一致的简体中文翻译文件，可直接导入 MTool |
| 解压输入 | 常见压缩格式及分卷压缩包、加密压缩包 |
| 解压输出 | 解压到用户选择的目录（SAF 目录或应用私有目录） |
| 运行环境 | Android 手机端，本地运行；API Key 仅保存在本机 |

## 二、可行性评估

### 1. 生成 MTool 可导入的翻译文件 —— ✅ 可行（高）

原理是“解析文本 → 保护占位符 → 批量翻译 → 原样回填”，手机端没有技术障碍：

- 文件选择：使用系统 SAF（Storage Access Framework），无需特殊存储权限
- 联网翻译：OkHttp 调用 DeepSeek API，自己填 Key 即可
- 格式处理：只要拿到一份 MTool 实际样例即可确定字段结构与转义规则

主要难点与应对：

| 难点 | 说明 | 应对 |
|---|---|---|
| MTool 文件格式 | 字段名、嵌套结构、转义方式需以样例为准 | 先收集 1~2 份 MTool 导出样例，做格式适配层；未确定前支持“读取→原样导出”验证 |
| 占位符与标签 | 文本中常有 `{name}`、`%s`、`\n`、颜色/控制符，误翻会破坏格式 | 发送前替换为占位标记，翻译后还原并校验 |
| 编码 | 日文游戏常见 Shift-JIS、GBK、UTF-16 | 解析时自动检测编码，导出保持原编码 |
| 长文本与限流 | 文件可能上千条 | 分批、并发控制、失败重试、缓存与断点续译 |
| 术语一致性 | 人名、道具名前后译法不统一 | 自定义术语表/词典强制替换 |
| 译文质量 | 游戏文本缺少上下文 | 支持术语表、提示词约束、人工校对后导出 |

结论：**核心目标在手机上可以完整实现**，风险主要是格式细节和译文质量，均可在迭代中解决。

### 2. 压缩包解压 —— ✅ 可行（高）

技术路线明确，手机端完全可做：

| 难点 | 说明 | 应对 |
|---|---|---|
| 格式覆盖 | 需要同时支持 zip / rar / 7z 及分卷、加密 | 首选集成 **7-Zip 原生命令行**（7zz / unrar 的 arm64 二进制，NDK/预编译），通过 JNI 或 `ProcessBuilder` 调用，格式最全且原生支持分卷和 AES 加密 |
| 不使用原生库的备选 | 纯 Java 组合：Zip4j（zip/分卷/加密）、Apache Commons Compress（7z/tar 等）、junrar（rar 支持有限） | 体积小、易集成，但 RAR5、加密 7z、分卷支持不完整，作为备选方案 |
| 后台解压 | Android 8+ 后台受限，长任务易被系统杀死 | 使用**前台服务（Foreground Service）+ 通知**显示进度并保持运行；申请通知权限、必要时提示关闭电池优化；可加 WakeLock |
| 输出目录 | Android 11+ 分区存储 | 通过 SAF `ACTION_OPEN_DOCUMENT_TREE` 授权输出目录；或解压到应用私有目录再让用户导出 |
| 分卷识别 | 各格式分卷命名不同 | 选中主分卷后自动检测同目录其余分卷，缺卷时明确提示 |
| 文件名编码 | 老 zip 常见 GBK 文件名乱码 | 自动检测/切换文件名编码 |
| 安全与空间 | 路径穿越（Zip Slip）、磁盘空间不足 | 解压前检查可用空间；校验输出路径不越出目标目录 |
| 密码破解 | 见下方单独评估 | 先支持手动输入密码；密码尝试作为可选实验功能 |

结论：**解压功能在手机上完全可实现**，推荐 7-Zip 原生方案，后台解压用前台服务。

### 3. 加密压缩包的密码破解 —— ⚠️ 有限可行（取决于加密算法与密码强度）

技术上是可行的，但**手机端实用性有限**：

- **ZipCrypto（传统 ZIP 加密）**：加密强度弱，已有已知明文攻击和快速校验方法，弱口令字典命中率高，手机端也可尝试
- **ZIP AES、7z（AES-256 + 高迭代 KDF）、RAR5（AES-256 + 高迭代 KDF）**：每次密码尝试计算量很大，手机 CPU 每秒能试的次数很低（通常每秒几十到几千次量级，视算法而定），且发热耗电
  - 短数字密码、常见弱密码字典：**有一定机会**
  - 字典/掩码之外的复杂长密码：**基本不可能**，枚举量随长度指数增长
- **GPU 加速**：手机上不现实（OpenCL/Vulkan 支持差），PC 上用 hashcat 才实用；可作为高级选项导出 hash 到 PC 处理
- **建议做法**：先手动输入 → 再试常用密码字典 → 再试有限范围的数字/字母掩码；设置尝试上限与超时
- **合规提醒**：密码尝试功能仅用于**自己拥有或已获授权**的压缩包（例如自己忘记密码）；破解他人加密文件可能涉及侵权或违法

结论：可做“输入密码 + 弱口令字典/掩码尝试”功能，但不能保证破解强加密的复杂密码。

### 4. 直接汉化应用/游戏，生成中文版 —— ⚠️ 部分可行（难度高）

取决于目标类型：

| 目标类型 | 手机端可行性 | 说明 |
|---|---|---|
| 普通原生 App，未加固，文本在 `resources.arsc` / `res/values` | 有限可行 | 需在手机端完成资源解析回填与重签名，工程量大、稳定性一般 |
| Ren'Py / RPG Maker 等引擎游戏 | 部分可行 | 文本多为明文脚本，可做专用解析器；但可能需替换中文字体防止乱码 |
| Unity / Cocos / Unreal 游戏 | 很难 | 文本常位于二进制资源或打包文件中，需针对引擎逆向解析 |
| 加固、资源混淆、服务端下发文本的应用 | 基本不可行 | 资源被壳保护或文本不在本地 |
| 重打包副作用 | 通用风险 | 签名改变可能导致校验失败、闪退、无法更新或无法使用原登录/支付功能 |

结论：**“任意应用一键生成中文版”在手机上不现实**；可先做特定格式/引擎的有限适配，或采用“手机端提取翻译 + PC 端重打包”的协同方案。

### 5. 总体结论

- 第一阶段专注 **MTool 翻译文件生成**，手机上完全可行，能解决主要需求
- **压缩包解压**作为辅助功能一并实现，手机端可行，注意后台服务于存储权限适配
- 直接汉化应用作为远期探索，先不阻塞主线

## 三、技术方案（初步）

- 语言与框架：Kotlin + Jetpack Compose
- 构建：Gradle；minSdk 建议 26+（待定）
- 文件访问：SAF（文件选择 + 目录授权）
- 网络：OkHttp；DeepSeek OpenAI 兼容 Chat Completions 接口
- 本地保存：DataStore / EncryptedSharedPreferences 存 API Key；译文缓存用于断点续译
- 解压引擎（实际采用纯 Java 方案）：Zip4j（ZIP，支持加密）、Apache Commons Compress（7Z/TAR/GZ/BZ2/XZ）、junrar（RAR）；分卷统一按文件名识别并拼接成临时文件后解压
- ZIP 解析会先核对中央目录，再按压缩方法、加密和分卷情况选择解码器。支持 MP4 等文件后附带 ZIP 的情况，可根据中央目录修正偏移。
- 后台任务：前台服务（通知显示进度/取消），大文件解压加 WakeLock
- 处理流程：

```text
【翻译】选择文件 → 识别格式与编码 → 解析文本条目
        → 占位符保护 → 分批调用翻译接口
        → 译文缓存/重试 → 占位符还原与校验
        → 按原结构导出 MTool 可导入文件

【解压】选择压缩包（或分卷主卷）→ 自动识别格式/分卷
        → 有密码则输入或尝试弱口令 → 选择输出目录
        → 前台服务后台解压（进度/取消）→ 完成后通知并打开目录
```

- 代码结构预留“格式适配器”抽象层：每种翻译格式/引擎、每种压缩格式各一个适配器，方便扩展

## 四、路线图

- [ ] **M1 可行性验证**：拿到 MTool 导出样例，完成读取并原样导出，确认字段结构与编码；同时验证 7-Zip 原生二进制在手机上的解压（zip/rar/7z/分卷/加密）
- [ ] **M2 最小可用**：选择文件 → DeepSeek 翻译 → 导出 MTool 可导入的中文文件
- [x] **M3 解压功能（当前 v0.21.1）**：多格式解压、分卷识别、密码输入、后台解压通知与进度、可调整大小的悬浮窗进度、暂停/继续解压、默认文件夹、内置文件浏览器与基础文件管理
- [x] **M3.6 自动更新（v0.8）**：启动时自动检查 `update.json`，发现新版本自动下载（GitHub 直连 + 国内镜像回退）并调起系统安装器
- [ ] **M3.5 解压增强（持续）**：RAR5/特殊压缩包适配、文件名编码（GBK）处理、弱口令字典（已实现基础版）
- [ ] **M4 体验完善**：翻译分批并发、失败重试、断点续译、缓存、术语表、占位符保护；解压弱口令字典扩展/编码处理
- [ ] **M5 扩展**：支持更多输入格式、免费翻译接口回退
- [ ] **M6（可选）**：特定引擎/应用的直接汉化探索

## 五、待确认事项

1. **提供一份 MTool 导出的原文和译文样例文件**（用于确定格式与字段结构，这是 M1 的前提）
2. 主要翻译的游戏类型/引擎是什么（如 RPG Maker、Ren'Py、Unity 等）
3. DeepSeek API Key 由自己手动填写即可，是否还需要其他翻译接口作为备用
4. 解压功能的密码尝试：已实现基础弱口令尝试（内置英文/数字/中文词典 + 少量变形 + 纯数字/短小写字母穷举）；是否需要更完整的字典（如外部导入、掩码、年份/日期规则）
5. “直接生成中文版应用”是必须实现，还是先专注翻译文件与解压、后续再评估

## 六、风险与限制

- 翻译接口的可用性与费用由使用者自行承担；非官方免费接口不稳定，不建议依赖
- MTool 及游戏引擎格式可能随版本变化，需要样例校准
- 压缩格式与加密算法持续演进，原生库需保持更新；RAR 解压库需遵守其许可条款
- 密码尝试仅限自有/授权文件，不得用于未授权访问
- 汉化仅限个人自用，涉及版权的内容不得分发、传播

## 七、当前实现进度（v0.21.1 第一阶段：解压、文件管理、默认文件夹与自动更新）

### 已实现功能

- **应用名称与外观**：显示名「译盒」；紫蓝渐变应用图标（v0.12 起改为各分辨率 PNG，避免部分 ROM 无法渲染自适应图标而显示系统默认机器人图标）；渐变标题栏 + 卡片式 Compose 界面，支持浅色/深色模式
- **v0.21.1 解压、进度和清理修复**
  - ZIP 缺少完整中央目录、条目数据校验失败、RAR 读取不到需要的下一卷时会报错。拼接的 GZIP 会读取所有段。解压过程中跳过了部分条目或无法确认完整时，保留能解出的结果，跳过两种自动清理。
  - 设置中出现「重试安装后清理」时，恢复原目录的读写权限，点按钮并确认即可重试。仅处理译盒已收到全部 APK 成功回执、清理中途失败的批次，跳过已经删除或发现有变化的文件。关闭安装后清理会清除重试记录。
  - 解压目录及从其他应用保存的文件遇到同名项，自动加 ` (1)`、` (2)` 等编号。即使两个清理开关都关闭，也会保留原文件。
  - 普通 ZIP 和 ZIP64 预览逐条读取中央目录，统计全包大小和文件数，界面最多显示前 200 项。原生 ZIP 分卷仍由 zip4j 读取目录。
  - 修复解压进度停在 10% 或 30% 的问题。大文件分块更新解压和写入进度，RAR 分卷进度随卷号递增。
  - 开始前检查 RAR、ZIP 分卷的首卷、编号缺口和 ZIP 尾卷，整理时再对照 ZIP 尾卷记录的总卷数。数字切片边读边合并，解码后先释放准备阶段的私有缓存，再写入用户目录。
- **v0.21 解压后和安装后可分别清理**
  - 设置中两个开关默认都关闭，请在解压前开启。**删除无法撤销**，原包包括本次用到的全部分卷，或当作压缩包使用的图片、视频。
  - 只开「解压成功后删除原压缩包」时，全部文件写完并核对大小后立即删除原包，保留解出的文件，无需安装 APK。解压失败或取消、无法核对输出时保留原包。
  - 只开「安装成功后自动清理」时，通过译盒安装本次解出的全部 APK，收到[系统安装成功回执](https://developer.android.com/reference/android/content/pm/PackageInstaller#STATUS_SUCCESS)后再清理解出的文件和原包。未确认成功、取消安装、安装无关联的 APK 或升级译盒时都不会触发清理。
  - 两个开关都开时，解压后处理原包，安装后只清理本次解出的文件，避免误删后来下载的同名原包。
  - 清理前核对文档标识、文件名、大小和修改时间。仅删除本次新建且已空的目录。整组源卷先核对再逐个删除，权限不足或部分删除失败时会提示。关闭安装后清理会解除旧任务的关联。
  - 登记过的 APK 通过 64 KiB 缓冲区分块写入系统安装会话，显示进度，仍需用户确认。会话准备失败时可选「直接安装」，本次不做安装后清理。成功回执保存在应用内，返回译盒时可继续处理。
  - 清单逐条读写，只有 APK、目录和原分卷保留索引。7z、XZ 与 ZIP 中的 LZMA 解码器按应用堆上限的四分之三设置内存预算。
- **v0.20 图片和视频中的压缩包**
  - 首页与文件页会按内容检查 JPG、JPEG、PNG、WebP、MP4、MOV、MKV 等文件。支持直接改成媒体后缀的压缩包，以及图片或视频后接的 ZIP、ZIP64、7z、RAR、XZ、TAR。
  - 文件页识别成功后会显示「内含 ZIP 压缩包」等提示和「解压」按钮。点击文件本身仍可看图或播放视频。在首页选中压缩包可以预览。
  - 一次只探测一个媒体文件。ZIP 从文件尾分块定位，MP4 可按数据块长度跳过视频。非 ZIP 自动扫描范围是 JPEG、PNG 开头 8 MiB 或其他文件开头 512 KiB，识别到 MP4 结构时从跳过的部分后继续扫描。前缀超长或存储服务不支持随机读取时，可在文件页点「⋯ → 尝试解压」。
- **v0.19.1 自动识别带「删」的分卷**
  - 将 `AZ.7z(1)(1).001删` 和同前缀的 `.002`、`.003`、`.004` 放在同一文件夹，点任意一卷旁的「解压」即可。文件名保持原样，输出到 `AZ(1)(1)_extracted`。
  - 支持在压缩包后缀或卷号后附加「删」「删除」「删掉」「（删）」等标记。下载副本编号参与分组，避免把不同副本拼在一起。
  - 数字分卷缺少首卷、中间卷或卷号重复时会指出卷号。仅凭文件名无法判断末卷是否缺失。
- **v0.19 大型 APK 安装和文件多选**
  - 点击 APK 时先检查安装授权，允许后自动继续，由系统安装器显示准备进度并请求确认。译盒只授予单个文件的临时读取权限，升级时会清理旧版为安装生成的 APK 缓存。
  - 文件页右上角点「多选」或长按条目，可全选、取消全选、批量复制和确认删除。选择多个文件可一起分享。勾选文件夹时分享按钮不可用。
  - 列表按需加载。仅在解压结果的上级目录显示完成卡片。批量操作可以停止，支持查看失败项数和首个错误。
- **v0.18.3 健壮性增强（举一反三）**：
  - 解压/预览/密码探测统一以文件头嗅探结果为准，扩展名改错（`.zip` 实为 7z、`.7z` 实为 ZIP 等）也能正确识别
  - 前置数据伪装包支持 ZIP（Zip64、尾部附加数据）、7z、RAR、XZ、TAR；7z/XZ/TAR 起始头均带校验和防止误报；分卷 RAR 首卷带前置数据也能处理
  - ZIP 新增方法 14（LZMA）解压支持（XZ for Java），与已有 store/deflate/deflate64/bzip2/XZ(95) 一起覆盖常见非标准 ZIP
  - 「视频 + ZIP」伪装包扫描与解压/预览共用同一套 ZIP 偏移分析，支持 Zip64 locator 与 1MB 尾部扫描
- **v0.18.2 伪装包修复**：
  - ZIP64 伪装包（如「JPEG 图片 + ZIP64」且普通 EOCD 字段未填 `0xFFFFFFFF` 哨兵）：通过紧邻 EOCD 的 ZIP64 locator / EOCD record 正确计算中央目录偏移
  - 新增 ZIP 压缩方法 95（XZ）解压支持（Commons Compress raw 流 + XZ for Java）；大文件按字节平滑更新进度
  - 已用真实 2.6GB 样本（`AZ.7z`：JPEG + ZIP64 + XZ，GBK 文件名）在本地 JVM 验证预览与完整解压（解出 2.76GB 的 APK 及说明文件）
- **v0.18.1 签名修复**（v0.18 曾误用新生成的 debug 签名，导致无法覆盖安装）：恢复与 v0.17 及更早版本一致的固定 debug keystore（仓库外 `~/dev-env/keystore/debug.keystore`，由本地 `keystore.properties` 指向），所有机器构建均固定使用该 keystore；证书 SHA-256 `7C:D4:4D:AD:...:06:FC`
- **v0.18 修复与体验改进**：
  - 预览/解压支持更多伪装包：前置数据 + ZIP（含 Zip64 与尾部附加数据）、前置数据 + 7z/RAR（如 SFX 自解压程序）；预览失败时增加多引擎回退
  - 空密码解压改为只尝试密码本中已记住的密码，不再跑弱口令字典与穷举，找不到时直接提示输入密码
  - 文件浏览器内可直接解压（压缩包行内「解压」按钮），输出到压缩包所在的子文件夹，页内显示进度/结果/错误；需要密码时可输入后重试，完成后可直接打开解压结果
- **桌面快捷方式**（v0.17 起）：长按桌面图标可直达「浏览压缩包 / 最近解压结果 / 我的文件夹」
- **密码本**（v0.17 起）：解压成功的密码按压缩包基础名记住，下次选中同名压缩包自动填入；密码留空时只尝试已记住的密码；设置页显示已记住的密码，可单条删除或清空
- **解压完成快捷操作**（v0.17 起）：完成通知可点击直达结果文件夹；完成卡片提供「打开解压结果 / 分享结果（打包为 ZIP 分享）/ 删除压缩包（二次确认）」；首页显示「最近解压」列表（最多 5 条）
- **解压前预览**（v0.17 起）：解压设置中点击「预览压缩包内容」，列出文件数量、解压后总大小与文件清单；解压后超过 2 GB 会提示确认空间
- **文件名编码修复**（v0.17 起）：自动检测老 ZIP 的 GBK / Shift_JIS / Big5 文件名编码并正确显示和解压（RAR / 7Z 暂未处理）
- **文件浏览器直接解压/分享**（v0.17 起，v0.18 增强）：点「⋯」菜单可解压或分享，也可点行内「解压」按钮；解压到压缩包所在子文件夹，页内显示进度/结果/错误，支持输入密码重试并打开解压结果
- **三页分层导航**（v0.15 起，v0.16 修复）：底部导航分为「首页 / 文件 / 设置」，首页只保留核心解压功能，界面更简洁
  - v0.16 修复底部导航页索引与按钮顺序错位（此前点「设置」进入文件页、点「文件」进入设置页），并精简各卡片提示文案为一两句话
  - **首页**：当前文件夹简要卡片（浏览 / 更换按钮）、收到文件卡片、压缩包列表、解压设置与进度卡片；顶部提供「刷新」按钮
  - **文件**：内置文件浏览器（浏览当前文件夹、子目录管理、文本查看、APK 安装等），未选择文件夹时引导去设置
  - **设置**：压缩包文件夹管理（更换、收藏、设为默认）、收藏文件夹、打开方式与默认应用引导、后台解压说明与悬浮窗开关、关于与更新
- **格式支持**：ZIP（含 AES/ZipCrypto、分卷、Zip64、方法 95 XZ / 方法 14 LZMA 压缩）、7Z、RAR（含 RAR5）、TAR、GZ、BZ2、XZ（通过文件头嗅探真实格式，不只看扩展名）
- **分卷识别与合并**：`.part1.rar`、`.rar/.r00/.r01`、`.zip/.z01/.z02`、`.7z.001/.zip.001` 等，选中任意一卷即可自动找到同组全部卷并按顺序整理：
  - ZIP 分卷按 zip4j 约定命名（`base.z01…base.zip`）后由 zip4j 跨卷解压
  - RAR 分卷保留为独立分卷文件，由 junrar 按卷顺序读取
  - 其他格式分卷（7z.001 等）按顺序合并为单个临时文件
- **本地 JVM 单元测试**：共 123 个 JUnit 4 用例，不需要模拟器或真机，覆盖文件多选与批量操作、格式嗅探、分卷分组排序、ZIP（含 AES/ZipCrypto 加密与分卷）、7Z、TAR、GZ/BZ2/XZ、RAR4/RAR5（含加密与分卷）、伪装包（含前置数据 ZIP/7z/XZ/TAR、ZIP64+XZ、扩展名不符、ZIP 方法 14 LZMA 的预览与解压）、Zip Slip 防护，以及密码尝试（候选生成、仅密码本模式、AES/ZipCrypto ZIP、RAR4/RAR5、未加密跳过）
  - 媒体样本位于 `app/src/test/resources/samples/media/`，由 FFmpeg 生成 16 × 16 单色 JPG、PNG 和单帧 H.264 视频。RAR 样本放在 `app/src/test/resources/samples/rar/`（RAR4/RAR5 普通、加密与分卷小型样本，来自 junrar 仓库测试资源）；其余样本在运行时用 zip4j / Commons Compress 生成到 `TemporaryFolder`，不写入仓库
- **加密压缩包**：界面输入密码，密码错误给出提示
- **自动尝试密码**（v0.17 起，v0.18 调整）：密码留空直接开始解压时，若压缩包已加密，只尝试密码本中已记住的密码（原样尝试），找到后自动继续解压并在进度卡片显示识别出的密码；不再跑弱口令字典/变形/数字字母穷举，找不到会直接提示手动输入密码
  - `PasswordCracker` 仍保留弱口令字典与穷举能力（`onlyPreferred = false`，供单元测试或后续可选功能）；默认解压流程只启用 `onlyPreferred = true`
  - 尝试过程运行在前台服务中，支持暂停/继续与取消，通知栏、悬浮窗、进度卡片同步显示已尝试数量；探测到正确密码后再执行完整解压
  - 仅用于自己的或已获授权的压缩包
- **后台解压**：前台服务（`dataSync` 类型）+ 通知栏进度条、百分比（标题「压缩包解压 xx%」、内容含阶段/百分比/当前文件）和取消按钮，切到后台或锁屏继续运行
  - 持有 WakeLock（120 分钟）、`START_REDELIVER_INTENT`（进程被系统杀掉后重新拉起任务）、`stopWithTask=false`
  - 主界面提供「后台运行设置（关闭电池优化）」按钮；小米/澎湃系统建议把省电策略设为“无限制”
- **通知栏小图标**：改用 5 个分辨率的白色 PNG 小图标（`drawable-*dpi/ic_stat_extract.png`），避免部分 ROM 无法渲染矢量通知图标而显示系统默认图标
- **后台断点恢复**（v0.9 起）：解压任务启动时持久化到本地；如果应用被系统杀掉，重新打开应用会自动继续上次任务（从头开始解压）
- **悬浮窗进度**（v0.9 起，v0.12 增强）：可在设置区开启，解压时在屏幕上显示可拖动的悬浮进度窗（百分比、阶段、当前文件），方便边看视频边解压
  - 悬浮窗提供「− / ＋」调整大小：小 → 中 → 大 → 全屏，档位会记住；缩到最小后再点「−」即临时隐藏
  - 悬浮窗不再提供取消按钮；「×」只是临时收起，再次退出应用时会自动重新显示（彻底关闭请用应用里的开关）
  - 开关立即作用于当前正在解压的任务；应用回到前台时悬浮窗自动隐藏，退到后台时按开关自动重新显示
  - v0.12.7 起由解压服务每 0.8 秒内部同步显隐状态（不依赖系统服务命令）：点「×」后本次后台隐藏，回到应用再退出会重新显示
- **暂停 / 继续解压**（v0.12.5 起）：进度卡片中提供「暂停解压 / 继续解压」按钮；暂停会在当前文件处理完或分块复制处生效，通知栏与悬浮窗显示「已暂停」
- **外部打开/分享/保存到**（v0.9 起，后续增强）：
  - 注册了 `ACTION_VIEW`（content/file 协议）、`ACTION_SEND`、`ACTION_SEND_MULTIPLE`，MIME 声明为 `*/*`，同时兼容 `application/octet-stream` 与来源应用查询 `*/*` 的情况；QQ 浏览器等下载完成后的「用其他应用打开 / 保存到」面板、微信等分享菜单里都会出现译盒
  - 兼容部分应用只把 URI 放在 `ClipData` 而不设置 `EXTRA_STREAM` 的情况
  - 支持一次分享多个文件（如分卷压缩包的 `part1/part2/...`）：自动按分卷规则聚合排序，每个压缩包显示对应的「解压 xxx（N 卷）」按钮
  - 进入后显示“收到文件”卡片，可一键解压到默认文件夹，也可「保存到文件夹」把收到的文件原样复制到当前/默认文件夹
  - 卡片内提供「收到压缩包后自动解压」开关（默认关闭，下次生效）：开启后收到单个压缩包或同一组分卷时直接解压到我的文件夹
  - 文件名不是常见压缩包后缀时给出提示，仍会按文件内容嗅探格式尝试解压
- **默认解压应用引导**（新增）：主界面提供「打开方式与默认应用」卡片
  - 「设为默认解压应用（打开系统设置）」：跳转到本应用的应用信息页（找不到时回退到系统默认应用设置页），在「默认打开 / 打开受支持的链接」里允许译盒
  - 「用压缩包测试一次」：在应用缓存里生成一个很小的测试 ZIP，通过 FileProvider 调起系统「打开方式」选择器，可直接选译盒并设为默认
  - 系统不允许应用静默修改默认打开方式，因此只能引导用户手动确认
- **默认文件夹与收藏夹**（v0.9 起，v0.10 完善）：
  - 首次使用显示「设置我的文件夹」引导卡片，按提示在系统选择器中进入 Download、新建「译盒」文件夹并选中（Android 不允许应用静默创建公共目录，所以需要这一次系统确认）
  - 选中后自动设为默认文件夹；之后打开应用默认进入该文件夹
  - **解压默认输出到当前文件夹**；在解压设置里可切换为「我的文件夹」
  - 输出位置：`<当前文件夹或我的文件夹>/<压缩包名>_extracted/`
  - 「设为默认」可随时更换；「收藏文件夹」保存常用目录，收藏列表支持点击进入、设为默认、移除
  - 旧版本已选过的文件夹会自动迁移为默认文件夹
  - 文件夹卡片会标注当前是否为默认文件夹
- **输出位置**：解压到所选文件夹下的 `<压缩包名>_extracted/`，完成后可点「查看解压结果」进入
- **记住文件夹**：自动保存上次选择的文件夹（SAF 持久授权），下次打开直接加载
- **内置文件浏览器**（v0.4 起）：
  - 可「浏览当前文件夹的内容」，也可进入子文件夹逐级查看、返回上级
  - **APK** 点击后直接交给系统安装器。首次安装点「去设置」，[允许译盒安装未知应用](https://developer.android.com/reference/android/content/pm/PackageManager#canRequestPackageInstalls())后返回。只安装来源可信的文件，系统准备和安装仍需要可用空间。
  - **文本文件**（txt/log/json/xml/csv/md/srt/ini/cfg/lua/rpy 等）：应用内查看，支持滚动、长按选择复制，自动识别 UTF-8 / UTF-16 / GBK 编码，超过 2 MB 只显示前 2 MB
  - **其他文件**（图片/视频/音频等）：交给系统其他应用打开
  - **文件管理操作**（v0.7 起）：
    - 「新建文件夹」
    - 每个条目右侧「⋯」菜单：**复制**、**重命名**、**删除**（删除前二次确认；文件夹连同内部内容一起处理）
    - 在多选模式下点条目只会切换勾选。点「取消」或按系统返回键可以退出多选。单项重命名等操作仍在「⋯」菜单中。
    - 复制后在同一授权目录树内进入目标文件夹，点「粘贴到此处」。重名时自动加 ` (1)`、` (2)` 后缀。禁止把文件夹粘贴到自身或子目录。停止粘贴后保留已完成的副本，重试时只处理余下项目。
    - 操作在后台线程执行，完成后自动刷新目录，失败显示具体原因
- **ZIP 增强**（v0.5/v0.6，v0.18 扩展）：
  - 解压时核对目录和文件数据，校验失败或没有可解压文件时直接报错。损坏的 ZIP 仍可能从本地文件头预览到部分条目。
  - **前置数据伪装包支持**：可解压“MP4 视频等数据 + 末尾拼接 ZIP”的文件（自动计算偏移并切出 ZIP 段），已用实际 616 MB 样本验证偏移与 7 个条目
  - v0.18 起 ZIP 偏移修正支持 Zip64 与末尾附加数据，预览也会修正偏移。
  - **前置数据 7z / RAR 伪装包支持**（v0.18 起）：扫描文件头找到内嵌的 7z/RAR 签名（校验 7z 起始头 CRC）后切出再解压/预览
  - **视频后缀伪装包支持**（v0.12.4）：扫描文件夹时会检测 `.mp4 / .mkv / .avi / .mov / .webm` 文件末尾是否拼接了有效 ZIP，有则作为压缩包列出；普通视频文件不会显示，解压输出文件夹名会自动去掉视频后缀
- **自动更新**（v0.8 起，v0.11 增强）：
  - 启动时自动检查（有网络才检查，失败静默），界面「关于与更新」卡片也可手动检查
  - **并行请求所有清单源**（GitHub raw、ghproxy、gitmirror、jsDelivr/Fastly/Gcore）并取版本号最高的一个，避免旧镜像缓存误报“已是最新”；请求带时间戳参数绕过 CDN 缓存
  - 发现新版本后自动下载 APK（依次尝试直连、清单 mirrors、自动拼接的 ghproxy 前缀镜像）
  - 服务器不返回文件大小时也会显示“已下载 xx MB”，不再卡在 0%
  - 下载完成后校验 APK 包名与版本号，防止下到旧附件或错误页面；下载完成调起系统安装器
  - 下载进度显示在「关于与更新」卡片中
- **解压安全**：校验条目路径，防止 Zip Slip 目录穿越；跳过 tar 符号链接

### 真机验证情况

- 已在真机安装测试：压缩包解压成功；针对伪装包（MP4 后拼接 ZIP）已定位原因并在 v0.6 修复（待真机复测）
- 已在 Android 14 x86_64 模拟器（API 34）上实测：三页导航与文件夹选择、首页压缩包列表、解压前预览、ZIP 解压输出、加密 RAR 手动输入密码并写入密码本、另一个加密包留空密码自动用密码本优先解开、解压完成卡片（打开结果 / 分享结果 / 删除压缩包）、完成通知点击直达结果、最近解压列表、文件浏览器长按解压/分享、桌面快捷方式注册与「最近解压结果」跳转
- 其余格式（RAR / 7Z / 分卷 / 加密包）已在代码中支持，并已通过本地 JVM 单元测试验证；尚未逐一真机实测
- 自动尝试简单密码功能已通过本地 JVM 单元测试（候选生成、AES/ZipCrypto ZIP、RAR4/RAR5 加密包），尚未真机实测
- 外部打开/分享入口增强（`*/*` MIME、多文件分卷聚合、保存到文件夹、收到后自动解压）已通过编译与本地 JVM 单元测试，尚未真机实测
- v0.15 首页 / 文件 / 设置三页导航重构已通过编译与本地 JVM 单元测试；v0.16 修复页签错位并精简文案，已在真机界面截图中确认错位问题，修复后在模拟器复测通过
- v0.17 新功能已通过 45 个本地 JVM 单元测试，并在 Android 14 模拟器上完成上述实测；桌面快捷方式的长按菜单展示依赖启动器，模拟器只验证了快捷方式注册与 Intent 跳转
- v0.18 的伪装包预览/解压、仅尝试密码本密码、文件浏览器内直接解压已通过本地 JVM 单元测试（52 个用例），尚未真机实测
- v0.18 发布时误用了本机新生成的 debug 签名导致手机覆盖安装失败；v0.18.1 已恢复原固定 keystore 并重新构建发布
- v0.18.2 的 ZIP64+XZ 伪装包修复已用真实 2.6GB 样本（`AZ.7z`，JPEG+ZIP64+XZ）在本地 JVM 验证预览与完整解压，并通过 52 个单元测试
- v0.18.3 的格式嗅探/前置数据伪装包/LZMA 解压增强通过 56 个单元测试，并再次用真实 `AZ.7z` 验证预览与完整解压
- v0.21.1 在 48 MiB JVM 测试堆下通过 54 项重点测试，覆盖 ZIP 截断和校验失败、分卷缺失、拼接 GZIP、同名文件编号、进度和部分清理失败后的重试。另用 24 MiB 测试堆预览了含 10 万个文件的 ZIP，返回前 200 项且总数正确。未在真机或模拟器上验证系统安装回调、存储权限和应用内存峰值。
- v0.21 在 48 MiB 的 JVM 测试堆中通过 17 项清理和安装相关测试。使用临时目录解压真实 ZIP 分卷并删除原卷，再模拟安装成功，验证后来下载的同名文件和新增文件会保留。另用 3 GiB 合成数据流验证安装写入的分块大小与长度校验。未在真机或模拟器上验证系统安装回调、存储权限和内存峰值。
- v0.20 在 48 MiB 的 JVM 测试堆中验证从 5 GiB 稀疏 MP4 的末尾提取 7z、跨分块 ZIP 目录定位和 10 万条清理记录的逐条读写。自动清理测试使用模拟文件记录，未在手机或模拟器中实测安装回调、删除权限和应用内存峰值。
- v0.19.1 在本地 JVM 上生成真实 7z 样本，切成四卷并为首卷加上「删」，验证目录筛选、分组、解压、内容一致性和原文件名保留。该版本未在模拟器或真机上测试。
- v0.19 在 Linux 上的 Android 14 AOSP x86_64 独立模拟器中验证了从 v0.18.3 覆盖升级、从 ZIP 解出并安装 2.57 GB 的本地签名测试 APK、拒绝和允许安装授权、全选和取消、跨目录粘贴、禁止递归复制、中止粘贴、分享面板接收两个文件、删除确认与取消。测试包仅含清单和填充数据，未使用第三方 APK。厂商定制系统仍需真机验证。
- 本次单元测试发现并修复的问题：
  - 7Z / XZ 补上 `org.tukaani:xz:1.10` 依赖（此前解压 7Z 会因缺少类而失败）
  - junrar 从 7.5.5 升级到 8.1.2，支持 RAR5（含加密）
  - 分卷 ZIP / RAR 改为按各自库的分卷机制读取，不再简单拼接
  - RAR4 加密包密码错误或缺失时不再静默成功，改为明确报错

### 主要代码

| 文件 | 作用 |
|---|---|
| `app/src/main/java/com/rommel/translator/archive/VolumeResolver.kt` | 分卷分组与排序、格式/后缀识别 |
| `.../archive/MediaArchiveDetector.kt` | 媒体内压缩包探测、视频数据跳读和压缩包位置 |
| `.../archive/ZipCentralDirectory.kt` | ZIP 和 ZIP64 目录逐条解析，供预览、编码识别和解压使用 |
| `.../archive/OutputFiles.kt` | 同名副本编号、进度计算、分块写入 |
| `.../archive/SourceCleanup.kt` | 原包及分卷的核对和删除、存储文档元数据查询 |
| `.../archive/InstallCleanup.kt`、`InstallCleanupPlan.kt` | 安装后清理清单、文件复核、删除规则 |
| `.../archive/ArchivePreparer.kt` | 分卷整理（ZIP 按 zip4j 命名、RAR 保留独立分卷、其他合并）、格式嗅探、前置数据/内嵌压缩包识别切片 |
| `.../archive/ArchiveExtractor.kt` | 各格式解压引擎、ZIP 条目校验与偏移修正（含 Zip64）、进度回调 |
| `.../archive/PasswordCracker.kt` | 密码候选生成与尝试流程（默认解压只用 `onlyPreferred` 模式，另保留词典/变形/穷举能力） |
| `.../archive/ArchiveProbe.kt` | 按格式只读取一个加密条目来快速验证密码（ZIP/RAR/7z） |
| `.../archive/SafRepository.kt` | SAF 目录扫描、输出回写（支持目录树内子文件夹作为输出父目录） |
| `.../service/ExtractService.kt` | 前台服务后台解压、通知 |
| `.../ui/ExtractScreen.kt` | 主界面 |
| `.../ui/FileBrowser.kt` | 文件浏览器、文本查看、复制粘贴、分享和外部打开 |
| `.../ui/FileBatch.kt` | 目录内选择、批量操作和部分失败处理 |
| `.../ui/ApkSession.kt` | APK 分块写入、系统安装回执和清理触发 |
| `.../ui/ApkInstaller.kt` | 文件页和更新包共用的安装授权与系统安装器调用 |
| `.../ui/Theme.kt` | 自定义配色与主题 |
| `.../prefs/FolderPrefs.kt` | 默认文件夹、上次文件夹、收藏文件夹存储 |
| `.../prefs/PendingExtractStore.kt` | 未完成解压任务持久化与断点恢复 |
| `.../IncomingFileBus.kt` | 外部打开/分享文件的接收 |
| `.../UiCommandBus.kt` | 桌面快捷方式、完成通知点击等界面指令 |
| `.../prefs/PasswordVault.kt` | 密码本：记住解压成功的密码与常用密码 |
| `.../prefs/RecentExtractStore.kt` | 最近解压结果记录 |
| `.../archive/ZipNameEncoding.kt` | 老 ZIP 文件名编码（GBK/Shift_JIS/Big5）检测 |
| `.../archive/ArchivePreview.kt` | 解压前预览（各格式条目列表） |
| `res/xml/shortcuts.xml` | 静态桌面快捷方式定义 |
| `.../MainActivity.kt` | 处理 ACTION_VIEW / ACTION_SEND 入口 |
| `.../service/ExtractService.kt` | 前台服务、通知、悬浮窗进度、断点任务 |
| `.../update/UpdateManager.kt` | 检查更新、镜像下载、校验安装包 |
| `update.json`（仓库根目录） | 更新清单（版本号、APK 地址、国内镜像、更新说明） |
| `res/drawable/ic_launcher_*.xml` | 自适应图标矢量定义（当前版本实际使用 PNG mipmap 图标） |
| `res/drawable-*dpi/ic_stat_extract.png` | 通知栏小图标（各分辨率 PNG） |
| `res/mipmap-*dpi/ic_launcher*.png` | 桌面/通知应用图标（各分辨率 PNG） |
| `scripts/emulator-linux.sh` | 使用独立的 AVD 和 ADB 服务启动 Android 14 并安装当前调试包 |
| `scripts/env.sh` | Linux 隔离构建环境变量脚本（`~/dev-env` 下的 JDK 17 / SDK 34 / Gradle 8.7，不改系统环境） |
| `keystore/README.md` | 固定 debug 签名 keystore 说明（私钥文件放在仓库外 `~/dev-env/keystore/`，`keystore.properties` 已 gitignore） |
| `app/src/test/java/com/rommel/translator/archive/` | 本地 JVM 单元测试（`ArchiveExtractorTest`、`ArchivePreparerSniffTest`、`VolumeResolverTest`、`PasswordCrackerTest`、`ZipNameEncodingTest`、`ArchivePreviewTest`）与样本生成工具 `ArchiveFixtures` |
| `app/src/test/java/com/rommel/translator/ui/FileBatchTest.kt` | 文件多选、分享类型、递归复制保护、部分失败与取消测试 |
| `app/src/test/resources/samples/rar/` | RAR4/RAR5 普通、加密与分卷测试样本 |

### 已知限制（后续迭代处理）

- RAR 由 junrar 8.1.2 解压（已支持 RAR5 与分卷），极少数特殊压缩包仍可能失败，必要时改用原生 unrar
- 密码留空时只尝试密码本中已记住的密码，不做弱口令字典/穷举破解；密码本里没有可用密码时会直接提示手动输入
- RAR4/RAR5 与 7z 的密码校验需要做密钥派生或解压校验，单次尝试明显慢于 ZIP，密码本中记录较多时仍可能耗时；可随时取消或手动输入密码
- 未加密压缩包不会进入密码尝试；密码尝试仅限自己或已获授权的压缩包
- 可随机访问的媒体伪装包会优先只缓存定位出的压缩包。分卷与其他伪装包仍会复制或切片到应用缓存目录，大文件需要较多临时空间（如 616 MB 伪装包解压约需 3 GB 以上空闲空间，完成后自动清理）
- 非 UTF-8 文件名编码目前只自动修复 ZIP（GBK / Shift_JIS / Big5），RAR / 7z 的非 Unicode 文件名暂未转码
- 输出文件夹若已存在，旧文件不会被清理
- 前置数据伪装包：ZIP 支持 Zip64 与末尾附加数据；7z / RAR 的内嵌签名通过顺序扫描整个文件查找（仅文件头不是已知格式时触发）
- ZIP 非常规压缩方法目前支持 store / deflate / deflate64 / bzip2 / XZ（方法 95）/ LZMA（方法 14）；PPMd、JPEG 等其他方法仍不支持，遇到时会报「暂不支持」
- 文件管理操作（复制/粘贴/删除/重命名）仅限当前授权文件夹目录树内；复制超大文件或文件夹耗时较长
- 主界面在从文件浏览器返回、应用回到前台时会自动重新扫描当前文件夹；已删除的压缩包不会残留
- 悬浮窗开关立即作用于当前任务；应用回到前台时隐藏，退到后台时按开关重新显示
- 部分国产 ROM 的省电策略可能限制后台运行，需手动关闭电池优化/允许自启动；悬浮窗进度可降低被后台冻结的概率，但无法保证完全不被系统杀掉
- 被系统杀掉后的断点恢复会从头重新解压（不会续传已完成的字节），大文件会重复耗时
- 为了让译盒稳定出现在 QQ 浏览器等来源的「用其他应用打开 / 分享」列表中，应用声明了 `*/*`；因此分享图片、文本等非压缩包文件时也可能看到译盒，选中后需在卡片里取消，或开启自动解压前确认来源文件是压缩包
- 收到多个不属于同一分卷组的文件时，卡片会按组分别列出解压按钮；“收到后自动解压”只在恰好一组时生效
- 无法由应用自己静默设为系统默认解压应用，只能在系统设置 / 打开方式选择器里由用户手动确认；不同 ROM 的入口名称不同（如「默认打开」「打开受支持的链接」），部分 ROM 的「打开方式」选择器可能不提供「始终」按钮
- 文件管理器长按压缩包「用其他方式打开」是否显示译盒还取决于该文件管理器把文件上报成什么 MIME；更新安装新版 APK 后才会生效
- 默认文件夹依赖 SAF 持久授权，删除/移动该文件夹或撤销授权后需要重新选择
- 首次使用必须通过系统文件选择器选定（或新建）「译盒」文件夹，应用无法静默创建公共存储目录
- 自动更新依赖仓库里的 `update.json` 与发布到 GitHub Releases 的 APK；仓库尚未推送内容前检查会失败（自动检查静默，手动检查会提示）
- 更新安装必须使用与当前安装包相同的签名：debug 构建已固定使用原 Windows 开发机的 debug keystore（放在仓库外的 `~/dev-env/keystore/debug.keystore`，由根目录已 gitignore 的 `keystore.properties` 指向，见 `keystore/README.md`）；请勿替换或删除该 keystore，换机器时需把原 `debug.keystore` 拷过去并配置同样的 `keystore.properties`
- 国内镜像（ghproxy/jsDelivr 等）属于第三方服务，可用性不保证
- 仅输出 debug 签名 APK，未配置正式签名（debug 签名固定使用上述 keystore，证书 SHA-256 `7C:D4:4D:AD:...:06:FC`）
- 密码本以明文保存在应用私有 SharedPreferences（其他应用无法读取，但手机已 root 时可见）
- 文件名编码修复目前只覆盖 ZIP（GBK / Shift_JIS / Big5）；RAR / 7Z 的非 Unicode 文件名暂未转码
- 「分享结果」会把解压结果打包成 ZIP 放到应用缓存目录（`share_tmp`），结果很大时需要一定时间和临时空间
- 「删除压缩包」只能删除通过授权文件夹选择的源文件（或可写的来源 URI），来自某些第三方应用的内容 URI 可能无权删除
- 桌面快捷方式需要桌面启动器支持（Android 8.0+ 原生支持静态快捷方式；部分定制桌面可能显示位置不同）

## 八、构建与安装

环境要求：JDK 17、Android SDK（Platform 34、Build-Tools 34.0.0）。

```bash
# 方式一：Android Studio 打开项目目录，等待 Gradle 同步后运行
# 方式二：命令行（需要本地 Gradle 8.7 或生成的 gradlew）
./gradlew assembleDebug
```

运行本地 JVM 单元测试（不需要模拟器或真机）：

```bash
./gradlew testDebugUnitTest
```

Windows 隔离调用方式：

```bash
JAVA_HOME="C:/Users/jzy/dev-env/jdk/jdk-17.0.21.1+2" \
GRADLE_USER_HOME="C:/Users/jzy/dev-env/gradle-home" \
ANDROID_HOME="C:/Users/jzy/dev-env/android-sdk" \
"C:/Users/jzy/dev-env/gradle/gradle-8.7/bin/gradle" --offline testDebugUnitTest
```

Linux 隔离环境（工具链放在 `~/dev-env/`：JDK 17、Android SDK 34、Gradle 8.7，同样不修改系统环境变量）：

```bash
source scripts/env.sh
./gradlew testDebugUnitTest
./gradlew assembleDebug
```

`local.properties` 中的 `sdk.dir` 指向 `~/dev-env/android-sdk`（该文件已被 `.gitignore` 忽略，换机器时按需修改）；`scripts/env.sh` 会设置 `JAVA_HOME` / `ANDROID_HOME` / `GRADLE_USER_HOME` / `GRADLE_HOME` 与 `PATH`。

测试报告位于 `app/build/reports/tests/testDebugUnitTest/index.html`。

### 在电脑模拟器上运行（不需要真机）

#### Linux 独立测试机

使用 x86_64 主机、KVM 和 JDK 17。测试 SDK、虚拟设备和 ADB 密钥都放在 `~/tmp_pip/yibox-android-34/`，可用 `YIBOX_LAB` 更换目录。本机已备好 SDK。其他机器首次使用时，先用已有的 Android 命令行工具安装以下组件。

```bash
source scripts/env.sh
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --sdk_root="${YIBOX_LAB:-$HOME/tmp_pip/yibox-android-34}/sdk" \
  "cmdline-tools;latest" "platform-tools" "emulator" "system-images;android-34;default;x86_64"
```

在项目根目录先构建再启动。模拟器会在安装 APK 前打开飞行模式，关闭 Wi-Fi 和移动数据。脚本使用独立的 ADB 端口 5057 和设备 `emulator-5584`。按 Ctrl+C 停止，本次会话对虚拟手机的更改会被丢弃。

```bash
source scripts/env.sh
./gradlew --no-daemon assembleDebug
scripts/emulator-linux.sh            # 桌面窗口
# 没有桌面时用 scripts/emulator-linux.sh --headless
# 在另一个终端截图
~/tmp_pip/yibox-android-34/sdk/platform-tools/adb -P 5057 -s emulator-5584 exec-out screencap -p > /tmp/yibox-screen.png
```

#### Windows

本机已安装 Android 14 x86_64 模拟器与虚拟设备 `yibox34`（位于 `C:\Users\jzy\dev-env\android-home\avd`），可用以下命令启动并安装最新 APK：

```bash
export ANDROID_HOME="C:/Users/jzy/dev-env/android-sdk"
export ANDROID_USER_HOME="C:/Users/jzy/dev-env/android-home"
export ANDROID_AVD_HOME="C:/Users/jzy/dev-env/android-home/avd"
"C:/Users/jzy/dev-env/android-sdk/emulator/emulator.exe" -avd yibox34 -no-snapshot -no-audio -no-boot-anim -gpu swiftshader_indirect

# 另开终端安装并启动
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.rommel.translator/.MainActivity
```

模拟器桌面看到「译盒」图标即可点击使用；也可用 `adb exec-out screencap -p > shot.png` 截图，`adb shell input tap x y` 模拟点击。

生成的调试包位于：

```text
app/build/outputs/apk/debug/app-debug.apk
```

同时会复制到独立 APK 文件夹，方便传到手机：

```text
apk/Translator_android-v<版本号>-debug.apk                     # 工程内（已加入 .gitignore）
C:\Users\jzy\Desktop\Translator_android_apks\...               # 本机桌面独立文件夹
```

安装到手机：

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

也可以直接把 APK 传到手机点击安装，覆盖安装需保持同一签名：项目通过根目录的 `keystore.properties`（已 gitignore）让 debug 构建固定使用 `~/dev-env/keystore/debug.keystore`，格式与说明见 `keystore/README.md`。

本机开发环境说明：JDK 17、Gradle 8.7、Android SDK 34 安装在独立目录 `C:\Users\jzy\dev-env\`（Windows）或 `~/dev-env/`（Linux），未修改系统环境变量；项目通过 `local.properties` 指向该 SDK（该文件已被 `.gitignore` 忽略，换机器时需要自行配置）。

## 九、自动更新机制

### 工作原理

1. 应用启动时（或点「检查更新」）请求 `update.json`，地址依次为：
   - `https://raw.githubusercontent.com/rommel-jz/Translator_android/main/update.json`
   - `https://cdn.jsdelivr.net/gh/rommel-jz/Translator_android@main/update.json`
   - `https://ghproxy.net/...`、`https://gh-proxy.com/...` 代理地址
2. 比较清单中的 `versionCode` 与本地安装版本，大于本地则视为有新版本
3. 自动下载 APK，下载地址依次尝试：清单 `apkUrl` → 清单 `mirrors` → 自动拼接 `ghproxy.net` / `gh-proxy.com` / `github.moeyy.xyz` 前缀的镜像
4. 下载完成后经 FileProvider 调起系统安装器（Android 不允许普通应用静默安装，需要用户在系统界面确认）

### 更新清单格式（仓库根目录 `update.json`）

```json
{
  "versionCode": 9,
  "versionName": "0.9.0",
  "apkUrl": "https://github.com/rommel-jz/Translator_android/releases/download/v0.9.0/Translator_android-v0.9.0-debug.apk",
  "mirrors": [
    "https://ghproxy.net/https://github.com/rommel-jz/Translator_android/releases/download/v0.9.0/Translator_android-v0.9.0-debug.apk"
  ],
  "notes": "本次更新内容说明"
}
```

### 发布新版本流程

1. 修改 `app/build.gradle.kts` 的 `versionCode`（递增）和 `versionName`
2. 编译 `assembleDebug`，得到 APK
3. 把代码（含新的 `update.json`）推送到 GitHub 仓库 `main` 分支
4. 在 GitHub 创建 Release（如标签 `v0.9.0`），上传 APK，文件建议使用 `Translator_android-v0.9.0-debug.apk` 这样的名字
5. 修改 `update.json` 的 `versionCode`、`versionName`、`apkUrl`、`mirrors`、`notes` 并推送到 `main`
6. 手机上的旧版本下次启动会自动检测并更新

> **重要：只推送 `update.json` 是不够的。** `apkUrl` 指向的 GitHub Release 附件必须真实存在，否则下载会返回 404、无法更新。
>
> 国内访问 GitHub 不稳定时，应用会自动尝试上面列出的镜像；如果直连和镜像都不可用，手动检查会显示失败原因。镜像（尤其 jsDelivr）可能有缓存延迟，应用已通过时间戳参数和“取最高版本”降低影响。

### 自动发布（GitHub Actions）

已内置 `.github/workflows/release.yml`：

- 每次推送到 `main` 时，自动读取 `app/build.gradle.kts` 的 `versionCode` / `versionName`
- 如果对应 `v<版本号>` 的 Release 还不存在：
  - 校验 `update.json` 的版本号与 `build.gradle.kts` 一致
  - 校验 `release/Translator_android-v<版本号>-debug.apk` 存在
  - 校验通过后自动创建 Release、上传 APK，并设为 Latest
- Release 已存在则直接跳过，普通的代码推送不会重复发版

简化后的发布流程：

1. 修改 `app/build.gradle.kts` 的 `versionCode` 和 `versionName`
2. 编译 `assembleDebug`
3. 在项目根目录运行：

   ```powershell
   powershell -ExecutionPolicy Bypass -File scripts/prepare-release.ps1
   ```

   脚本会把 APK 复制到 `release/` 并同步更新 `update.json`
4. 提交并推送：

   ```bash
   git add app/build.gradle.kts update.json release
   git commit -m "release v<版本号>"
   git push origin main
   ```

5. GitHub Actions 自动创建 Release

> 自动发布使用你本地编译的 APK，保证 debug 签名不变；**不要在 CI 里重新编译**，否则签名不同会导致手机无法覆盖安装。

### 在 VS Code / 命令行发布（可选）

VS Code 没有内置的 Release 按钮，但可以在 VS Code 终端里用 GitHub CLI：

```bash
gh auth login
gh release create v0.11.0 release/Translator_android-v0.11.0-debug.apk \
  --title "译盒 v0.11.0" --notes "更新说明" --latest
```

也可以安装 VS Code 的 GitHub Actions 扩展查看工作流运行状态；或者继续用网页版 Releases 页面手动发布。
