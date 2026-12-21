package com.github.tvbox.osc.playback.test;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.github.tvbox.osc.R;
import com.github.tvbox.osc.bean.ParseBean;
import com.github.tvbox.osc.player.MyVideoView;
import com.github.tvbox.osc.player.controller.DebugEngineVodPlaybackControl;
import com.github.tvbox.osc.player.controller.VodController;
import com.github.tvbox.osc.playback.contract.PlaybackControlPort;
import com.github.tvbox.osc.playback.contract.PlaybackRequest;
import com.github.tvbox.osc.playback.controller.DebugVodControllerEventAdapter;
import com.github.tvbox.osc.playback.debug.DebugVodPlaybackSessionCoordinator;
import com.github.tvbox.osc.playback.routing.DebugVodPlaybackRouteFactory;
import com.github.tvbox.osc.playback.debug.DebugVodSurfaceHost;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.PlaybackCompatProfile;
import com.github.tvbox.osc.util.PlayerHelper;
import com.orhanobut.hawk.Hawk;

import org.json.JSONObject;

import master.flame.danmaku.ui.widget.DanmakuView;

import java.net.URI;

public final class DebugVodSurfaceHostTestActivity extends Activity {
    private static final String TAG = "QilinVodSurfaceTest";
    private MyVideoView videoView;
    private DanmakuView danmakuView;
    private VodController controller;
    private EditText urlInput;
    private TextView status;
    private TextView events;
    private DebugVodPlaybackSessionCoordinator coordinator;
    private PlaybackControlPort port;
    private DebugEngineVodPlaybackControl control;
    private DebugVodSurfaceHost surfaceHost;
    private DebugVodPlaybackRouteFactory routeFactory;

    @Override protected void onCreate(Bundle state) {
        // The controller layout uses ?attr/color_theme; the application base theme does not define it.
        // Match the app's themed playback pages so the original VodController can inflate in this debug host.
        setTheme(R.style.SummerTheme);
        super.onCreate(state);
        getWindow().getDecorView().setBackgroundColor(Color.BLACK);
        setContentView(buildContent());
        initializeControllerPlayerConfig();
        initializePlaybackRouteFactory();
    }

