package com.github.tvbox.osc.ui.activity;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.ScrollView;
import android.widget.TextView;
import android.graphics.Typeface;
import android.app.AlertDialog;

import com.github.tvbox.osc.BuildConfig;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.base.BaseActivity;
import com.github.tvbox.osc.commercial.MonetizationManager;
import com.github.tvbox.osc.ui.dialog.TipDialog;
import com.github.tvbox.osc.ui.tv.Motion;
import com.github.tvbox.osc.util.FastClickCheckUtil;
import com.github.tvbox.osc.util.PlaybackDiagnostics;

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
            String diagnosticText = PlaybackDiagnostics.readRecent(this, 16000);
            TextView content = new TextView(this);
            content.setText(diagnosticText);
            content.setTextIsSelectable(true);
            content.setTextSize(12);
            int padding = (int) (16 * getResources().getDisplayMetrics().density);
            content.setPadding(padding, padding, padding, padding);
            ScrollView scroll = new ScrollView(this);
            scroll.setFillViewport(true);
            scroll.addView(content);
            AlertDialog dialog = new AlertDialog.Builder(this)
                    .setTitle("最近播放诊断（仅保存在本机）")
                    .setView(scroll)
                    .setPositiveButton("复制诊断", (d, which) -> {
                        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                        if (clipboard != null) {
                            clipboard.setPrimaryClip(ClipData.newPlainText("QilinTV playback diagnostics", diagnosticText));
                        }
                    })
                    .setNeutralButton("单独显示崩溃堆栈", (d, which) -> showCrashStackAutoPages())
                    .setNegativeButton("关闭", null)
                    .create();
            dialog.show();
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
     * Show crash stack pages with both remote-operable buttons and a slow automatic
     * advance. This avoids depending on ScrollView/DPAD scrolling on older TV firmware.
     */
    private void showCrashStackAutoPages() {
        String crashText = PlaybackDiagnostics.readRecentCrash(this, 60000);
        String[] lines = crashText.split("\\r?\\n", -1);
        final int linesPerPage = 8;
        final long pageDurationMs = 10000L;
        final int pageCount = Math.max(1, (lines.length + linesPerPage - 1) / linesPerPage);

        TextView pageContent = new TextView(this);
        pageContent.setTextColor(0xFFFFFFFF);
        pageContent.setTextSize(14);
        pageContent.setTypeface(Typeface.MONOSPACE);
        pageContent.setTextIsSelectable(false);
        int padding = (int) (18 * getResources().getDisplayMetrics().density);
        pageContent.setPadding(padding, padding, padding, padding);

        final int[] pageIndex = new int[]{0};
        Runnable renderPage = () -> {
            int startLine = pageIndex[0] * linesPerPage;
            int endLine = Math.min(lines.length, startLine + linesPerPage);
            StringBuilder page = new StringBuilder();
            page.append("第 ").append(pageIndex[0] + 1).append(" / ")
                    .append(pageCount).append(" 页");
            if (pageCount > 1) {
                page.append("    可用遥控器选择上一页/下一页；也会每 10 秒自动翻页");
            }
            page.append("\\n\\n");
            for (int i = startLine; i < endLine; i++) {
                page.append(lines[i]).append('\\n');
            }
            pageContent.setText(page.toString());
        };
        renderPage.run();

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("崩溃堆栈分页查看")
                .setView(pageContent)
                .setNegativeButton("关闭", null)
                .setNeutralButton("上一页", null)
                .setPositiveButton("下一页", null)
                .create();

        Handler handler = new Handler(Looper.getMainLooper());
        Runnable advancePage = new Runnable() {
            @Override
            public void run() {
                if (!dialog.isShowing() || pageIndex[0] >= pageCount - 1) return;
                pageIndex[0]++;
                renderPage.run();
                if (pageIndex[0] < pageCount - 1) {
                    handler.postDelayed(this, pageDurationMs);
                }
            }
        };
        Runnable scheduleAutoAdvance = () -> {
            handler.removeCallbacks(advancePage);
            if (dialog.isShowing() && pageIndex[0] < pageCount - 1) {
                handler.postDelayed(advancePage, pageDurationMs);
            }
        };

        dialog.setOnDismissListener(ignored -> handler.removeCallbacks(advancePage));
        dialog.setOnShowListener(ignored -> {
            if (dialog.getWindow() != null) {
                int width = (int) (getResources().getDisplayMetrics().widthPixels * 0.90f);
                int height = (int) (getResources().getDisplayMetrics().heightPixels * 0.82f);
                dialog.getWindow().setLayout(width, height);
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                if (pageIndex[0] > 0) {
                    pageIndex[0]--;
                    renderPage.run();
                    scheduleAutoAdvance.run();
                }
            });
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                if (pageIndex[0] < pageCount - 1) {
                    pageIndex[0]++;
                    renderPage.run();
                    scheduleAutoAdvance.run();
                }
            });
            if (pageCount > 1) scheduleAutoAdvance.run();
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).requestFocus();
        });
        dialog.show();
    }

    private void updateAnalyticsText(TextView view) {
        view.setText(getString(R.string.about_analytics,
                MonetizationManager.analyticsAllowed() ? "已开启" : "已关闭"));
    }
}
