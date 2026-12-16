package com.github.tvbox.osc.live;

import com.github.tvbox.osc.bean.LiveChannelGroup;
import com.github.tvbox.osc.bean.LiveChannelItem;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class LiveFallbackSourcesTest {

    @Test
    public void externalListsKeepTheApprovedFallbackOrder() {
        List<LiveFallbackSources.Source> sources = LiveFallbackSources.ORDERED;
        assertEquals(3, sources.size());
        assertEquals(Arrays.asList("live-fast-test", "live-v2", "live-backup"),
                Arrays.asList(sources.get(0).id, sources.get(1).id, sources.get(2).id));
        assertTrue(sources.get(0).url.endsWith("/qilin_live_fast_test.txt"));
        assertTrue(sources.get(1).url.endsWith("/qilin_live_v2.txt"));
        assertTrue(sources.get(2).url.endsWith("/qilin_live_backup.txt"));
        for (LiveFallbackSources.Source source : sources) {
            assertTrue(source.url.startsWith("https://cdn.jsdelivr.net/"));
            assertTrue(source.cacheFile.startsWith("live_fallback_"));
        }
    }

    @Test
    public void sourceDefinitionsAreImmutable() {
        try {
            LiveFallbackSources.ORDERED.clear();
            throw new AssertionError("source order must be immutable");
        } catch (UnsupportedOperationException expected) {
            // expected
        }
    }

    @Test
    public void externalFallbackLinesDoNotPreemptExistingLines() {
        List<LiveSourceParser.Entry> entries = new ArrayList<>();
        entries.addAll(LiveSourceParser.parse("央视,#genre#\nCCTV-1,http://primary/1.m3u8\n"));
        String[] fallbackUrls = {
                "http://fast/1.m3u8",
                "http://v2/1.m3u8",
                "http://backup/1.m3u8"
        };
        for (int i = 0; i < LiveFallbackSources.ORDERED.size(); i++) {
            entries.addAll(LiveSourceParser.parse(
                    "央视,#genre#\nCCTV-1," + fallbackUrls[i] + "\n"));
        }

        List<LiveChannelGroup> groups = LiveGroupNormalizer.build(entries, "线路%d");
        LiveChannelItem channel = null;
        for (LiveChannelGroup group : groups) {
            for (LiveChannelItem item : group.getLiveChannels()) {
                if ("CCTV-1综合".equals(item.getChannelName())) channel = item;
            }
        }
        assertNotNull(channel);
        assertEquals(Arrays.asList(
                "http://primary/1.m3u8",
                "http://fast/1.m3u8",
                "http://v2/1.m3u8",
                "http://backup/1.m3u8"), channel.getChannelUrls());
    }
}
