package com.github.tvbox.osc.playback.test;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.util.Log;

import com.github.tvbox.osc.playback.contract.PlaybackEngine;
import com.github.tvbox.osc.playback.contract.PlaybackListener;
import com.github.tvbox.osc.playback.contract.PlaybackRequest;
import com.github.tvbox.osc.playback.contract.PlaybackSnapshot;
import com.github.tvbox.osc.playback.engine.Media3VodEngineAdapter;

import java.net.URI;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Debug-only isolated host for validating Media3VodEngineAdapter inside QilinTV.
 * It is deliberately independent from PlayActivity and PlayFragment.
 */
public final class VodEngineHostTestActivity extends Activity implements SurfaceHolder.Callback {
    private static final String TAG = "QilinVodHostTest";
    private static final String EXTRA_URL = "url";

    private final AtomicBoolean destroyed = new AtomicBoolean(false);
    private EditText urlInput;
    private EditText headersInput;
    private TextView statusView;
    private TextView eventView;
    private SurfaceView surfaceView;
    private PlaybackEngine engine;
    private boolean surfaceReady;
    private boolean releasePending;
    private PlaybackSnapshot.State lastLoggedState;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().getDecorView().setBackgroundColor(Color.rgb(18, 22, 28));
        setContentView(createContent());

