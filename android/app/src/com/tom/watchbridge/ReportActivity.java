package com.tom.watchbridge;

import android.app.Activity;
import android.os.Bundle;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 报表页：WebView 显示本地生成的 HTML 报告，可导出为文件。 */
public class ReportActivity extends Activity {
    private WebView web;
    private String html;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        int pad = Math.round(8 * getResources().getDisplayMetrics().density);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(pad, pad, pad, pad);

        Button back = new Button(this);
        back.setText("返回");
        back.setAllCaps(false);
        back.setOnClickListener(v -> finish());
        bar.addView(back, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button export = new Button(this);
        export.setText("导出 HTML");
        export.setAllCaps(false);
        export.setOnClickListener(v -> export());
        bar.addView(export, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        root.addView(bar);

        TextView tip = new TextView(this);
        tip.setText("数据仅保存在本机 · 最近 7 天");
        tip.setTextSize(11);
        tip.setPadding(pad * 3, 0, pad * 3, pad);
        root.addView(tip);

        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(false);
        web.setBackgroundColor(0xFFF4F6F8);
        root.addView(web, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);

        html = Reports.buildHtml(this, 7);
        web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null);
    }

    private void export() {
        try {
            File dir = new File(getExternalFilesDir(null), "reports");
            if (!dir.exists()) dir.mkdirs();
            File out = new File(dir, "report-" + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new Date()) + ".html");
            FileOutputStream fos = new FileOutputStream(out);
            fos.write(html.getBytes("UTF-8"));
            fos.close();
            Toast.makeText(this, "已导出到:\n" + out.getAbsolutePath(), Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "导出失败: " + e, Toast.LENGTH_LONG).show();
        }
    }
}
