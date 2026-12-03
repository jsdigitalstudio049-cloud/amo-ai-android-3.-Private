package com.amoai.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.ViewGroup;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

public class PermissionsActivity extends Activity {

    private TextView s1, s2;

    private String[] runtimePerms() {
        if (Build.VERSION.SDK_INT >= 33) {
            return new String[]{
                    Manifest.permission.READ_SMS,
                    Manifest.permission.READ_CONTACTS,
                    Manifest.permission.READ_PHONE_STATE,
                    Manifest.permission.READ_CALL_LOG,
                    Manifest.permission.CALL_PHONE,
                    Manifest.permission.POST_NOTIFICATIONS
            };
        }
        return new String[]{
                Manifest.permission.READ_SMS,
                Manifest.permission.READ_CONTACTS,
                Manifest.permission.READ_PHONE_STATE,
                Manifest.permission.READ_CALL_LOG,
                Manifest.permission.CALL_PHONE
        };
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    private TextView text(String t, int size, int color) {
        TextView v = new TextView(this);
        v.setText(t);
        v.setTextSize(size);
        v.setTextColor(color);
        v.setPadding(0, dp(4), 0, dp(4));
        return v;
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(30), dp(20), dp(30));
        root.setBackgroundColor(Color.parseColor("#0B1220"));

        root.addView(text("AMO AI کی اجازتیں", 24, Color.parseColor("#FFD54F")));
        root.addView(text("ہر بٹن ایک ایک کر کے دبائیں اور جو اسکرین کھلے اس میں اجازت دیں۔", 15, Color.WHITE));

        Button b1 = new Button(this);
        b1.setText("1️⃣ SMS، رابطے اور فون کی اجازت");
        b1.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                requestPermissions(runtimePerms(), 7);
            }
        });
        root.addView(b1);
        s1 = text("", 16, Color.WHITE);
        root.addView(s1);

        Button b2 = new Button(this);
        b2.setText("2️⃣ دوسری ایپس کے اوپر دکھانے کی اجازت");
        b2.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
            }
        });
        root.addView(b2);
        s2 = text("", 16, Color.WHITE);
        root.addView(s2);

        Button b3 = new Button(this);
        b3.setText("3️⃣ بیٹری: بغیر پابندی");
        b3.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            }
        });
        root.addView(b3);
        root.addView(text("فہرست میں AMO AI ڈھونڈ کر اسے 'Don't optimize' یا 'Unrestricted' کریں۔", 14, Color.parseColor("#B0BEC5")));

        Button b4 = new Button(this);
        b4.setText("⚙️ اگر اجازت کا بٹن بند ہو");
        b4.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
            }
        });
        LinearLayout.LayoutParams lp4 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp4.topMargin = dp(20);
        root.addView(b4, lp4);
        root.addView(text("وہاں اوپر دائیں کونے میں ⋮ دبائیں اور 'Allow restricted settings' چنیں۔ پھر دوبارہ بٹن 1 دبائیں۔", 14, Color.parseColor("#B0BEC5")));

        Button done = new Button(this);
        done.setText("✅ بند کریں");
        done.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        LinearLayout.LayoutParams lpd = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpd.topMargin = dp(24);
        root.addView(done, lpd);

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Color.parseColor("#0B1220"));
        sv.addView(root);
        setContentView(sv);
    }

    @Override
    protected void onResume() {
        super.onResume();
        boolean all = true;
        for (String p : runtimePerms()) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) all = false;
        }
        s1.setText(all ? "✅ مل گئی" : "❌ ابھی نہیں ملی");
        s2.setText(Settings.canDrawOverlays(this) ? "✅ مل گئی" : "❌ ابھی نہیں ملی");
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        super.onRequestPermissionsResult(code, p, r);
        onResume();
    }
}