    private View buildContent() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(12, 16, 22));

        FrameLayout videoLayer = new FrameLayout(this);
        videoView = new MyVideoView(this);
        videoLayer.addView(videoView, new FrameLayout.LayoutParams(-1, -1));
        danmakuView = new DanmakuView(this);
        danmakuView.setVisibility(View.VISIBLE);
        danmakuView.setClickable(false);
        danmakuView.setFocusable(false);
        videoLayer.addView(danmakuView, new FrameLayout.LayoutParams(-1, -1));
        videoView.setDanmuView(danmakuView);
        root.addView(videoLayer, new LinearLayout.LayoutParams(-1, 0, 1f));

        controller = new VodController(this);
        controller.setCanChangePosition(true);
        controller.setEnableInNormal(true);
        controller.setGestureEnabled(true);
        controller.setListener(new VodController.VodControlListener() {
            @Override public void playNext(boolean removeProgress) { append("CONTROLLER_NEXT"); }
            @Override public void playPre() { append("CONTROLLER_PREVIOUS"); }
            @Override public void prepared() { append("CONTROLLER_PREPARED"); }
            @Override public void changeParse(ParseBean bean) { }
            @Override public void updatePlayerCfg() { }
            @Override public void replay(boolean replay) { }
            @Override public void errReplay() { append("CONTROLLER_ERROR"); }
            @Override public void selectSubtitle() { }
            @Override public void selectAudioTrack() { }
            @Override public void openVideo() { }
            @Override public void showDanmuSetting() { }
            @Override public void playStarted() { append("CONTROLLER_FIRST_FRAME"); }
            @Override public void reportWrongSourceAndSwitch() { }
        });
        videoView.setVideoController(controller);

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(8), dp(3), dp(8), dp(3));
        urlInput = new EditText(this);
        urlInput.setSingleLine(true);
        urlInput.setTextColor(Color.WHITE);
        urlInput.setHintTextColor(Color.LTGRAY);
        urlInput.setHint("Progressive MP4 URL");
        urlInput.setText("https://storage.googleapis.com/exoplayer-test-media-0/BigBuckBunny_320x180.mp4");
        panel.addView(urlInput, new LinearLayout.LayoutParams(-1, dp(44)));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        addButton(row, "Prepare", v -> prepare());
        addButton(row, "Play", v -> runControl("play", () -> control.start()));
        addButton(row, "Pause", v -> runControl("pause", () -> control.pause()));
        addButton(row, "Recreate Texture", v -> recreateTexture());
        panel.addView(row, new LinearLayout.LayoutParams(-1, dp(46)));

        status = new TextView(this);
        status.setTextColor(Color.rgb(145, 230, 170));
        status.setTextSize(11);
        panel.addView(status, new LinearLayout.LayoutParams(-1, dp(26)));

        ScrollView scroll = new ScrollView(this);
        events = new TextView(this);
        events.setTextColor(Color.LTGRAY);
        events.setTextSize(10);
        scroll.addView(events);
        panel.addView(scroll, new LinearLayout.LayoutParams(-1, dp(96)));
        root.addView(panel, new LinearLayout.LayoutParams(-1, dp(216)));
        return root;
    }

    /** Match PlayFragment.initPlayerCfg() so the real VodController has its required metadata. */
    private void initializeControllerPlayerConfig() {
        JSONObject config = new JSONObject();
        try {
            config.put("pl", PlayerHelper.availablePlayerType(
                    Hawk.get(HawkConfig.PLAY_TYPE, PlaybackCompatProfile.PLAYER_EXO_HW)));
            config.put("pr", PlaybackCompatProfile.normalizeRenderType(
                    Hawk.get(HawkConfig.PLAY_RENDER, PlaybackCompatProfile.RENDER_SURFACE)));
            config.put("ijk", Hawk.get(HawkConfig.IJK_CODEC, ""));
            config.put("sc", Hawk.get(HawkConfig.PLAY_SCALE, 0));
            config.put("sp", 1.0f);
            config.put("st", 0);
            config.put("et", 0);
            controller.setPlayerConfig(config);
            append("CONTROLLER_CONFIG_INITIALIZED");
        } catch (Exception failure) {
            append("CONTROLLER_CONFIG_FAILED " + failure.getClass().getSimpleName());
        }
    }

    private void createPlaybackSession() {
        DebugVodControllerEventAdapter adapter = new DebugVodControllerEventAdapter(
                new DebugVodControllerEventAdapter.Listener() {
                    @Override public void onStateChanged(int state) { append("ENGINE_STATE=" + state); }
                    @Override public void prepared() { append("ENGINE_PREPARED"); }
                    @Override public void playStarted() { append("ENGINE_FIRST_FRAME"); }
                    @Override public void playNext(boolean removeProgress) { append("ENGINE_COMPLETED"); }
                    @Override public void errReplay() { append("ENGINE_ERROR"); }
                });
        coordinator = new DebugVodPlaybackSessionCoordinator(
                this,
                adapter,
                createdPort -> {
                    surfaceHost = new DebugVodSurfaceHost(videoView, createdPort,
                            new DebugVodSurfaceHost.Listener() {
                                @Override public void onSurfaceAttached() { append("HOST_SURFACE_ATTACHED"); }
                                @Override public void onSurfaceAttachFailed(RuntimeException failure) {
                                    append("HOST_SURFACE_ATTACH_FAILED " + failure.getClass().getSimpleName());
                                }
                            });
                    return surfaceHost;
                },
                new DebugVodPlaybackSessionCoordinator.Listener() {
                    @Override public void onSessionCreated(long sessionId, PlaybackControlPort createdPort) {
                        port = createdPort;
                        control = new DebugEngineVodPlaybackControl(controller, createdPort);
                        append("SESSION_CREATED id=" + sessionId);
                    }
                    @Override public void onSessionCreationFailed(long sessionId, Throwable failure) {
                        append("SESSION_CREATE_FAILED id=" + sessionId + " type=" + failure.getClass().getSimpleName());
                    }
                });
        coordinator.startOrReplace();
    }

    private void initializePlaybackRouteFactory() {
        routeFactory = new DebugVodPlaybackRouteFactory(() -> {
            createPlaybackSession();
            return request -> {
                if (coordinator == null) {
                    throw new IllegalStateException("Debug playback coordinator unavailable");
                }
                if (coordinator.currentPort() == null) coordinator.startOrReplace();
                PlaybackControlPort activePort = coordinator.currentPort();
                if (activePort == null) {
                    throw new IllegalStateException("Debug playback port unavailable");
                }
                port = activePort;
                activePort.prepare(request);
            };
        });
    }

    private void prepare() {
        if (routeFactory == null) { append("PREPARE_REJECTED route_factory_missing"); return; }
        DebugVodPlaybackRouteFactory.RouteResult result = routeFactory.route(
                urlInput.getText().toString().trim(),
                null,
                "debug-surface-host",
                "debug-host-test",
                "progressive-mp4",
                null);
        if (!result.isAccepted()) {
            append("ROUTE_REJECTED reason=" + result.reason() + " legacy=DOIKKI");
        } else if (!result.isDispatched()) {
            RuntimeException failure = result.failure();
            append("ROUTE_ACCEPTED dispatch_failed="
                    + (failure == null ? "unknown" : failure.getClass().getSimpleName()));
        } else {
            append("ROUTE_ACCEPTED engine=MEDIA3 reason=" + result.reason());
        }
    }

    private void recreateTexture() {
        if (surfaceHost == null) { append("RECREATE_REJECTED host_missing"); return; }
        surfaceHost.recreateTextureViewForTest();
        append("TEXTURE_RECREATE_REQUESTED");
    }

    private void runControl(String operation, Runnable action) {
        try {
            if (control == null) throw new IllegalStateException("controller bridge unavailable");
            action.run();
            append(operation.toUpperCase() + "_REQUESTED");
        } catch (RuntimeException failure) {
            append(operation.toUpperCase() + "_FAILED " + failure.getClass().getSimpleName());
        }
    }

    private void append(String message) {
        Log.i(TAG, message);
        if (events != null) {
            events.append(message + "\n");
            int excess = events.length() - 6000;
            if (excess > 0) events.getEditableText().delete(0, excess);
        }
        if (status != null && surfaceHost != null) status.setText(surfaceHost.diagnostics());
    }

    private void addButton(LinearLayout row, String label, View.OnClickListener click) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextSize(10);
        button.setOnClickListener(click);
        row.addView(button, new LinearLayout.LayoutParams(0, -1, 1f));
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    @Override protected void onPause() {
        append("ACTIVITY_ON_PAUSE");
        super.onPause();
    }

    @Override protected void onResume() {
        super.onResume();
        append("ACTIVITY_ON_RESUME");
    }

    @Override protected void onDestroy() {
        if (coordinator != null) coordinator.release();
        append("ACTIVITY_ON_DESTROY");
        super.onDestroy();
    }
}
