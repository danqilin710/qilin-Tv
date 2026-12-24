package com.github.tvbox.osc.ui.activity;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.view.View;
import android.widget.TextView;
import android.app.AlertDialog;

import com.github.tvbox.osc.BuildConfig;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.base.BaseActivity;
import com.github.tvbox.osc.commercial.MonetizationManager;
import com.github.tvbox.osc.ui.dialog.TipDialog;
import com.github.tvbox.osc.ui.tv.Motion;
import com.github.tvbox.osc.util.FastClickCheckUtil;
import com.github.tvbox.osc.util.PlaybackDiagnostics;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.MultiFormatWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 关于页：应用名、版本和 about_content（简介、内容声明、隐私、开源说明）。
 * 设置页整体移除后由它顶替首页右上角入口，匿名统计开关也搬到这里。本轮不提供“检查更新”。
 */
public class AboutActivity extends BaseActivity {

    @Override
    protected int getLayoutResID() {
        return R.layout.activity_about;
    }

    @Override
    protected void init() {
        // 版本号从 BuildConfig 取，避免每次发版手改 strings.xml 造成版本漂移
        TextView version = findViewById(R.id.aboutVersion);
        version.setText(getString(R.string.about_version, BuildConfig.VERSION_NAME));
        TextView aboutContent = findViewById(R.id.aboutContent);
        aboutContent.setText(getString(R.string.about_content).replace("Summer TV", getString(R.string.app_name)));
        findViewById(R.id.aboutScroll).requestFocus();

        View disclaimerBtn = findViewById(R.id.aboutDisclaimer);
        View updateBtn = findViewById(R.id.aboutUpdate);
        View diagnosticsBtn = findViewById(R.id.aboutDiagnostics);
        TextView analytics = findViewById(R.id.aboutAnalytics);
        View.OnFocusChangeListener buttonFocus = (v, hasFocus) -> {
            if (hasFocus) Motion.focusButton(v);
            else Motion.unfocus(v);
        };
        disclaimerBtn.setOnFocusChangeListener(buttonFocus);
        updateBtn.setOnFocusChangeListener(buttonFocus);
        diagnosticsBtn.setOnFocusChangeListener(buttonFocus);
        analytics.setOnFocusChangeListener(buttonFocus);

        disclaimerBtn.setOnClickListener(v -> {
            FastClickCheckUtil.check(v);
            com.github.tvbox.osc.ui.dialog.DisclaimerDialog.showReadOnly(this);
        });

        updateBtn.setOnClickListener(v -> {
            FastClickCheckUtil.check(v);
            com.github.tvbox.osc.update.UpdateManager.checkManually(this);
        });

        diagnosticsBtn.setOnClickListener(v -> {
            FastClickCheckUtil.check(v);
            showCrashQrDialog();
        });

        updateAnalyticsText(analytics);
        analytics.setOnClickListener(v -> {
            FastClickCheckUtil.check(v);
            if (MonetizationManager.analyticsAllowed()) {
                MonetizationManager.get().setAnalyticsConsent(false);
                updateAnalyticsText(analytics);
                return;
            }
            // 开启前必须展示采集说明并由用户确认，与原设置页行为一致
            final TipDialog[] holder = new TipDialog[1];
            holder[0] = new TipDialog(this,
                    getString(R.string.dia_analytics_desc),
                    getString(R.string.mn_analytics_on),
                    getString(R.string.hm_cancel),
                    new TipDialog.OnListener() {
                        @Override
                        public void left() {
                            MonetizationManager.get().setAnalyticsConsent(true);
                            updateAnalyticsText(analytics);
                            holder[0].dismiss();
                        }

                        @Override
                        public void right() {
                            holder[0].dismiss();
                        }

                        @Override
                        public void cancel() {
                        }
                    });
            holder[0].show();
        });
    }

    /**
     * Shows the newest local crash stack as automatically rotating plain-text QR pages.
     * No clipboard, network access, or remote-control paging is required.
     */
    private void showCrashQrDialog() {
        String crash = PlaybackDiagnostics.readRecentCrash(this, 3600);
        List<String> pages = splitQrPages(crash, 620);
        if (pages.isEmpty()) pages.add("暂无崩溃堆栈内容");

        int padding = dp(16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(padding, padding, padding, padding);

        TextView hint = new TextView(this);
        hint.setGravity(Gravity.CENTER);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        hint.setTextColor(Color.BLACK);
        hint.setText("请用手机相机扫描，二维码每 7 秒自动切换");
        root.addView(hint, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        ImageView qrView = new ImageView(this);
        qrView.setBackgroundColor(Color.WHITE);
        qrView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams imageParams = new LinearLayout.LayoutParams(dp(360), dp(360));
        imageParams.topMargin = dp(8);
        imageParams.bottomMargin = dp(8);
        root.addView(qrView, imageParams);

        TextView pageLabel = new TextView(this);
        pageLabel.setGravity(Gravity.CENTER);
        pageLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        pageLabel.setTextColor(Color.BLACK);
        root.addView(pageLabel, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        Handler handler = new Handler(Looper.getMainLooper());
        final int[] pageIndex = {0};
        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("手机扫码读取崩溃堆栈")
                .setView(root)
                .setNegativeButton("关闭", null)
                .create();

        Runnable renderPage = new Runnable() {
            @Override
            public void run() {
                int index = pageIndex[0];
                String payload = "QilinTV 崩溃堆栈 第" + (index + 1) + "/" + pages.size()
                        + "页\\n" + pages.get(index);
                try {
                    Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
                    hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
                    hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.L);
                    hints.put(EncodeHintType.MARGIN, 2);
                    com.google.zxing.common.BitMatrix matrix = new MultiFormatWriter()
                            .encode(payload, BarcodeFormat.QR_CODE, 640, 640, hints);
                    Bitmap bitmap = Bitmap.createBitmap(640, 640, Bitmap.Config.RGB_565);
                    for (int y = 0; y < 640; y++) {
                        for (int x = 0; x < 640; x++) {
                            bitmap.setPixel(x, y, matrix.get(x, y) ? Color.BLACK : Color.WHITE);
                        }
                    }
                    qrView.setImageBitmap(bitmap);
                    pageLabel.setText("第 " + (index + 1) + " / " + pages.size()
                            + " 页    自动切换中");
                } catch (Exception error) {
                    pageLabel.setText("二维码生成失败：" + error.getClass().getSimpleName());
                }
                pageIndex[0] = (index + 1) % pages.size();
                if (dialog.isShowing() && pages.size() > 1) {
                    handler.postDelayed(this, 7000L);
                }
            }
        };
        dialog.setOnDismissListener(ignored -> handler.removeCallbacks(renderPage));
        dialog.show();
        renderPage.run();
    }

    private List<String> splitQrPages(String text, int maxChars) {
        List<String> pages = new ArrayList<>();
        if (text == null || text.isEmpty()) return pages;
        for (int start = 0; start < text.length();) {
            int end = Math.min(text.length(), start + maxChars);
            if (end < text.length() && end > start
                    && Character.isHighSurrogate(text.charAt(end - 1))) {
                end--;
            }
            pages.add(text.substring(start, end));
            start = end;
        }
        return pages;
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void updateAnalyticsText(TextView view) {
        view.setText(getString(R.string.about_analytics,
                MonetizationManager.analyticsAllowed() ? "已开启" : "已关闭"));
    }
}
