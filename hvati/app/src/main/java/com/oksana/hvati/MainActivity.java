package com.oksana.hvati;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.res.ColorStateList;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;


import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends Activity {

    private static final Pattern URL_PATTERN = Pattern.compile("https?://\\S+");
    private static final int BG = 0xFF101115;
    private static final int PANEL = 0xFF1A1D23;
    private static final int BUTTON = 0xFF262B33;
    private static final int TEXT = Color.rgb(242, 245, 248);
    private static final int MUTED = 0xFFA8B2BF;

    private static final int ACCENT = 0xFF85D2C7;
    private static final int ACCENT_INK = 0xFF102321;
    private static final int SELECTED = 0xFF28423F;
    private static final int DANGER = 0xFFFFB4AB;
    private static final String VPN_TEXT = "Если видео открывается через VPN, скачивай через него же. При раздельном туннелировании проверь, что Хвать включён в VPN";

    private final ScrollView[] pages = new ScrollView[4];
    private final Button[] navButtons = new Button[4];
    private LinearLayout navigation;
    private int selectedTab;
    private EditText urlBox;
    private EditText historySearch;
    private TextView platform;
    private TextView stats;
    private TextView audioEstimate;
    private Button activeCancel;
    private Button videoType;
    private String currentTaskId;
    private String lastVideoMode = "720";
    private TextView recommendation;
    private TextView status;
    private TextView percentText;
    private TextView progressDetails;
    private TextView queueTitle;
    private ProgressBar progressBar;
    private LinearLayout queueContainer;
    private LinearLayout historyContainer;
    private LinearLayout afterDownloadActions;
    private Button retryButton;
    private String selectedMode = "720";
    private Button mode240;
    private Button imageMode;
    private LinearLayout qualityRow1, qualityRow2;
    private Button mode480;
    private Button mode720;
    private Button mode1080;
    private Button modeMp3;

    private final Handler probeHandler = new Handler(Looper.getMainLooper());
    // One worker across Activity recreation, and at most one pending URL.
    private static final ThreadPoolExecutor PROBE_EXECUTOR = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1),
            runnable -> new Thread(runnable, "hvati-size-probe"),
            new ThreadPoolExecutor.DiscardOldestPolicy());
    private Future<?> probeFuture;
    private volatile int probeGeneration = 0;
    private volatile boolean probeDestroyed = false;
    private String probeUrl;
    private Runnable pendingProbe;

    private ArrayList<Uri> lastUris = new ArrayList<>();
    private String lastMime = "*/*";
    private String failedUrl;
    private String failedMode;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            switch (intent.getAction()) {
                case DownloadService.EVENT_PROGRESS:
                    applyProgress(
                            intent.getIntExtra(DownloadService.EXTRA_PERCENT, -1),
                            intent.getStringExtra(DownloadService.EXTRA_STAGE),
                            intent.getStringExtra(DownloadService.EXTRA_DETAILS)
                    );
                    break;
                case DownloadService.EVENT_QUEUE:
                    renderQueue(intent.getStringExtra(DownloadService.EXTRA_QUEUE_JSON));
                    break;
                case DownloadService.EVENT_COMPLETE:
                    handleComplete(intent);
                    break;
                case DownloadService.EVENT_ERROR:
                    handleError(intent);
                    break;
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        buildUi();
        if (savedInstanceState != null) {
            urlBox.setText(savedInstanceState.getString("url", ""));
            selectTab(Math.max(0, Math.min(3, savedInstanceState.getInt("tab", 0))));
        }
        requestNotificationsIfNeeded();
    }

    @Override
    protected void onStart() {
        super.onStart();
        IntentFilter filter = new IntentFilter();
        filter.addAction(DownloadService.EVENT_PROGRESS);
        filter.addAction(DownloadService.EVENT_QUEUE);
        filter.addAction(DownloadService.EVENT_COMPLETE);
        filter.addAction(DownloadService.EVENT_ERROR);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(receiver, filter);
        }
        refreshHistory();
        refreshStats();
        DownloadService.refreshQueue(this);
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("url", urlBox.getText().toString());
        state.putInt("tab", selectedTab);
    }

    @Override
    protected void onStop() {
        super.onStop();
        try { unregisterReceiver(receiver); } catch (Throwable ignored) { }
    }

    @Override
    protected void onDestroy() {
        probeDestroyed = true;
        probeGeneration++;
        cancelPendingProbe();
        super.onDestroy();
    }

    private void cancelPendingProbe() {
        if (pendingProbe != null) probeHandler.removeCallbacks(pendingProbe);
        pendingProbe = null;
        if (probeFuture != null) {
            // Interrupting Java does not reliably interrupt Python network IO.
            // The running request finishes, but cannot publish stale results.
            probeFuture.cancel(false);
            if (probeFuture instanceof Runnable) PROBE_EXECUTOR.remove((Runnable) probeFuture);
            probeFuture = null;
        }
    }

    private void buildUi() {
        LinearLayout shell = column();
        shell.setBackgroundColor(BG);
        // API 35 enforces edge-to-edge. The root owns all insets, including the IME,
        // so status bar, display cutout, navigation and keyboard cannot cover controls.
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            shell.setOnApplyWindowInsetsListener((view, insets) -> {
                android.graphics.Insets bars = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                android.graphics.Insets ime = insets.getInsets(WindowInsets.Type.ime());
                view.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
                if (navigation != null) navigation.setVisibility(insets.isVisible(WindowInsets.Type.ime())
                        ? View.GONE : View.VISIBLE);
                return insets;
            });
        }

        for (int i = 0; i < pages.length; i++) {
            pages[i] = new ScrollView(this);
            pages[i].setFillViewport(true);
            pages[i].setClipToPadding(false);
            pages[i].setVisibility(View.GONE);
            shell.addView(pages[i], new LinearLayout.LayoutParams(-1, 0, 1));
        }

        buildDownloadPage(pageBody(0));
        buildFilesPage(pageBody(1));
        buildHelpPage(pageBody(2));
        buildProPage(pageBody(3));

        navigation = new LinearLayout(this);
        navigation.setBackgroundColor(PANEL);
        navigation.setPadding(dp(6), dp(6), dp(6), dp(6));
        String[] names = {"Скачать", "Файлы", "Помощь", "PRO"};
        for (int i = 0; i < names.length; i++) {
            final int tab = i;
            Button button = utilityButton(names[i]);
            button.setTextSize(12);
            button.setPadding(dp(2), dp(7), dp(2), dp(5));
            button.setCompoundDrawablePadding(dp(3));
            button.setOnClickListener(v -> selectTab(tab));
            navButtons[i] = button;
            navigation.addView(button, new LinearLayout.LayoutParams(0, dp(60), 1f));
        }
        shell.addView(navigation, lp());
        setContentView(shell);
        shell.requestApplyInsets();
        selectTab(0);
    }

    private LinearLayout column() {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        return body;
    }

    private LinearLayout pageBody(int index) {
        LinearLayout body = column();
        body.setPadding(dp(16), dp(18), dp(16), dp(20));
        body.setFocusableInTouchMode(true);
        pages[index].addView(body, new ScrollView.LayoutParams(-1, -2));
        return body;
    }

    private void selectTab(int tab) {
        if (tab != 0 && urlBox != null && urlBox.hasFocus()) {
            InputMethodManager keyboard = getSystemService(InputMethodManager.class);
            if (keyboard != null) keyboard.hideSoftInputFromWindow(urlBox.getWindowToken(), 0);
            urlBox.clearFocus();
        }
        selectedTab = tab;
        for (int i = 0; i < pages.length; i++) {
            boolean active = i == tab;
            pages[i].setVisibility(active ? View.VISIBLE : View.GONE);
            if (navButtons[i] != null) {
                Button button = navButtons[i];
                button.setSelected(active);
                button.setTextColor(active ? ACCENT : MUTED);
                button.setBackground(pressable(active ? SELECTED : PANEL, 16));
                button.setCompoundDrawablesWithIntrinsicBounds(null,
                        new NavGlyph(i, active ? ACCENT : MUTED), null, null);
            }
        }
        if (tab == 1) refreshHistory();
        if (tab == 3) refreshStats();
    }

    private void buildDownloadPage(LinearLayout root) {
        root.addView(text("Хвать.", 36, TEXT, true), lp());
        spaced(root, text("Поймал. Сохранил. Твоё.", 16, MUTED, false), 2);

        LinearLayout setup = panel(root, 18);
        setup.addView(text("Ссылка", 15, TEXT, true), lp());
        urlBox = field("Вставь ссылку");
        urlBox.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        urlBox.setSingleLine(true);
        LinearLayout input = new LinearLayout(this);
        input.setGravity(Gravity.CENTER_VERTICAL);
        input.addView(urlBox, new LinearLayout.LayoutParams(0, -2, 1f));
        Button paste = utilityButton("Вставить");
        paste.setOnClickListener(v -> {
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            ClipData clip = clipboard == null ? null : clipboard.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return;
            CharSequence value = clip.getItemAt(0).coerceToText(this);
            if (value != null) {
                urlBox.setText(value);
                urlBox.setSelection(urlBox.length());
            }
        });
        LinearLayout.LayoutParams pasteLp = new LinearLayout.LayoutParams(-2, -2);
        pasteLp.leftMargin = dp(8);
        input.addView(paste, pasteLp);
        spaced(setup, input, 8);

        platform = text("Площадка появится после вставки ссылки", 13, ACCENT, true);
        spaced(setup, platform, 10);
        recommendation = text("", 13, MUTED, false);
        recommendation.setVisibility(View.GONE);
        spaced(setup, recommendation, 6);
        urlBox.addTextChangedListener(watch(raw -> {
            updateRecommendation(raw);
            scheduleProbe(raw);
        }));

        spaced(setup, text("Формат", 15, TEXT, true), 16);
        mode240 = makeModeButton("240p", "240");
        mode480 = makeModeButton("480p", "480");
        mode720 = makeModeButton("720p", "720");
        mode1080 = makeModeButton("1080p", "1080");
        modeMp3 = makeModeButton("MP3", "mp3");
        imageMode = makeModeButton("Фото", "images");

        SharedPreferences prefs = getSharedPreferences("hvati_prefs", MODE_PRIVATE);
        selectedMode = prefs.getString("selected_mode", "720");
        lastVideoMode = prefs.getString("last_video_mode", "720");
        if (!isVideoMode(lastVideoMode)) lastVideoMode = "720";
        LinearLayout types = new LinearLayout(this);
        videoType = utilityButton("Видео");
        videoType.setOnClickListener(v -> selectMode(lastVideoMode));
        types.addView(videoType, thirdLp(false, false));
        types.addView(modeMp3, thirdLp(true, false));
        types.addView(imageMode, thirdLp(true, true));
        spaced(setup, types, 6);

        qualityRow1 = new LinearLayout(this);
        qualityRow1.addView(mode240, halfLp(false));
        qualityRow1.addView(mode480, halfLp(true));
        spaced(setup, qualityRow1, 8);
        qualityRow2 = new LinearLayout(this);
        qualityRow2.addView(mode720, halfLp(false));
        qualityRow2.addView(mode1080, halfLp(true));
        spaced(setup, qualityRow2, 6);
        audioEstimate = text("", 13, MUTED, false);
        spaced(setup, audioEstimate, 8);
        Button download = utilityButton("Скачать");
        download.setTextSize(16);
        download.setTypeface(Typeface.DEFAULT_BOLD);
        download.setTextColor(ACCENT_INK);
        download.setBackground(pressable(ACCENT, 16));
        download.setMinHeight(dp(54));
        download.setOnClickListener(v -> enqueue(selectedMode));
        spaced(setup, download, 14);
        selectMode(selectedMode);

        LinearLayout active = panel(root, 14);
        active.addView(text("Текущая загрузка", 15, TEXT, true), lp());
        status = text("Готов к загрузке", 14, TEXT, false);
        spaced(active, status, 8);
        progressDetails = text("", 13, MUTED, false);
        spaced(active, progressDetails, 4);
        LinearLayout progressRow = new LinearLayout(this);
        progressRow.setGravity(Gravity.CENTER_VERTICAL);
        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setProgressTintList(ColorStateList.valueOf(ACCENT));
        progressBar.setIndeterminateTintList(ColorStateList.valueOf(ACCENT));
        progressBar.setMax(100);
        progressRow.addView(progressBar, new LinearLayout.LayoutParams(0, dp(10), 1f));
        percentText = text("—", 15, ACCENT, true);
        percentText.setGravity(Gravity.END);
        progressRow.addView(percentText, new LinearLayout.LayoutParams(dp(54), -2));
        spaced(active, progressRow, 8);

        activeCancel = utilityButton("Отменить загрузку");
        activeCancel.setTextColor(DANGER);
        activeCancel.setVisibility(View.GONE);
        activeCancel.setOnClickListener(v -> {
            if (currentTaskId != null) {
                v.setEnabled(false);
                status.setText("Отменяю…");
                DownloadService.cancel(this, currentTaskId);
            }
        });
        spaced(active, activeCancel, 10);

        afterDownloadActions = new LinearLayout(this);
        afterDownloadActions.setVisibility(View.GONE);
        addAction(afterDownloadActions, "Открыть", this::openLast, 0);
        addAction(afterDownloadActions, "Поделиться", this::shareLast, 1);
        addAction(afterDownloadActions, "Папка", () -> openFilesFolder(lastMime), 2);
        spaced(active, afterDownloadActions, 8);

        retryButton = utilityButton("Повторить");
        retryButton.setVisibility(View.GONE);
        retryButton.setOnClickListener(v -> {
            if (failedUrl != null && failedMode != null) {
                DownloadService.enqueue(this, failedUrl, failedMode);
                retryButton.setVisibility(View.GONE);
                status.setText("Повторяю…");
            }
        });
        spaced(active, retryButton, 8);

        queueTitle = text("Очередь", 19, TEXT, true);
        queueTitle.setVisibility(View.GONE);
        spaced(root, queueTitle, 18);
        queueContainer = column();
        root.addView(queueContainer, lp());
    }

    private void buildFilesPage(LinearLayout root) {
        root.addView(text("Файлы", 32, TEXT, true), lp());
        historySearch = field("Поиск по истории");
        historySearch.setSingleLine(true);
        historySearch.addTextChangedListener(watch(raw -> refreshHistory()));
        spaced(root, historySearch, 14);
        Button folder = utilityButton("Открыть приложение «Файлы»");
        folder.setOnClickListener(v -> openFilesFolder(null));
        spaced(root, folder, 8);
        historyContainer = column();
        spaced(root, historyContainer, 6);
    }

    private void buildHelpPage(LinearLayout root) {
        root.addView(text("Помощь", 32, TEXT, true), lp());
        helpCard(root, "Как скачать", "Вставь ссылку, выбери формат и нажми «Скачать». Качество выбирается отдельно и не запускает загрузку.");
        helpCard(root, "Площадки", "▷  YouTube · VK Video · Rutube\n◉  Instagram · Pinterest · TikTok\n◇  Дзен · Одноклассники\n\nДоступность зависит от самой публикации и площадки.");
        helpCard(root, "Видео, звук, фото", "Видео: 240p, 480p, 720p или 1080p. Вес примерный. MP3 сохраняет звук. Фото сохраняет изображения и слайды доступной карусели.");
        helpCard(root, "Когда нужен VPN", VPN_TEXT);
        helpCard(root, "Если не скачивается", "Проверь, открывается ли сама публикация. Если она закрыта или удалена, загрузка может быть недоступна. При обрыве связи открой очередь и нажми «Продолжить».");
        Button feedback = utilityButton("Связаться с разработчиком");
        feedback.setOnClickListener(v -> openUrl("https://t.me/hvat_download_bot"));
        spaced(root, feedback, 14);
        Button diagnostic = utilityButton("Скопировать диагностику");
        diagnostic.setOnClickListener(v -> copyDiagnostics());
        spaced(root, diagnostic, 8);
        spaced(root, text("Версия " + BuildConfig.VERSION_NAME, 13, MUTED, false), 12);
    }

    private void buildProPage(LinearLayout root) {
        root.addView(text("Хвать PRO", 32, TEXT, true), lp());
        spaced(root, text("Пока только план. Все функции доступны бесплатно.", 15, MUTED, false), 6);
        LinearLayout month = panel(root, 18);
        month.addView(text("В этом месяце", 17, TEXT, true), lp());
        stats = text("", 16, ACCENT, true);
        spaced(month, stats, 8);
        helpCard(root, "Что планируется", "Бесплатно: до 50 загрузок или 4 ГБ за календарный месяц, что наступит раньше. PRO: 100 ₽ в месяц без этих лимитов. Сейчас лимиты и оплата отключены.");
        refreshStats();
    }

    private void refreshStats() {
        if (stats == null) return;
        String key = new SimpleDateFormat("yyyy-MM", Locale.ROOT).format(new Date());
        try {
            JSONObject month = new JSONObject(getSharedPreferences("hvati_prefs", MODE_PRIVATE)
                    .getString("download_stats_json", "{}")).optJSONObject(key);
            long count = month == null ? 0 : month.optLong("count");
            long bytes = month == null ? 0 : month.optLong("bytes");
            stats.setText(count + " успешных загрузок · " + formatFileSize(bytes));
        } catch (Exception e) {
            stats.setText("Статистика недоступна");
        }
    }

    private void helpCard(LinearLayout parent, String title, String detail) {
        LinearLayout card = panel(parent, 12);
        card.addView(text(title, 16, TEXT, true), lp());
        spaced(card, text(detail, 14, MUTED, false), 5);
    }

    private LinearLayout panel(LinearLayout parent, int top) {
        LinearLayout card = column();
        card.setBackground(surface(PANEL, 18));
        card.setPadding(dp(13), dp(12), dp(13), dp(12));
        spaced(parent, card, top);
        return card;
    }

    private void spaced(LinearLayout parent, View child, int top) {
        LinearLayout.LayoutParams p = lp();
        p.topMargin = dp(top);
        parent.addView(child, p);
    }

    private void addAction(LinearLayout row, String label, Runnable action, int index) {
        Button button = utilityButton(label);
        button.setTextSize(12);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, -2, 1f);
        if (index > 0) p.leftMargin = dp(4);
        row.addView(button, p);
        button.setOnClickListener(v -> action.run());
    }

    private EditText field(String hint) {
        EditText box = new EditText(this);
        box.setTextColor(TEXT);
        box.setHintTextColor(MUTED);
        box.setHint(hint);
        box.setTextSize(15);
        box.setMinHeight(dp(48));
        box.setBackground(surface(BUTTON, 12));
        box.setPadding(dp(11), dp(9), dp(11), dp(9));
        return box;
    }

    private TextWatcher watch(java.util.function.Consumer<String> action) {
        return new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                action.accept(s.toString());
            }
            @Override public void afterTextChanged(Editable s) { }
        };
    }

    private GradientDrawable surface(int color, int radius) {
        GradientDrawable base = new GradientDrawable();
        base.setColor(color);
        base.setCornerRadius(dp(radius));
        return base;
    }

    private Drawable pressable(int color, int radius) {
        return new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), surface(color, radius), null);
    }

    private class NavGlyph extends Drawable {
        private final int kind;
        private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);

        NavGlyph(int kind, int color) { this.kind = kind; ink.setColor(color); }

        @Override public int getIntrinsicWidth() { return dp(21); }
        @Override public int getIntrinsicHeight() { return dp(21); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        @Override public void setAlpha(int alpha) { ink.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter filter) { ink.setColorFilter(filter); }

        @Override public void draw(Canvas canvas) {
            canvas.save();
            canvas.translate(getBounds().left, getBounds().top);
            canvas.scale(getBounds().width() / 24f, getBounds().height() / 24f);
            ink.setStrokeWidth(1.7f);
            ink.setStyle(Paint.Style.STROKE);
            ink.setStrokeCap(Paint.Cap.ROUND);
            ink.setStrokeJoin(Paint.Join.ROUND);
            Path lines = new Path();
            switch (kind) {
                case 0:
                    lines.moveTo(12, 4); lines.lineTo(12, 16);
                    lines.moveTo(8, 12); lines.lineTo(12, 16); lines.lineTo(16, 12);
                    lines.moveTo(4, 17); lines.lineTo(4, 21); lines.lineTo(20, 21); lines.lineTo(20, 17);
                    break;
                case 1:
                    lines.moveTo(3, 5); lines.lineTo(10, 5); lines.lineTo(12, 8);
                    lines.lineTo(21, 8); lines.lineTo(21, 20); lines.lineTo(3, 20); lines.close();
                    break;
                case 2:
                    canvas.drawCircle(12, 12, 9, ink);
                    lines.moveTo(9, 10); lines.cubicTo(9, 6.5f, 15, 6.5f, 15, 10);
                    lines.cubicTo(15, 12, 12, 12.5f, 12, 14);
                    lines.moveTo(12, 17); lines.lineTo(12, 17.15f);
                    break;
                default:
                    lines.moveTo(12, 3); lines.lineTo(21, 9); lines.lineTo(12, 21);
                    lines.lineTo(3, 9); lines.close();
                    lines.moveTo(3, 9); lines.lineTo(21, 9);
            }
            canvas.drawPath(lines, ink);
            canvas.restore();
        }
    }

    private boolean isVideoMode(String mode) {
        return "240".equals(mode) || "480".equals(mode) || "720".equals(mode) || "1080".equals(mode);
    }

    private void selectMode(String mode) {
        if (!isVideoMode(mode) && !"mp3".equals(mode) && !"images".equals(mode)) mode = "720";
        selectedMode = mode;
        boolean video = isVideoMode(mode);
        if (video) lastVideoMode = mode;
        getSharedPreferences("hvati_prefs", MODE_PRIVATE).edit()
                .putString("selected_mode", mode).putString("last_video_mode", lastVideoMode).apply();
        qualityRow1.setVisibility(video ? View.VISIBLE : View.GONE);
        qualityRow2.setVisibility(video ? View.VISIBLE : View.GONE);
        audioEstimate.setVisibility("mp3".equals(mode) && audioEstimate.length() > 0 ? View.VISIBLE : View.GONE);
        Button[] buttons = {mode240, mode480, mode720, mode1080, modeMp3, imageMode, videoType};
        String[] ids = {"240", "480", "720", "1080", "mp3", "images", "video"};
        for (int i = 0; i < buttons.length; i++) {
            boolean chosen = ids[i].equals(mode) || ("video".equals(ids[i]) && video);
            buttons[i].setSelected(chosen);
            buttons[i].setTextColor(chosen ? ACCENT : TEXT);
            buttons[i].setBackground(pressable(chosen ? SELECTED : BUTTON, 12));
        }
    }

    private Button makeModeButton(String label, String mode) {
        Button button = utilityButton(label);
        button.setOnClickListener(v -> selectMode(mode));
        return button;
    }

    private Button utilityButton(String label) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(label);
        button.setTextSize(14);
        button.setTextColor(TEXT);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(dp(48));
        button.setMinimumHeight(0);
        button.setPadding(dp(8), dp(8), dp(8), dp(8));
        button.setBackground(pressable(BUTTON, 12));
        return button;
    }

    private void enqueue(String mode) {
        String url = extractUrl(urlBox.getText().toString());
        if (url == null) {
            Toast.makeText(this, "Нужна ссылка", Toast.LENGTH_SHORT).show();
            return;
        }
        getSharedPreferences("hvati_prefs", MODE_PRIVATE).edit().putString("last_mode", mode).apply();
        DownloadService.enqueue(this, url, mode);
        InputMethodManager keyboard = getSystemService(InputMethodManager.class);
        if (keyboard != null) keyboard.hideSoftInputFromWindow(urlBox.getWindowToken(), 0);
        urlBox.clearFocus();
        afterDownloadActions.setVisibility(View.GONE);
        status.setText("Добавлено в очередь");
        progressDetails.setText(platformName(url) + " · " + labelFor(mode));
        retryButton.setVisibility(View.GONE);
    }

    private void applyProgress(int percent, String stage, String details) {
        status.setText(stage == null ? "Загрузка" : stage);
        progressDetails.setText(details == null ? "" : details);
        if (percent >= 0) {
            progressBar.setIndeterminate(false);
            progressBar.setProgress(percent);
            percentText.setText(percent + "%");
        } else {
            progressBar.setIndeterminate(true);
            percentText.setText("…");
        }
    }

    private void handleComplete(Intent intent) {
        progressBar.setIndeterminate(false);
        progressBar.setProgress(100);
        percentText.setText("100%");
        status.setText("Готово");
        String detail = intent.getStringExtra(DownloadService.EXTRA_DETAILS);
        progressDetails.setText(detail == null ? intent.getStringExtra(DownloadService.EXTRA_NAME) : detail);
        lastMime = intent.getStringExtra(DownloadService.EXTRA_MIME);
        lastUris = parseUris(intent.getStringExtra(DownloadService.EXTRA_URIS_JSON));
        afterDownloadActions.setVisibility(lastUris.isEmpty() ? View.GONE : View.VISIBLE);
        retryButton.setVisibility(View.GONE);
        refreshHistory();
        refreshStats();
    }

    private void handleError(Intent intent) {
        String message = intent.getStringExtra(DownloadService.EXTRA_MESSAGE);
        failedUrl = intent.getStringExtra(DownloadService.EXTRA_URL);
        failedMode = intent.getStringExtra(DownloadService.EXTRA_MODE);
        progressBar.setIndeterminate(false);
        progressBar.setProgress(0);
        percentText.setText("—");
        String raw = message == null ? "" : message.toLowerCase(Locale.ROOT);
        String userMessage = classifyError(raw);
        status.setText("Отменено".equals(userMessage) ? "Загрузка отменена" : "Не удалось завершить");
        progressDetails.setText(userMessage);
        retryButton.setVisibility("Отменено".equals(userMessage) || failedUrl == null || failedMode == null
                ? View.GONE : View.VISIBLE);
        refreshHistory();
    }

    private String classifyError(String error) {
        if (error.contains("отмен") || error.contains("cancelled_by_user")) return "Отменено";
        if (error.contains("свободного места") || error.contains("недостаточно места")
                || error.contains("enospc") || error.contains("no space")) return "Недостаточно места на телефоне.";
        if (error.contains("not a bot")) return "YouTube требует проверку или вход. Повтор загрузки не всегда поможет.";
        if (error.contains("авторизац") || error.contains("sign in") || error.contains("login required") || error.contains("требуется вход") || error.contains("требует вход"))
            return "Для этой публикации требуется авторизация.";
        if (error.contains("js runtime") || error.contains("challenge") || error.contains("javascript"))
            return "Не удалось обработать сценарий площадки. Скопируй диагностику в разделе «Помощь».";
        if (error.contains("формат") || error.contains("requested format")) return "Нет подходящего формата. Попробуй другое качество.";
        if (error.contains("удален") || error.contains("удалён") || error.contains("video unavailable")
                || error.contains("has been removed")) return "Публикация удалена или недоступна.";
        if (error.contains("истек") || error.contains("истёк") || error.contains("expired"))
            return "Срок ссылки истёк. Скопируй новую ссылку на публикацию.";
        if (error.contains("неизвестный хост") || error.contains("unknownhost") || error.contains("resolve")
                || error.contains("нет интернет") || error.contains("network is unreachable")) return "Нет связи с площадкой. Проверь интернет.";
        if (error.contains("недоступ") || error.contains("timed out") || error.contains("timeout"))
            return "Площадка не ответила. Попробуй ещё раз позже.";
        if (error.contains("неожидан") || error.contains("изменила способ") || error.contains("unexpected response"))
            return "Площадка вернула неожиданный ответ. Проверь, открывается ли сама публикация.";
        if (error.contains("ffmpeg") || error.contains("ffprobe") || error.contains("склейк")
                || error.contains("конверт") || error.contains("обработк")) return "Не удалось обработать файл.";
        if (error.contains("сохра") || error.contains("запис") || error.contains("mediastore"))
            return "Не удалось сохранить файл.";
        if (error.contains("прерва") || error.contains("прервалось") || error.contains("interrupted") || error.contains("reset by peer"))
            return "Загрузка прервалась. Проверь сеть и попробуй продолжить.";
        return "Не получилось скачать. Подробности можно скопировать в разделе «Помощь».";
    }

    private void copyDiagnostics() {
        String report = DownloadService.copyDiagnostics(this);
        if (report == null || report.trim().isEmpty()) report = "Хвать " + BuildConfig.VERSION_NAME
                + " · Android " + Build.VERSION.SDK_INT + "\nЖурнал пока пуст.";
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("Диагностика Хвать", report));
            Toast.makeText(this, "Диагностика скопирована", Toast.LENGTH_SHORT).show();
        }
    }

    private void renderQueue(String json) {
        String previousTask = currentTaskId;
        String observedTask = null;
        queueContainer.removeAllViews();
        try {
            JSONArray arr = new JSONArray(json == null ? "[]" : json);
            queueTitle.setVisibility(arr.length() == 0 ? View.GONE : View.VISIBLE);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.getJSONObject(i);
                String id = item.getString("id");
                String mode = item.getString("mode");
                String state = item.getString("state");
                String url = item.optString("url", "");
                boolean paused = "paused".equals(state);
                boolean current = "current".equals(state);
                if (current) observedTask = id;

                LinearLayout row = panel(queueContainer, 6);
                String mark = current ? "В работе" : paused ? "Прервано" : "В очереди";
                row.addView(text(mark + " · " + labelFor(mode) + " · " + platformName(url), 14, TEXT, true), lp());
                if (paused || !current) {
                    LinearLayout actions = new LinearLayout(this);
                    if (paused) addAction(actions, "Продолжить", () -> DownloadService.resume(this, id), 0);
                    addAction(actions, paused ? "Убрать из очереди" : "Отменить",
                            () -> DownloadService.cancel(this, id), paused ? 1 : 0);
                    spaced(row, actions, 4);
                }
            }
        } catch (Exception e) {
            queueTitle.setVisibility(View.GONE);
        }
        currentTaskId = observedTask;
        if (!java.util.Objects.equals(previousTask, observedTask)) activeCancel.setEnabled(true);
        activeCancel.setVisibility(observedTask == null ? View.GONE : View.VISIBLE);
    }

    private void refreshHistory() {
        if (historyContainer == null) return;
        historyContainer.removeAllViews();
        try {
            SharedPreferences prefs = getSharedPreferences("hvati_prefs", MODE_PRIVATE);
            JSONArray history = new JSONArray(prefs.getString("history_json", "[]"));
            String query = historySearch.getText().toString().trim().toLowerCase(Locale.ROOT);
            SimpleDateFormat time = new SimpleDateFormat("dd.MM.yyyy · HH:mm", Locale.getDefault());
            int count = 0;
            for (int i = 0; i < history.length(); i++) {
                JSONObject item = history.optJSONObject(i);
                if (item == null) continue;
                String name = item.optString("name", "Файл");
                String url = item.optString("url", "");
                String site = platformName(url);
                String mode = item.optString("mode", "");
                String date = item.optLong("time") > 0 ? time.format(new Date(item.optLong("time"))) : "Дата неизвестна";
                String state = item.optString("status", "complete");
                boolean failed = "failed".equals(state) || "error".equals(state);
                String statusLabel = failed ? "Не завершено" : "Сохранено";
                if (!(name + " " + site + " " + labelFor(mode) + " " + date + " " + statusLabel)
                        .toLowerCase(Locale.ROOT).contains(query)) continue;
                count++;
                JSONArray fileUris = item.optJSONArray("uris");
                ArrayList<Uri> uris = parseUris(fileUris == null ? null : fileUris.toString());
                String mime = item.optString("mime", "*/*");
                long bytes = item.optLong("bytes", -1);
                String subtitle = site + " · " + labelFor(mode) + " · " + statusLabel;
                if (bytes >= 0) subtitle += " · " + formatFileSize(bytes);

                LinearLayout card = panel(historyContainer, 9);
                card.addView(text(name, 16, TEXT, true), lp());
                spaced(card, text(subtitle, 13, MUTED, false), 5);
                spaced(card, text(date, 12, MUTED, false), 4);
                LinearLayout actions = new LinearLayout(this);
                if (failed && !url.isEmpty()) {
                    addAction(actions, "Повторить", () -> {
                        selectTab(0);
                        DownloadService.enqueue(this, url, mode);
                    }, 0);
                    addAction(actions, "Убрать запись", () -> confirmRemove(item), 1);
                } else if (!uris.isEmpty()) {
                    addAction(actions, "Открыть", () -> openUris(uris, mime), 0);
                    addAction(actions, "Поделиться", () -> shareUris(uris, mime), 1);
                    addAction(actions, "Убрать запись", () -> confirmRemove(item), 2);
                } else {
                    addAction(actions, "Убрать запись", () -> confirmRemove(item), 0);
                }
                spaced(card, actions, 7);
            }
            if (count == 0) spaced(historyContainer,
                    text(query.isEmpty() ? "Пока нет загрузок" : "Ничего не найдено", 14, MUTED, false), 12);
        } catch (Exception e) {
            spaced(historyContainer, text("История недоступна", 14, MUTED, false), 12);
        }
    }

    private void confirmRemove(JSONObject record) {
        new AlertDialog.Builder(this).setTitle("Убрать запись?")
                .setMessage("Скачанный файл останется на телефоне, и статистика загрузок не изменится.")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Убрать", (dialog, which) -> removeHistoryRecord(record))
                .show();
    }

    private void removeHistoryRecord(JSONObject record) {
        SharedPreferences prefs = getSharedPreferences("hvati_prefs", MODE_PRIVATE);
        synchronized (prefs) {
            try {
                JSONArray old = new JSONArray(prefs.getString("history_json", "[]"));
                JSONArray visible = new JSONArray();
                boolean removed = false;
                for (int i = 0; i < old.length(); i++) {
                    JSONObject item = old.optJSONObject(i);
                    if (!removed && item != null && item.toString().equals(record.toString())) {
                        removed = true;
                    } else {
                        visible.put(old.get(i));
                    }
                }
                if (removed) prefs.edit().putString("history_json", visible.toString()).apply();
            } catch (Exception e) {
                Toast.makeText(this, "Не удалось убрать запись", Toast.LENGTH_SHORT).show();
            }
        }
        refreshHistory();
    }

    private String platformName(String url) {
        String domain = host(url).toLowerCase(Locale.ROOT);
        if (domainMatches(domain, "youtube.com", "youtu.be", "youtube-nocookie.com")) return "YouTube";
        if (domainMatches(domain, "vkvideo.ru", "vk.com", "vk.ru", "vk.cc")) return "VK Video";
        if (domainMatches(domain, "rutube.ru")) return "Rutube";
        if (domainMatches(domain, "instagram.com")) return "Instagram";
        if (domainMatches(domain, "pin.it", "pinterest.com", "pinterest.ru")) return "Pinterest";
        if (domainMatches(domain, "tiktok.com")) return "TikTok";
        if (domainMatches(domain, "dzen.ru", "zen.yandex.ru")) return "Дзен";
        if (domainMatches(domain, "ok.ru", "odnoklassniki.ru")) return "Одноклассники";
        return domain;
    }

    private boolean domainMatches(String source, String... options) {
        for (String domain : options) {
            if (source.equals(domain) || source.endsWith("." + domain)) return true;
        }
        return false;
    }

    private void updateRecommendation(String raw) {
        String url = extractUrl(raw);
        if (url == null) {
            platform.setText("Площадка появится после вставки ссылки");
            recommendation.setVisibility(View.GONE);
            return;
        }
        String site = platformName(url);
        String icon;
        switch (site) {
            case "YouTube":
            case "VK Video":
            case "Rutube": icon = "▷"; break;
            case "Instagram":
            case "Pinterest": icon = "◉"; break;
            case "TikTok": icon = "♫"; break;
            default: icon = "◇"; break;
        }
        platform.setText(icon + "  " + site);
        String hint = "";
        String low = url.toLowerCase(Locale.ROOT);
        if (low.matches(".*\\.(jpg|jpeg|png|webp|gif|avif|heic)(\\?.*)?$")
                || ("Instagram".equals(site) && (low.contains("/p/") || low.contains("/carousel/")))) {
            hint = "Для фото или карусели выбери «Фото».";
        }
        if ("YouTube".equals(site) || "Instagram".equals(site) || "TikTok".equals(site) || "Pinterest".equals(site)) {
            if (!hint.isEmpty()) hint += "\n";
            hint += VPN_TEXT;
        }
        recommendation.setText(hint);
        recommendation.setVisibility(hint.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void scheduleProbe(String raw) {
        final String url = extractUrl(raw);
        if (java.util.Objects.equals(url, probeUrl)) return;
        probeUrl = url;
        resetSizeLabels();
        final int generation = ++probeGeneration;
        cancelPendingProbe();
        if (url == null || probeDestroyed) return;
        pendingProbe = () -> runProbe(url, generation);
        probeHandler.postDelayed(pendingProbe, 650);
    }

    private void runProbe(String url, int generation) {
        if (probeDestroyed || generation != probeGeneration) return;
        final Context appContext = getApplicationContext();
        probeFuture = PROBE_EXECUTOR.submit(() -> {
            if (probeDestroyed || generation != probeGeneration) return;
            try {
                JSONObject sizes = new JSONObject(PythonEngineClient.probe(appContext, url));
                runOnUiThread(() -> {
                    if (probeDestroyed || generation != probeGeneration || isFinishing()) return;
                    if (!url.equals(extractUrl(urlBox.getText().toString()))) return;
                    JSONObject actual = sizes.optJSONObject("actual_quality");
                    applySizeLabel(mode240, "240p", sizes.optLong("240", 0), actual, "240");
                    applySizeLabel(mode480, "480p", sizes.optLong("480", 0), actual, "480");
                    applySizeLabel(mode720, "720p", sizes.optLong("720", 0), actual, "720");
                    applySizeLabel(mode1080, "1080p", sizes.optLong("1080", 0), actual, "1080");
                    long bytes = sizes.optLong("mp3", 0);
                    audioEstimate.setText(bytes > 0 ? "Примерный размер MP3: " + formatFileSize(bytes) : "");
                    audioEstimate.setVisibility("mp3".equals(selectedMode) && bytes > 0 ? View.VISIBLE : View.GONE);
                });
            } catch (Exception ignored) {
                // Optional metadata: keep the ordinary buttons on any failure.
            }
        });
    }

    private void resetSizeLabels() {
        if (mode240 != null) mode240.setText("240p");
        if (mode480 != null) mode480.setText("480p");
        if (mode720 != null) mode720.setText("720p");
        if (mode1080 != null) mode1080.setText("1080p");
        if (audioEstimate != null) {
            audioEstimate.setText("");
            audioEstimate.setVisibility(View.GONE);
        }
    }

    private void applySizeLabel(Button button, String base, long bytes, JSONObject actual, String key) {
        if (button == null) return;
        String labels = base;
        int px = actual == null ? 0 : actual.optInt(key, 0);
        if (px > 0 && !key.equals(Integer.toString(px))) labels += " → " + px + "p";
        if (bytes > 0) labels += "\n≈ " + formatFileSize(bytes);
        button.setText(labels);
    }

    private String formatFileSize(long bytes) {
        if (bytes <= 0) return "0 Б";
        double mb = bytes / (1024.0 * 1024.0);
        if (mb < 1) return String.format(Locale.getDefault(), "%.0f КБ", Math.max(1, bytes / 1024.0));
        if (mb < 1024) return String.format(Locale.getDefault(), "%.1f МБ", mb);
        return String.format(Locale.getDefault(), "%.2f ГБ", mb / 1024.0);
    }

    private void openLast() {
        openUris(lastUris, lastMime);
    }

    private void shareLast() {
        shareUris(lastUris, lastMime);
    }

    private void openUris(ArrayList<Uri> uris, String mime) {
        if (uris == null || uris.isEmpty()) return;
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            String resolved = mime == null || "*/*".equals(mime)
                    ? getContentResolver().getType(uris.get(0)) : mime;
            intent.setDataAndType(uris.get(0), resolved);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(intent);
        } catch (Throwable e) {
            Toast.makeText(this, "Не нашёл приложение для открытия", Toast.LENGTH_SHORT).show();
        }
    }

    private void shareUris(ArrayList<Uri> uris, String mime) {
        if (uris == null || uris.isEmpty()) return;
        Intent share;
        if (uris.size() == 1) {
            share = new Intent(Intent.ACTION_SEND);
            share.putExtra(Intent.EXTRA_STREAM, uris.get(0));
        } else {
            share = new Intent(Intent.ACTION_SEND_MULTIPLE);
            share.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
        }
        share.setType(mime == null ? "*/*" : mime);
        ClipData media = ClipData.newUri(getContentResolver(), "Хвать", uris.get(0));
        for (int i = 1; i < uris.size(); i++) media.addItem(new ClipData.Item(uris.get(i)));
        share.setClipData(media);
        share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(Intent.createChooser(share, "Поделиться"));
        } catch (Exception e) {
            Toast.makeText(this, "Не нашёл приложение для отправки", Toast.LENGTH_SHORT).show();
        }
    }

    private void openFilesFolder(String mime) {
        try {
            Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            picker.addCategory(Intent.CATEGORY_OPENABLE);
            picker.setType("*/*");
            if (mime != null) {
                String folder = mime.startsWith("video/") ? "Movies"
                        : mime.startsWith("audio/") ? "Music" : "Pictures";
                Uri location = DocumentsContract.buildDocumentUri(
                        "com.android.externalstorage.documents", "primary:" + folder + "/Hvati");
                picker.putExtra(DocumentsContract.EXTRA_INITIAL_URI, location);
            }
            startActivity(picker);
        } catch (Exception ignored) {
            Toast.makeText(this, "Открой приложение «Файлы»", Toast.LENGTH_SHORT).show();
        }
    }

    private void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Throwable e) {
            Toast.makeText(this, url, Toast.LENGTH_LONG).show();
        }
    }

    private ArrayList<Uri> parseUris(String json) {
        ArrayList<Uri> result = new ArrayList<>();
        if (json == null) return result;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) result.add(Uri.parse(arr.getString(i)));
        } catch (Throwable ignored) { }
        return result;
    }

    private String extractUrl(String text) {
        if (text == null) return null;
        Matcher m = URL_PATTERN.matcher(text);
        if (!m.find()) return null;
        String url = m.group();
        while (url.endsWith(")") || url.endsWith("]") || url.endsWith("}")
                || url.endsWith(",") || url.endsWith(".") || url.endsWith(";")) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    private String labelFor(String mode) {
        if (mode == null) return "";
        switch (mode) {
            case "240": return "240P";
            case "480": return "480P";
            case "720": return "720P";
            case "1080": return "1080P";
            case "mp3": return "MP3 из видео";
            case "images": return "Фото / карусель";
            default: return mode == null ? "" : mode;
        }
    }

    private String host(String url) {
        try {
            String host = Uri.parse(url).getHost();
            return host == null ? "ссылка" : host.replace("www.", "");
        } catch (Throwable e) {
            return "ссылка";
        }
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextSize(size);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private LinearLayout.LayoutParams lp() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
    }

    private LinearLayout.LayoutParams halfLp(boolean right) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, -2, 1f);
        if (right) p.leftMargin = dp(5);
        else p.rightMargin = dp(5);
        return p;
    }

    private LinearLayout.LayoutParams thirdLp(boolean leftGap, boolean noRightGap) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, -2, 1f);
        if (leftGap) p.leftMargin = dp(4);
        if (!noRightGap) p.rightMargin = dp(4);
        return p;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 101);
        }
    }
}
