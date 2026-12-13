# QilinTV 质量事件体系 v1.0（第一阶段落地）

## 目标与边界

本阶段在 `test/vod-playback-optimization-full-observability` 上增加独立质量事件记录。它只负责追加本机观测数据，不参与当前选源排序，不改变播放器、网络请求、缓冲、重试或自动换源策略。

## 存储隔离与旧数据兼容

- 新事件使用独立 Hawk 键：`qilin_quality_events_v1`。
- 旧 `site_quality` 键不删除、不清空、不重写、不迁移、不覆盖。
- 不把旧的 `s/f/ms/cf/sf/coolUntil/searchCoolUntil` 反向伪造为新事件。
- 新事件最多保留最近 2,000 条；超出时只裁剪新事件队列最旧记录。
- `QualityStats` 按 Search / Detail / Probe / Playback 四个维度聚合；`QualityRepository.snapshot()` 提供旧评分与新统计的只读联合快照及样本置信度。
- 新事件写入由单线程后台执行器异步持久化，避免在首帧/播放器回调线程同步写盘。
- 事件持久化是辅助遥测；进程被强制终止时，最后一批尚未刷盘的事件可能丢失。

## 事件模型

`QualityEvent` 当前包含：

- `eventId`：UUID。
- `type`：事件类型。
- `sourceKey` / `lineKey`：站点与线路标识。
- `startedAt` / `finishedAt` / `durationMs`：事件时间和耗时。
- `result` / `reason`：受限字符集的结果与原因标记。
- `schemaVersion`：当前为 1。

不记录完整播放 URL、Cookie、请求头、播放令牌、用户标识或设备标识。

## 已接入写入点

| 质量维度 | 事件类型 | 当前接入点 |
|---|---|---|
| Search | SEARCH_SUCCESS / SEARCH_FAILURE | SourceViewModel 普通搜索、快速搜索；SourceFetcher 搜索；Spider/HTTP 成功与异常路径 |
| Detail | DETAIL_SUCCESS / DETAIL_FAILURE | SourceViewModel 详情请求；SourceFetcher 详情请求；PlayFragment 候选站点详情失败/超时 |
| Probe | PROBE_SUCCESS / PROBE_FAILURE | StreamProbe 每条实际探测线路一次；DetailActivity 每条详情页线路一次。旧 SiteQualityStore 记分仍按原路径执行。|
| Probe | PROBE_UNVERIFIABLE / PROBE_CANCELLED | StreamProbe 无法验证、探测取消路径 |
| Playback | PLAYBACK_FIRST_FRAME | PlayFragment 首帧回调 |
| Playback | PLAYBACK_STABLE | PlayFragment 现有 10 秒稳定播放回调 |
| Playback | PLAYBACK_FAILURE | PlayFragment 当前播放重试耗尽的失败记账点 |
| Playback | PLAYBACK_START_TIMEOUT | PlayFragment 起播 watchdog 超时 |

## 兼容策略

1. 旧质量评分仍按原来的 `SiteQualityStore` 逻辑工作；新事件不接管评分。
2. 新事件与旧统计并行记录，两个存储键完全独立。
3. 回滚新模块只需移除新事件调用与类，不需要回滚或重建 `site_quality`。
4. 新事件 schema 通过 `schemaVersion` 版本化；后续升级应新增兼容读取，不应覆盖旧事件。
5. 目前不对旧质量记录做清理或数据迁移。

## 当前已知限制（不隐藏）

- 这是 v1.0 第一阶段的可运行落地，不等同于最终完整评分模型。
- `eventId` 使用 UUID，但目前没有跨回调业务幂等键；重复回调仍可能形成多条独立事件。
- 当前只有只读 `QualityRepository`，没有新 `QualityRanker`；新统计不会影响排序。
- 搜索/详情大部分事件目前记录响应结果，耗时暂为 0；尚未统一覆盖所有解析阶段和网络阶段时延。
- `PLAYBACK_BUFFER_STALL` 已预留，但尚未接入完整的卡顿开始/恢复状态机与累计时长。
- 播放器网络、HLS manifest/segment、解码、渲染错误尚未全部映射为细分事件。
- 旧 `SiteQualityStore` 仍然执行原有记分和清除语义；包括探测成功清除旧熔断状态、首帧成功写旧成功分等。为避免本阶段改变选源行为，暂不调整旧评分写入逻辑。新事件统计不会继承这些跨维度清除语义。
- 候选站点详情失败在新事件中记为 DETAIL_FAILURE；旧兼容评分路径仍保留原有调用行为，后续需要单独评估是否修正，避免影响当前排序。

## 风险评估

**总体风险：低—中。**

- 播放行为风险：低。没有修改播放器选择、DataSource、超时、连接池、缓冲参数、重试或换源策略。
- 旧数据风险：低。没有写入 `site_quality` 的新 schema，也没有清空/迁移旧键。
- 运行时风险：低—中。新增 Gson 序列化和异步 Hawk 写入；写入异常被隔离，不向播放调用方抛出。
- 资源风险：低。最多保存 2,000 条新事件；写入线程单例、后台执行。
- 统计准确性风险：中。当前部分结果只代表请求响应，不等同于内容可播；去重、耗时、缓冲状态机和播放器错误分类仍待后续阶段完成。

## 验收建议

- 确认 APK 构建成功、安装和播放行为与当前观测分支一致。
- 连续播放超过 10 秒，确认出现 PLAYBACK_FIRST_FRAME 与 PLAYBACK_STABLE。
- 搜索、详情、探测分别产生对应事件，不把详情请求写成新 SEARCH 事件。
- 人为取消探测时不增加 PROBE_FAILURE。
- 检查新事件只写入 `qilin_quality_events_v1`，旧 `site_quality` 内容保持原样。
- 本阶段不比较新评分，也不启用新事件驱动的自动选源。

## Logcat 只读观测出口（v1.0.1）

- 事件写入后输出一条 `QILIN_QUALITY_EVENT`，字段包括 eventId、type、sourceKey、lineKey、result、reason、durationMs、finishedAt 和内存缓存条数。
- 过滤命令：`adb logcat -v time -s QILIN_QUALITY_EVENT:I`。
- 该日志不包含完整 URL、Cookie、请求头、搜索词、播放令牌或用户/设备标识。
- 日志中的缓存条数表示本次进程内事件缓存，不等于磁盘已完成持久化；Hawk 写入仍由后台线程异步执行。
- 探测取消若发生在 HTTP/HLS 探测进行期间，会在探测返回后优先记录 `PROBE_CANCELLED` 并退出，不进入 `PROBE_FAILURE` 记账分支。
- 该出口只用于观察，不改变评分、排序、网络请求或播放器行为。

## 自动选源接管门槛

当前版本不启用新评分接管。必须先补齐并验证搜索/详情耗时、播放卡顿开始/恢复与累计时长、事件去重及线路级归因；随后以相同候选集并行比较旧排序与新影子排序。至少覆盖多站点、多线路、不同时间段的重复测试，并以实际首帧耗时、10 秒稳定率、重缓冲次数/累计时长、播放失败率作为结果指标。只有新排序在独立样本上稳定优于旧排序，且没有明显回归，才单独启用可回滚的接管开关；否则继续影子运行。