        String suppliedUrl = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_URL);
        if (suppliedUrl != null) urlInput.setText(suppliedUrl);

        surfaceView.getHolder().addCallback(this);
        createEngine();
    }

    private View createContent() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(12), dp(18), dp(12));
        root.setBackgroundColor(Color.rgb(18, 22, 28));

        TextView title = new TextView(this);
        title.setText("麒麟 TV · Progressive VOD Engine Host Test");
        title.setTextColor(Color.WHITE);
        title.setTextSize(20);
        root.addView(title, new LinearLayout.LayoutParams(-1, dp(36)));

        statusView = new TextView(this);
        statusView.setTextColor(Color.rgb(130, 220, 170));
        statusView.setTextSize(14);
        statusView.setText("Engine: starting");
        root.addView(statusView, new LinearLayout.LayoutParams(-1, dp(30)));

        AspectRatioFrameLayout videoFrame = new AspectRatioFrameLayout(this, 16f / 9f);
        videoFrame.setBackgroundColor(Color.BLACK);
        surfaceView = new SurfaceView(this);
        surfaceView.setFocusable(false);
        videoFrame.addView(surfaceView,
                new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        root.addView(videoFrame, new LinearLayout.LayoutParams(-1, dp(250)));

        urlInput = new EditText(this);
        urlInput.setSingleLine(true);
        urlInput.setTextColor(Color.WHITE);
        urlInput.setHintTextColor(Color.LTGRAY);
        urlInput.setHint("Progressive HTTP(S) VOD URL");
        urlInput.setTextSize(14);
        urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        root.addView(urlInput, new LinearLayout.LayoutParams(-1, dp(48)));

        headersInput = new EditText(this);
        headersInput.setTextColor(Color.WHITE);
        headersInput.setHintTextColor(Color.LTGRAY);
        headersInput.setHint("Optional HTTP headers, one per line: Name: value");
        headersInput.setTextSize(13);
        headersInput.setMinLines(2);
        headersInput.setMaxLines(3);
        headersInput.setGravity(Gravity.TOP);
        root.addView(headersInput, new LinearLayout.LayoutParams(-1, dp(72)));

        addButtonRow(root,
                button("Prepare", v -> prepare()),
                button("Play", v -> invoke("play", e -> e.play())),
                button("Pause", v -> invoke("pause", e -> e.pause())),
                button("Seek +30s", v -> seekForward()));
        addButtonRow(root,
                button("Stop", v -> invoke("stop", e -> e.stop())),
                button("Clear Surface", v -> clearSurface()),
                button("Attach Surface", v -> attachSurface()),
                button("Release", v -> releaseEngine()));
        addButtonRow(root,
                button("Recreate Engine", v -> createEngine()));

        ScrollView logScroll = new ScrollView(this);
        eventView = new TextView(this);
        eventView.setTextColor(Color.rgb(205, 210, 218));
        eventView.setTextSize(12);
        eventView.setText("Diagnostic events appear here. Source URLs and header values are not logged.\n");
        logScroll.addView(eventView);
        root.addView(logScroll, new LinearLayout.LayoutParams(-1, 0, 1f));
        return root;
    }

    /**
     * Keeps the debug preview surface at the selected video aspect ratio.
     * The current public smoke-test clip is 16:9; production playback is untouched.
     */
    private static final class AspectRatioFrameLayout extends FrameLayout {
        private final float aspectRatio;

        AspectRatioFrameLayout(android.content.Context context, float aspectRatio) {
            super(context);
            if (aspectRatio <= 0f) throw new IllegalArgumentException("aspectRatio must be positive");
            this.aspectRatio = aspectRatio;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = MeasureSpec.getSize(widthMeasureSpec);
            int height = MeasureSpec.getSize(heightMeasureSpec);
            int childWidth = width;
            int childHeight = height;

            if (width > 0 && height > 0) {
                if (width / (float) height > aspectRatio) {
                    childWidth = Math.round(height * aspectRatio);
                } else {
                    childHeight = Math.round(width / aspectRatio);
                }
            }

            int childWidthSpec = MeasureSpec.makeMeasureSpec(childWidth, MeasureSpec.EXACTLY);
            int childHeightSpec = MeasureSpec.makeMeasureSpec(childHeight, MeasureSpec.EXACTLY);
            if (getChildCount() > 0) {
                getChildAt(0).measure(childWidthSpec, childHeightSpec);
            }
            setMeasuredDimension(
                    resolveSize(width, widthMeasureSpec),
                    resolveSize(height, heightMeasureSpec));
        }

        @Override
        protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            if (getChildCount() == 0) return;
            View child = getChildAt(0);
            int childLeft = (right - left - child.getMeasuredWidth()) / 2;
            int childTop = (bottom - top - child.getMeasuredHeight()) / 2;
            child.layout(childLeft, childTop,
                    childLeft + child.getMeasuredWidth(),
                    childTop + child.getMeasuredHeight());
        }
    }

    private interface EngineAction { void run(PlaybackEngine engine); }

    private Button button(String label, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextSize(12);
        button.setOnClickListener(listener);
        return button;
    }

    private void addButtonRow(LinearLayout root, Button... buttons) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (Button button : buttons) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(48), 1f);
            params.setMargins(dp(2), dp(1), dp(2), dp(1));
            row.addView(button, params);
        }
        root.addView(row, new LinearLayout.LayoutParams(-1, dp(50)));
    }

    private void createEngine() {
        if (destroyed.get() || engine != null || releasePending) {
            append("ENGINE_CREATE_SKIPPED active=" + (engine != null) + " releasePending=" + releasePending);
            return;
        }
        try {
            engine = new Media3VodEngineAdapter(getApplicationContext(), new PlaybackListener() {
                @Override
                public void onSnapshotChanged(PlaybackSnapshot snapshot) {
                    updateSnapshot(snapshot);
                }

                @Override
                public void onFirstFrameRendered() {
                    append("FIRST_FRAME_RENDERED");
                }

                @Override
                public void onError(int errorCode, String errorCodeName, String safeMessage) {
                    append("PLAYER_ERROR code=" + errorCode + " name=" + safe(errorCodeName)
                            + " message=" + safe(safeMessage));
                }

                @Override
                public void onReleased() {
                    releasePending = false;
                    append("ENGINE_RELEASED cleanupComplete=true");
                    setStatus("Engine: released; safe to recreate");
                }
            });
            append("ENGINE_CREATED adapter=Media3VodEngineAdapter");
            setStatus("Engine: created");
            if (surfaceReady) attachSurface();
        } catch (Throwable failure) {
            engine = null;
            append("ENGINE_CREATE_FAILED type=" + failure.getClass().getName()
                    + " message=" + safe(failure.getMessage()));
            setStatus("Engine creation failed: " + failure.getClass().getSimpleName());
            Log.e(TAG, "Engine creation failed", failure);
        }
    }

    private void prepare() {
        if (engine == null) {
            append("PREPARE_REJECTED engineUnavailable=true");
            return;
        }
        String rawUrl = urlInput.getText().toString().trim();
        try {
            URI uri = URI.create(rawUrl);
            PlaybackRequest.Builder builder = PlaybackRequest.progressiveVod(
                    uri, "host-test-content", "host-test-source", "host-test-variant");
            String rawHeaders = headersInput.getText().toString();
            for (String line : rawHeaders.split("\\r?\\n")) {
                if (line.trim().isEmpty()) continue;
                int separator = line.indexOf(':');
                if (separator <= 0) throw new IllegalArgumentException("Each header must use Name: value");
                builder.header(line.substring(0, separator).trim(), line.substring(separator + 1).trim());
            }
            engine.prepare(builder.build());
            append("PREPARE_REQUESTED scheme=" + safe(uri.getScheme()) + " hostPresent=" + (uri.getHost() != null));
            setStatus("Engine: prepare requested");
        } catch (Throwable failure) {
            append("PREPARE_FAILED type=" + failure.getClass().getSimpleName()
                    + " message=" + safe(failure.getMessage()));
            setStatus("Prepare failed: " + failure.getClass().getSimpleName());
        }
    }

    private void invoke(String operation, EngineAction action) {
        PlaybackEngine current = engine;
        if (current == null) {
            append(operation.toUpperCase() + "_REJECTED engineUnavailable=true");
            return;
        }
        try {
            action.run(current);
            append(operation.toUpperCase() + "_REQUESTED");
        } catch (Throwable failure) {
            append(operation.toUpperCase() + "_FAILED type=" + failure.getClass().getSimpleName()
                    + " message=" + safe(failure.getMessage()));
        }
    }

    private void seekForward() {
        PlaybackEngine current = engine;
        if (current == null) {
            append("SEEK_REJECTED engineUnavailable=true");
            return;
        }
        try {
            PlaybackSnapshot snapshot = current.snapshot();
            long target = snapshot.positionMs() + 30_000L;
            if (snapshot.durationMs() > 0L) target = Math.min(target, Math.max(0L, snapshot.durationMs() - 1L));
            current.seekTo(target);
            append("SEEK_REQUESTED offsetMs=30000 targetMs=" + target);
        } catch (Throwable failure) {
            append("SEEK_FAILED type=" + failure.getClass().getSimpleName()
                    + " message=" + safe(failure.getMessage()));
        }
    }

    private void clearSurface() {
        invoke("clearSurface", PlaybackEngine::clearSurface);
    }

    private void attachSurface() {
        PlaybackEngine current = engine;
        Surface surface = surfaceView == null ? null : surfaceView.getHolder().getSurface();
        if (current == null || surface == null || !surface.isValid()) {
            append("ATTACH_SURFACE_REJECTED engineAvailable=" + (current != null)
                    + " surfaceValid=" + (surface != null && surface.isValid()));
            return;
        }
        try {
            current.attachSurface(surface);
            append("SURFACE_ATTACHED valid=true");
        } catch (Throwable failure) {
            append("ATTACH_SURFACE_FAILED type=" + failure.getClass().getSimpleName()
                    + " message=" + safe(failure.getMessage()));
        }
    }

    private void releaseEngine() {
        PlaybackEngine current = engine;
        if (current == null || releasePending) {
            append("RELEASE_SKIPPED engineAvailable=" + (current != null)
                    + " releasePending=" + releasePending);
            return;
        }
        engine = null;
        releasePending = true;
        try {
            current.release();
            append("RELEASE_REQUESTED async=true");
            setStatus("Engine: release pending");
        } catch (Throwable failure) {
            releasePending = false;
            append("RELEASE_FAILED type=" + failure.getClass().getSimpleName()
                    + " message=" + safe(failure.getMessage()));
        }
    }

    private void updateSnapshot(PlaybackSnapshot snapshot) {
        String summary = "Engine: " + snapshot.state()
                + " | position=" + snapshot.positionMs() + "ms"
                + " | buffered=" + snapshot.bufferedPositionMs() + "ms"
                + " | duration=" + snapshot.durationMs() + "ms"
                + " | playing=" + snapshot.isPlaying();
        setStatus(summary);
        if (lastLoggedState != snapshot.state()) {
            lastLoggedState = snapshot.state();
            append("STATE " + summary);
        }
    }

    private void setStatus(String value) {
        if (!destroyed.get() && statusView != null) statusView.setText(value);
    }

    private void append(String message) {
        Log.i(TAG, message);
        if (destroyed.get() || eventView == null) return;
        String current = eventView.getText().toString();
        String[] lines = (current + message + "\n").split("\\n");
        StringBuilder bounded = new StringBuilder();
        int start = Math.max(0, lines.length - 80);
        for (int i = start; i < lines.length; i++) {
            if (!lines[i].isEmpty()) bounded.append(lines[i]).append('\n');
        }
        eventView.setText(bounded.toString());
    }

    private static String safe(String value) {
        if (value == null) return "none";
        return value.replaceAll("[\\r\\n]", " ").replaceAll("https?://\\S+", "[url-redacted]");
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        append("SURFACE_CREATED valid=" + holder.getSurface().isValid());
        attachSurface();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        append("SURFACE_CHANGED width=" + width + " height=" + height);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        append("SURFACE_DESTROYED");
        if (engine != null) invoke("surfaceDetach", PlaybackEngine::clearSurface);
    }

    @Override
    protected void onDestroy() {
        destroyed.set(true);
        PlaybackEngine current = engine;
        engine = null;
        if (current != null) {
            try {
                current.release();
            } catch (Throwable failure) {
                Log.e(TAG, "Engine release during Activity destruction failed", failure);
            }
        }
        super.onDestroy();
    }
}
