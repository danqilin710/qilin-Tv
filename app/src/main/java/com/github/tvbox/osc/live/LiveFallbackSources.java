package com.github.tvbox.osc.live;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 外部直播补充列表。仅作为当前内置 / 远程列表之后的附加线路池。
 * 顺序固定为高速测试、原版补充、备用整理；不覆盖仓库中的原始列表文件。
 */
final class LiveFallbackSources {

    static final class Source {
        final String id;
        final String url;
        final String cacheFile;

        Source(String id, String url, String cacheFile) {
            this.id = id;
            this.url = url;
            this.cacheFile = cacheFile;
        }
    }

    static final List<Source> ORDERED = Collections.unmodifiableList(Arrays.asList(
            new Source("live-fast-test",
                    "https://cdn.jsdelivr.net/gh/danqilin710/tvbox-config@main/qilin_live_fast_test.txt",
                    "live_fallback_fast_test.txt"),
            new Source("live-v2",
                    "https://cdn.jsdelivr.net/gh/danqilin710/tvbox-config@main/qilin_live_v2.txt",
                    "live_fallback_v2.txt"),
            new Source("live-backup",
                    "https://cdn.jsdelivr.net/gh/danqilin710/tvbox-config@main/qilin_live_backup.txt",
                    "live_fallback_backup.txt")
    ));

    private LiveFallbackSources() {
    }
}
