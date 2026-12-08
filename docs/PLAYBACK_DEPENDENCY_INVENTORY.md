# QilinTV 播放依赖台账

> 状态：初始盘点（未完成）
> 建立基线：`main`
> 原则：只记录、核实和规划；本台账不授权替换、升级、删除或重新打包任何播放依赖。

## 1. 管理规则

1. 播放链路冻结。已验证可用的播放器、数据源、缓存、解码和网络行为不得因依赖盘点而改变。
2. 每项依赖必须有证据：构建声明、解析后的依赖树、APK 内容、运行时加载记录或源码调用点。
3. 未确认许可证和再分发权之前，不复制第三方二进制到麒麟仓库。
4. 迁移时保留原版本、来源、校验值和回退路径；一次只迁移一项或一个明确依赖组。
5. “声明存在”不等于“最终 APK 包含”， “APK 包含”也不等于“运行时实际使用”。
6. 本文件与配置同步、播放器性能实验及 APK 身份核验分开维护。

## 2. 证据等级

| 等级 | 含义 |
|---|---|
| A | 已由当前构建解析结果、APK 清单/原生库清单或运行时证据确认 |
| B | 已在当前源码构建脚本中声明，尚未确认最终解析/打包结果 |
| C | 来自历史检查或待验证线索，不能作为迁移/删除依据 |

## 3. 当前已知依赖登记

以下 Gradle 项目坐标来自当前源码构建声明的初步盘点，暂列 B 级；版本和坐标需在实际构建解析结果中复核。

| 依赖 / 坐标 | 当前声明版本 | 用途分类 | 来源线索 | 证据 | 下一步 |
|---|---:|---|---|---|---|
| `androidx.media3:media3-exoplayer` | 1.3.1 | 播放核心 | Google Maven | B | 核对解析版本、传递依赖、许可证及 APK 内容 |
| `androidx.media3:media3-ui` | 1.3.1 | 播放 UI | Google Maven | B | 同上 |
| `androidx.media3:media3-exoplayer-dash` | 1.3.1 | DASH 播放 | Google Maven | B | 同上 |
| `androidx.media3:media3-exoplayer-hls` | 1.3.1 | HLS 播放 | Google Maven | B | 同上 |
| `androidx.media3:media3-exoplayer-rtsp` | 1.3.1 | RTSP 播放 | Google Maven | B | 同上 |
| `androidx.media3:media3-datasource-rtmp` | 1.3.1 | RTMP 数据源 | Google Maven | B | 核对传递依赖和协议调用 |
| `androidx.media3:media3-common` | 1.3.1 | 播放基础组件 | Google Maven | B | 核对解析及许可证 |
| `com.github.anilbeesetti.nextlib:nextlib-media3ext` | 0.7.1 | Media3 扩展 | JitPack 候选来源 | B | 重点核查源码、构件来源、许可证、校验值和对 Media3 的版本约束 |
| `xyz.doikki.android.dkplayer:dkplayer-ui` | 3.3.7 | 播放器封装/UI | Maven 仓库待核 | B | 查明实际使用范围；不可因主播放器可用就直接删除 |
| `xyz.doikki.android.dkplayer:videocache` | 3.3.7 | 播放缓存 | Maven 仓库待核 | B | 核对缓存调用链和依赖树 |
| `com.squareup.okhttp3:okhttp` | 3.12.11 | 网络传输 | Maven Central | B | 核对播放器、数据源和 API 共用关系 |
| `com.squareup.okio:okio` | 3.3.0 | I/O 基础 | Maven Central | B | 核对最终解析版本及冲突 |
| `org.conscrypt:conscrypt-android` | 2.5.2 | TLS/加密网络 | Maven Central | B | 核对是否被实际启用及各 ABI 原生文件 |
| `:quickjs` | 项目模块 | JS 引擎 | 仓库内模块 | B | 追踪 JNI/原生库、爬虫脚本调用和 ABI |
| 动态加载 JAR | 版本/文件待查 | 源/解析扩展 | 运行时下载或本地缓存待查 | C | 建立文件名、URL、版本、摘要、签名/校验和调用入口清单 |
| FFmpeg / FFmpeg 相关原生组件 | 版本待查 | 解复用/解码/音视频处理 | APK/原生库待查 | C | 从已验证 APK 按 ABI 提取清单，逐项映射到构建产物和许可证 |

## 4. 构建环境与仓库来源

初步源码声明中出现的仓库：

- Google Maven：AndroidX / Media3 等。
- Maven Central：常规 Java/Kotlin 依赖。
- JitPack：若干 GitHub 发布构件，需逐项确认实际命中。
- Gradle Plugin Portal：Gradle 插件解析。
- Aliyun Maven mirrors：当前构建脚本中的备用镜像。
- Chaquopy Maven：Python Gradle 插件及相关构件仓库。
- R8 release repository：R8 构建工具来源。

注意：仓库列表只是候选解析源，不证明某个依赖实际从该仓库下载。后续应保存 Gradle dependencyInsight / dependencies 输出和构件校验值。

## 5. 原生库与 ABI 清单（待实证）

| ABI | 文件名 | SHA-256 | 所属依赖/构建任务 | 运行时调用点 | 许可证 | 状态 |
|---|---|---|---|---|---|---|
| arm64-v8a | 待提取 | 待计算 | 待映射 | 待追踪 | 待核 | 未盘点 |
| armeabi-v7a | 待提取 | 待计算 | 待映射 | 待追踪 | 待核 | 未盘点 |

历史检查曾提示 APK 含多项原生库；在重新对照当前基线 APK 前，不把历史数量或文件名当作当前版本事实。

## 6. 每项依赖的完整记录字段

每项依赖最终应补齐：

- 规范名称、Maven 坐标 / 文件名、版本
- 直接依赖或传递依赖
- 声明位置与实际解析路径
- 官方来源、实际下载仓库、上游项目地址
- License / NOTICE / 再分发条件
- AAR/JAR/SO/其他文件的 SHA-256
- ABI 与 APK 内路径（如适用）
- 源码调用入口、JNI 入口、运行时加载入口
- 是否属于播放关键路径
- 是否可镜像、可自行构建或必须保留外部获取
- 麒麟仓库目标位置、更新责任人和回退版本
- 验证构建编号、设备、测试项目和结果

## 7. 迁移顺序建议（尚未执行）

1. 导出当前基线的完整 Gradle 依赖树，识别直接/传递依赖及版本冲突。
2. 对照一份已验证可播放的 APK，提取所有 ABI 的原生库、JAR、DEX 与资源清单并计算 SHA-256。
3. 优先审查 Media3 与 `nextlib-media3ext` 的来源和许可证；暂不升级或替换。
4. 盘点 FFmpeg 及其他原生库的构建来源、许可证和再分发条件。
5. 盘点动态 JAR、QuickJS 和 Python 运行时的下载/加载链路。
6. 只有完成许可证审查和基线回归后，才建立麒麟自己的镜像/构建产物存储。

## 8. 明确不在本阶段执行的事项

- 不修改播放器实现、协议选择、数据源、缓存策略或解码参数。
- 不升级 Media3、NextLib、FFmpeg 或其他播放组件。
- 不删除“看起来没用”的依赖或原生库。
- 不把未经许可的第三方二进制直接复制到麒麟仓库。
- 不将本台账直接合并进 `main`；先独立审阅、补证据。
