package com.github.tvbox.osc.util;

import android.content.res.AssetManager;

import com.github.tvbox.osc.base.App;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

public final class EpgUtil {
    private static volatile Map<String, JsonObject> epgHashMap = Collections.emptyMap();
    private static volatile boolean initialized = false;

    private EpgUtil() {
    }

    /**
     * Build the EPG index off the UI thread. Readers see either the old empty
     * snapshot or the complete new snapshot, never a partially-mutated map.
     */
    public static synchronized void init() {
        if (initialized) return;

        HashMap<String, JsonObject> newIndex = new HashMap<>();
        try {
            AssetManager assetManager = App.getInstance().getAssets();
            StringBuilder builder = new StringBuilder();
            try (InputStreamReader inputStreamReader =
                         new InputStreamReader(assetManager.open("epg_data.json"), "UTF-8");
                 BufferedReader reader = new BufferedReader(inputStreamReader)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    builder.append(line);
                }
            }

            if (builder.length() > 0) {
                JsonObject document = new Gson().fromJson(builder.toString(), JsonObject.class);
                if (document != null && document.has("epgs") && document.get("epgs").isJsonArray()) {
                    for (JsonElement element : document.getAsJsonArray("epgs")) {
                        if (!element.isJsonObject()) continue;
                        JsonObject item = element.getAsJsonObject();
                        if (!item.has("name") || item.get("name").isJsonNull()) continue;
                        String[] names = item.get("name").getAsString().trim().split(",");
                        for (String name : names) {
                            String key = name.trim();
                            if (!key.isEmpty()) newIndex.put(key, item);
                        }
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            LOG.e("EPG index initialization failed: " + e.getMessage());
        }

        epgHashMap = Collections.unmodifiableMap(newIndex);
        initialized = true;
        LOG.i("EPG index ready: " + newIndex.size() + " aliases");
    }

    public static boolean isReady() {
        return initialized;
    }

    public static String[] getEpgInfo(String channelName) {
        try {
            JsonObject item = epgHashMap.get(channelName);
            if (item != null && item.has("logo") && item.has("epgid")) {
                return new String[]{
                        item.get("logo").getAsString(),
                        item.get("epgid").getAsString()
                };
            }
        } catch (Exception ex) {
            LOG.e("EPG lookup failed: " + ex.getMessage());
        }
        return null;
    }
}
