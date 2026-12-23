package com.github.tvbox.osc.ui.activity;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.view.View;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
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
                    .setNeutralButton("单独显示崩溃堆栈", (d, which) -> {
                        String crashText = PlaybackDiagnostics.readRecentCrash(this, 24000);
                        TextView crashContent = new TextView(this);
                        crashContent.setText(crashText);
                        crashContent.setTextIsSelectable(false);
                        crashContent.setTextSize(14);
                        crashContent.setTextColor(0xFFFFFFFF);
                        int crashPadding = (int) (16 * getResources().getDisplayMetrics().density);
                        crashContent.setPadding(crashPadding, crashPadding, crashPadding, crashPadding);
                        ScrollView crashScroll = new ScrollView(this);
                        crashScroll.setFillViewport(true);
                        crashScroll.addView(crashContent);
                        new AlertDialog.Builder(this)
                                .setTitle("最近一次崩溃堆栈（请拍照）")
                                .setView(crashScroll)
                                .setPositiveButton("关闭", null)
                                .show();
                    })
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

    private void updateAnalyticsText(TextView view) {
        view.setText(getString(R.string.about_analytics,
                MonetizationManager.analyticsAllowed() ? "已开启" : "已关闭"));
    }
}
