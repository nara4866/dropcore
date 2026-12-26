package jp.dropcore.app;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {
    private static final int REQ_PICK_FILES = 2001;
    private static final int REQ_NOTIF_PERM = 2002;

    private TextView statusBadge;
    private Button toggleBtn;
    private QrView qrView;
    private TextView urlText;
    private TextView pinText;
    private TextView dirText;
    private TextView logView;
    private LinearLayout qrCard;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF_PERM);
            }
        }
        setContentView(buildUi());
        DropCoreService.stateListener = this::refreshUi;
        refreshUi();
    }

    @Override
    protected void onDestroy() {
        DropCoreService.stateListener = null;
        super.onDestroy();
    }

    private View buildUi() {
        float d = getResources().getDisplayMetrics().density;
        int p16 = (int) (16 * d);
        int p12 = (int) (12 * d);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#0B0F17"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(p16, p16, p16, p16);
        scroll.addView(root);

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(header);

        TextView title = new TextView(this);
        title.setText("DropCore");
        title.setTextSize(24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Color.parseColor("#E6EDF7"));
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        header.addView(title, tp);

        statusBadge = new TextView(this);
        statusBadge.setTextSize(12);
        statusBadge.setPadding(p12, (int) (5 * d), p12, (int) (5 * d));
        header.addView(statusBadge);

        TextView subtitle = new TextView(this);
        subtitle.setText("PCソフト不要・LAN完結・超高速転送 (Rust)");
        subtitle.setTextSize(13);
        subtitle.setTextColor(Color.parseColor("#8EA0B8"));
        subtitle.setPadding(0, (int) (4 * d), 0, p16);
        root.addView(subtitle);

        // Start/Stop button
        toggleBtn = makeButton("サーバーを開始", "#3B82F6", d);
        toggleBtn.setOnClickListener(v -> {
            if (DropCoreService.isRunning) {
                Intent stop = new Intent(this, DropCoreService.class);
                stop.setAction("STOP");
                startService(stop);
            } else {
                Intent start = new Intent(this, DropCoreService.class);
                startForegroundService(start);
            }
        });
        root.addView(toggleBtn);

        // QR & Connection Card
        qrCard = makeCard(d);
        qrCard.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.topMargin = p16;
        root.addView(qrCard, cardLp);

        qrView = new QrView(this);
        int qrPx = (int) (210 * d);
        LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(qrPx, qrPx);
        qLp.bottomMargin = p12;
        qrCard.addView(qrView, qLp);

        urlText = new TextView(this);
        urlText.setTextSize(16);
        urlText.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        urlText.setTextColor(Color.parseColor("#60A5FA"));
        urlText.setGravity(Gravity.CENTER);
        urlText.setTextIsSelectable(true);
        qrCard.addView(urlText);

        pinText = new TextView(this);
        pinText.setTextSize(15);
        pinText.setTextColor(Color.parseColor("#E6EDF7"));
        pinText.setPadding(0, (int) (6 * d), 0, 0);
        pinText.setGravity(Gravity.CENTER);
        qrCard.addView(pinText);

        dirText = new TextView(this);
        dirText.setTextSize(11);
        dirText.setTextColor(Color.parseColor("#8EA0B8"));
        dirText.setPadding(0, (int) (6 * d), 0, 0);
        dirText.setGravity(Gravity.CENTER);
        qrCard.addView(dirText);

        // Action row
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actLp.topMargin = p12;
        root.addView(actions, actLp);

        Button shareBtn = makeButton("ファイル共有 (→PC)", "#1E293B", d);
        shareBtn.setOnClickListener(v -> openFilePicker());
        LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        b1.rightMargin = (int) (6 * d);
        actions.addView(shareBtn, b1);

        Button clipBtn = makeButton("クリップボード送信", "#1E293B", d);
        clipBtn.setOnClickListener(v -> sendClipboard());
        LinearLayout.LayoutParams b2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        b2.leftMargin = (int) (6 * d);
        actions.addView(clipBtn, b2);

        // Log Card
        LinearLayout logCard = makeCard(d);
        LinearLayout.LayoutParams logLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        logLp.topMargin = p16;
        root.addView(logCard, logLp);

        TextView logTitle = new TextView(this);
        logTitle.setText("転送・同期ログ");
        logTitle.setTextSize(13);
        logTitle.setTypeface(Typeface.DEFAULT_BOLD);
        logTitle.setTextColor(Color.parseColor("#CBD5E1"));
        logTitle.setPadding(0, 0, 0, (int) (8 * d));
        logCard.addView(logTitle);

        logView = new TextView(this);
        logView.setTextSize(12);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextColor(Color.parseColor("#94A3B8"));
        logCard.addView(logView);

        return scroll;
    }

    private void refreshUi() {
        float d = getResources().getDisplayMetrics().density;
        boolean running = DropCoreService.isRunning;

        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setCornerRadius(99 * d);
        if (running) {
            statusBadge.setText("稼働中");
            statusBadge.setTextColor(Color.parseColor("#4ADE80"));
            badgeBg.setColor(Color.parseColor("#052E16"));
            toggleBtn.setText("サーバーを停止");
            styleButton(toggleBtn, "#DC2626", d);
            qrCard.setVisibility(View.VISIBLE);
            qrView.setMatrix(QrEncoder.encode(DropCoreService.currentQrUrl));
            urlText.setText(DropCoreService.currentDisplayUrl);
            pinText.setText("PIN: " + DropCoreService.currentPin + "  |  QRでワンタップ接続");
            dirText.setText("保存先: " + DropCoreService.currentUploadDir);
        } else {
            statusBadge.setText("停止中");
            statusBadge.setTextColor(Color.parseColor("#94A3B8"));
            badgeBg.setColor(Color.parseColor("#1E293B"));
            toggleBtn.setText("サーバーを開始");
            styleButton(toggleBtn, "#3B82F6", d);
            qrCard.setVisibility(View.GONE);
        }
        statusBadge.setBackground(badgeBg);

        StringBuilder sb = new StringBuilder();
        synchronized (DropCoreService.logs) {
            if (DropCoreService.logs.isEmpty()) {
                sb.append("「サーバーを開始」を押すとPCから接続できます");
            } else {
                for (String s : DropCoreService.logs) {
                    sb.append(s).append('\n');
                }
            }
        }
        logView.setText(sb.toString().trim());
    }

    private void openFilePicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(intent, REQ_PICK_FILES);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_FILES && resultCode == RESULT_OK && data != null) {
            List<Uri> uris = new ArrayList<>();
            if (data.getClipData() != null) {
                ClipData cd = data.getClipData();
                for (int i = 0; i < cd.getItemCount(); i++) {
                    uris.add(cd.getItemAt(i).getUri());
                }
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
            if (!uris.isEmpty()) {
                stageSharedFiles(uris);
            }
        }
    }

    private void stageSharedFiles(List<Uri> uris) {
        new Thread(() -> {
            File shareDir = DropCoreService.getShareDir(this);
            int count = 0;
            for (Uri uri : uris) {
                String name = queryDisplayName(uri);
                File dest = new File(shareDir, name);
                try (InputStream in = getContentResolver().openInputStream(uri);
                     FileOutputStream out = new FileOutputStream(dest)) {
                    if (in == null) continue;
                    byte[] buf = new byte[256 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                    count++;
                } catch (Exception ignored) {}
            }
            DropCoreService.addLog(count + "件のファイルをPC向けに共有しました");
            DropCoreService.notifySharedFilesUpdated();
        }).start();
    }

    private String queryDisplayName(Uri uri) {
        String result = "shared_" + System.currentTimeMillis();
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String n = c.getString(idx);
                    if (n != null && !n.isEmpty()) result = n;
                }
            }
        } catch (Exception ignored) {}
        return result.replaceAll("[/\\\\]", "_");
    }

    private void sendClipboard() {
        if (!DropCoreService.isRunning) {
            Toast.makeText(this, "先にサーバーを開始してください", Toast.LENGTH_SHORT).show();
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null) {
            CharSequence cs = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
            if (cs != null && cs.length() > 0) {
                DropCoreService.pushClipboardToPc(cs.toString());
                Toast.makeText(this, "PCへ送信しました", Toast.LENGTH_SHORT).show();
                return;
            }
        }
        Toast.makeText(this, "クリップボードが空です", Toast.LENGTH_SHORT).show();
    }

    private LinearLayout makeCard(float d) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        int p = (int) (16 * d);
        card.setPadding(p, p, p, p);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#141B27"));
        bg.setCornerRadius(14 * d);
        bg.setStroke((int) d, Color.parseColor("#243044"));
        card.setBackground(bg);
        return card;
    }

    private Button makeButton(String text, String hexColor, float d) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        styleButton(b, hexColor, d);
        return b;
    }

    private void styleButton(Button b, String hexColor, float d) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(hexColor));
        bg.setCornerRadius(10 * d);
        b.setBackground(bg);
    }

    private static final class QrView extends View {
        private boolean[][] matrix;
        private final Paint darkPaint = new Paint();

        QrView(Context ctx) {
            super(ctx);
            darkPaint.setColor(Color.BLACK);
            darkPaint.setStyle(Paint.Style.FILL);
        }

        void setMatrix(boolean[][] m) {
            this.matrix = m;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.drawColor(Color.WHITE);
            if (matrix == null) return;
            int n = matrix.length;
            int quiet = 2;
            float cell = Math.min(getWidth(), getHeight()) / (float) (n + quiet * 2);
            float ox = (getWidth() - cell * (n + quiet * 2)) / 2f;
            float oy = (getHeight() - cell * (n + quiet * 2)) / 2f;
            for (int r = 0; r < n; r++) {
                for (int c = 0; c < n; c++) {
                    if (matrix[r][c]) {
                        float left = ox + (c + quiet) * cell;
                        float top = oy + (r + quiet) * cell;
                        canvas.drawRect(left, top, left + cell + 0.5f, top + cell + 0.5f, darkPaint);
                    }
                }
            }
        }
    }
}
