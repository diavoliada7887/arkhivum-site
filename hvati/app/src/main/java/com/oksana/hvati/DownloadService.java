package com.oksana.hvati;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.IBinder;
import android.os.StatFs;
import android.os.PowerManager;
import android.os.Handler;
import android.os.Looper;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.provider.MediaStore;

import com.arthenica.ffmpegkit.FFmpegKit;
import com.arthenica.ffmpegkit.FFmpegSession;
import com.arthenica.ffmpegkit.ReturnCode;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileReader;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.text.SimpleDateFormat;
import java.util.Date;

public class DownloadService extends Service {

    public static final String ACTION_ENQUEUE = "com.oksana.hvati.ENQUEUE";
    public static final String ACTION_CANCEL = "com.oksana.hvati.CANCEL";
    public static final String ACTION_RETRY = "com.oksana.hvati.RETRY";

    public static final String EVENT_PROGRESS = "com.oksana.hvati.EVENT_PROGRESS";
    public static final String EVENT_QUEUE = "com.oksana.hvati.EVENT_QUEUE";
    public static final String EVENT_COMPLETE = "com.oksana.hvati.EVENT_COMPLETE";
    public static final String EVENT_ERROR = "com.oksana.hvati.EVENT_ERROR";

    public static final String EXTRA_URL = "url";
    public static final String EXTRA_MODE = "mode";
    public static final String EXTRA_TASK_ID = "task_id";
    public static final String EXTRA_PERCENT = "percent";
    public static final String EXTRA_STAGE = "stage";
    public static final String EXTRA_DETAILS = "details";
    public static final String EXTRA_QUEUE_JSON = "queue_json";
    public static final String EXTRA_URIS_JSON = "uris_json";
    public static final String EXTRA_MIME = "mime";
    public static final String EXTRA_NAME = "name";
    public static final String EXTRA_MESSAGE = "message";

    private static final String CHANNEL_ID = "hvati_downloads";
    private static final int FOREGROUND_ID = 4100;
    private static final String PREFS = "hvati_prefs";
    private static final String PREF_HISTORY = "history_json";
    private static final String PREF_QUEUE = "download_queue_v1";
    private static final String PREF_STATS = "download_stats_json";
    private static volatile DownloadService activeService;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ArrayList<Task> paused = new ArrayList<>();
    private boolean destroyed;
    private int latestStartId;

    private static final class TaskCancelled extends Exception {
        TaskCancelled() { super("CANCELLED_BY_USER"); }
    }

    private final ArrayDeque<Task> queue = new ArrayDeque<>();
    private final Object queueLock = new Object();
    private volatile Task currentTask;
    private volatile Thread worker;

    private static class Task {
        final String id;
        final String url;
        final String mode;
        volatile File cancelFile;
        volatile long ffmpegSessionId = -1;
        volatile boolean cancelled;
        volatile boolean interrupted;
        volatile boolean finished;

        Task(String id, String url, String mode) {
            this.id = id;
            this.url = url;
            this.mode = mode;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        recoverPendingMedia();
        synchronized (queueLock) {
            for (Task task : readSavedQueue(this)) paused.add(task);
            // Do not automatically start interrupted work after a restart.
            persistQueueLocked();
        }
        activeService = this;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        latestStartId = startId;
        if (intent == null) return START_NOT_STICKY;
        String action = intent.getAction();
        if (ACTION_CANCEL.equals(action)) {
            cancelTask(intent.getStringExtra(EXTRA_TASK_ID));
            synchronized (queueLock) {
                if (worker == null && queue.isEmpty()) stopSelf(startId);
            }
            return START_NOT_STICKY;
        }
        if (!ACTION_ENQUEUE.equals(action) && !ACTION_RETRY.equals(action)) return START_NOT_STICKY;
        String url = intent.getStringExtra(EXTRA_URL);
        String mode = intent.getStringExtra(EXTRA_MODE);
        String id = intent.getStringExtra(EXTRA_TASK_ID);
        synchronized (queueLock) {
            Task resume = null;
            for (Task task : paused) {
                if (task.id.equals(id) || (task.url.equals(url) && task.mode.equals(mode))) {
                    resume = task;
                    break;
                }
            }
            if (resume != null) {
                url = resume.url;
                mode = resume.mode;
            }
            if (url == null || mode == null) { stopSelf(startId); return START_NOT_STICKY; }
            Task task = resume == null ? new Task(UUID.randomUUID().toString(), url, mode)
                    : new Task(resume.id, url, mode);
            boolean duplicate = sameRequest(currentTask, task);
            for (Task queued : queue) duplicate |= sameRequest(queued, task);
            if (!duplicate) {
                paused.remove(resume);
                queue.offer(task);
                persistQueueLocked();
            }
            try {
                // startForegroundService must be answered even on a duplicate enqueue.
                ensureForeground(duplicate ? "Загрузка уже начата" : "Подготовка загрузки…",
                        queueSizeIncludingCurrent(), -1);
            } catch (RuntimeException e) {
                if (!duplicate) {
                    queue.remove(task);
                    paused.add(task);
                    persistQueueLocked();
                }
                publishError(task, "Android не дал запустить фоновую загрузку");
                if (worker == null) stopSelf(startId);
                return START_NOT_STICKY;
            }
            if (worker == null) {
                worker = new Thread(this::processQueue, "hvati-download-worker");
                worker.start();
            }
        }
        broadcastQueue();
        return START_NOT_STICKY;
    }

    private static boolean sameRequest(Task a, Task b) {
        return a != null && a.url.equals(b.url) && a.mode.equals(b.mode);
    }

    public static void resume(Context context, String id) {
        Intent intent = new Intent(context, DownloadService.class).setAction(ACTION_RETRY)
                .putExtra(EXTRA_TASK_ID, id);
        try {
            context.startForegroundService(intent);
        } catch (RuntimeException ignored) {
            refreshQueue(context);
        }
    }

    public static void refreshQueue(Context context) {
        DownloadService service = activeService;
        if (service != null) {
            service.broadcastQueue();
        } else {
            JSONArray rows = new JSONArray();
            for (Task t : readSavedQueue(context)) {
                try { rows.put(taskJson(t, "paused")); } catch (Exception ignored) {}
            }
            Intent intent = new Intent(EVENT_QUEUE).setPackage(context.getPackageName())
                    .putExtra(EXTRA_QUEUE_JSON, rows.toString());
            context.sendBroadcast(intent);
        }
    }

    private static List<Task> readSavedQueue(Context context) {
        List<Task> rows = new ArrayList<>();
        try {
            JSONArray items = new JSONArray(context.getSharedPreferences(PREFS, MODE_PRIVATE)
                    .getString(PREF_QUEUE, "[]"));
            for (int i = 0; i < items.length(); i++) {
                JSONObject row = items.getJSONObject(i);
                rows.add(new Task(row.getString("id"), row.getString("url"), row.getString("mode")));
            }
        } catch (Exception ignored) {}
        return rows;
    }

    private void persistQueueLocked() {
        JSONArray rows = new JSONArray();
        try {
            if (currentTask != null && !currentTask.cancelled && !currentTask.finished && !paused.contains(currentTask)) rows.put(taskJson(currentTask, "current"));
            for (Task task : queue) rows.put(taskJson(task, "queued"));
            for (Task task : paused) rows.put(taskJson(task, "paused"));
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(PREF_QUEUE, rows.toString()).commit();
        } catch (Exception ignored) {}
    }

    public static void enqueue(Context context, String url, String mode) {
        Intent intent = new Intent(context, DownloadService.class);
        intent.setAction(ACTION_ENQUEUE);
        intent.putExtra(EXTRA_URL, url);
        intent.putExtra(EXTRA_MODE, mode);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (Throwable e) {
            Intent error = new Intent(EVENT_ERROR);
            error.setPackage(context.getPackageName());
            error.putExtra(EXTRA_URL, url);
            error.putExtra(EXTRA_MODE, mode);
            error.putExtra(EXTRA_MESSAGE, "Android не дал запустить фоновую загрузку: " + e.getClass().getSimpleName());
            context.sendBroadcast(error);
        }
    }

    public static void cancel(Context context, String taskId) {
        Intent intent = new Intent(context, DownloadService.class);
        intent.setAction(ACTION_CANCEL);
        intent.putExtra(EXTRA_TASK_ID, taskId);
        context.startService(intent);
    }

    private void cancelTask(String id) {
        if (id == null) return;
        Task current;
        synchronized (queueLock) {
            current = currentTask;
            if (current != null && id.equals(current.id)) {
                if (current.finished) return;
                current.cancelled = true;
            } else {
                queue.removeIf(task -> id.equals(task.id));
                for (int i = 0; i < paused.size(); i++) {
                    if (id.equals(paused.get(i).id)) {
                        Task removed = paused.remove(i);
                        if (!sameRequest(currentTask, removed)) deleteResumeFiles(removed);
                        break;
                    }
                }
                current = null;
            }
            persistQueueLocked();
        }
        if (current != null) {
            signalStop(current);
            publishProgress(current, -1, "Отмена…", "");
        }
        broadcastQueue();
    }

    private void deleteResumeFiles(Task task) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((task.mode + "|" + task.url).getBytes(StandardCharsets.UTF_8));
            StringBuilder id = new StringBuilder(18);
            for (int i = 0; i < 9; i++) id.append(String.format(Locale.ROOT, "%02x", digest[i] & 255));
            File downloadRoot = new File(getNoBackupFilesDir(), "downloads");
            File original = new File(downloadRoot, id.toString());
            File trash = new File(downloadRoot, "purge-" + UUID.randomUUID());
            if (original.renameTo(trash)) new Thread(() -> deleteRecursively(trash), "hvati-purge").start();
        } catch (Exception ignored) {}
    }

    private void signalStop(Task task) {
        synchronized (task) {
            if (task.cancelFile != null) {
                try { task.cancelFile.createNewFile(); } catch (Exception ignored) {}
            }
            if (task.ffmpegSessionId >= 0) FFmpegKit.cancel(task.ffmpegSessionId);
        }
    }

    private static void checkCancellation(Task task) throws TaskCancelled {
        if (task.cancelled || task.interrupted) throw new TaskCancelled();
    }

    @Override public void onTimeout(int startId, int foregroundServiceType) {
        pauseForShutdown();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override public void onDestroy() {
        if (activeService == this) activeService = null;
        pauseForShutdown();
        super.onDestroy();
    }

    private void pauseForShutdown() {
        Task running;
        synchronized (queueLock) {
            destroyed = true;
            running = currentTask;
            if (running != null) running.interrupted = true;
            persistQueueLocked();
        }
        if (running != null) signalStop(running);
    }

    private void processQueue() {
        while (true) {
            Task task;
            synchronized (queueLock) {
                if (destroyed) { worker = null; return; }
                task = queue.poll();
                currentTask = task;
                persistQueueLocked();
                if (task == null) {
                    worker = null;
                    main.post(() -> {
                        synchronized (queueLock) {
                            if (worker != null || destroyed) return;
                            stopForeground(STOP_FOREGROUND_REMOVE);
                            stopSelf(latestStartId);
                        }
                    });
                    return;
                }
            }
            broadcastQueue();
            processTask(task);
            synchronized (queueLock) {
                if (destroyed) { worker = null; return; }
                currentTask = null;
                persistQueueLocked();
            }
            broadcastQueue();
        }
    }

    private void processTask(Task task) {
        File legacy = new File(getCacheDir(), "yt_downloads");
        File root = new File(getNoBackupFilesDir(), "downloads");
        if (!root.exists() && legacy.isDirectory()) legacy.renameTo(root);
        root.mkdirs();

        File progressFile = new File(getCacheDir(), "progress_" + task.id + ".txt");
        File cancelFile = new File(getCacheDir(), "cancel_" + task.id);
        synchronized (task) {
            cancelFile.delete();
            task.cancelFile = cancelFile;
        }
        progressFile.delete();

        PowerManager.WakeLock wakeLock = null;
        ArrayList<Uri> savedUris = new ArrayList<>();
        boolean committed = false;
        try {
            checkCancellation(task);
            PowerManager power = getSystemService(PowerManager.class);
            if (power != null) {
                wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hvati:active-download");
                wakeLock.setReferenceCounted(false);
                // Safety cap exceeds the Android 15 dataSync FGS budget.
                wakeLock.acquire(TimeUnit.HOURS.toMillis(6));
            }
            publishProgress(task, -1, "Получаю данные…", "");
            ensureSpace(root, 120L * 1024L * 1024L);

            AtomicBoolean monitorRunning = new AtomicBoolean(true);
            Thread monitor = new Thread(
                    () -> monitorProgress(task, progressFile, monitorRunning),
                    "hvati-progress"
            );
            monitor.start();

            JSONObject json;
            long extractStarted = android.os.SystemClock.elapsedRealtime();
            try {
                Bundle data = new Bundle();
                data.putString("url", task.url);
                data.putString("mode", task.mode);
                data.putString("root", root.getAbsolutePath());
                data.putString("progress", progressFile.getAbsolutePath());
                data.putString("cancel", cancelFile.getAbsolutePath());
                json = new JSONObject(PythonEngineClient.invoke(getApplicationContext(), "download",
                        task.id, data, () -> task.cancelled || task.interrupted));
            } finally {
                logStage("extract_download", android.os.SystemClock.elapsedRealtime() - extractStarted, 0);
                monitorRunning.set(false);
                try {
                    monitor.join(1000);
                } catch (InterruptedException ignored) {
                }
            }

            checkCancellation(task);
            String kind = json.getString("kind");
            JSONObject times = json.optJSONObject("timings_ms");
            if (times != null) {
                for (String phase : Arrays.asList("metadata", "format_selection", "single", "video", "audio")) {
                    if (times.has(phase)) logStage(phase, times.optLong(phase), 0);
                }
            }
            long savedBytes = 0;
            ArrayList<String> savedNames = new ArrayList<>();
            String mime = "application/octet-stream";
            File cleanupAnchor = null;

            if ("gallery".equals(kind)) {
                JSONArray files = json.getJSONArray("files");

                for (int i = 0; i < files.length(); i++) {
                    File source = new File(files.getString(i));
                    if (cleanupAnchor == null) cleanupAnchor = source;

                    int percent = 90
                            + (int) Math.floor((i + 1) * 9.0 / Math.max(1, files.length()));
                    publishProgress(
                            task,
                            percent,
                            "Сохраняю карусель…",
                            (i + 1) + " / " + files.length()
                    );

                    if (mimeForName(source.getName()).startsWith("video/")) requireTracks(source, true, false);
                    if (!source.isFile() || source.length() == 0) throw new IllegalStateException("Ошибка проверки медиа");
                    Uri uri = saveToDownloads(task, source);
                    savedBytes += source.length();
                    savedUris.add(uri);
                    savedNames.add(source.getName());
                }

                mime = "*/*";

            } else {
                String outputName = json.optString("output_name", "download");
                File output;

                if ("mp3".equals(kind)) {
                    File source = new File(json.getString("source"));
                    cleanupAnchor = source;
                    output = convertToMp3(task, source, processingDirectory(root, source), outputName);

                } else if ("merge".equals(kind)) {
                    File video = new File(json.getString("video"));
                    File audio = new File(json.getString("audio"));
                    cleanupAnchor = video;
                    output = mergeVideoAudio(
                            task, video,
                            audio,
                            processingDirectory(root, video),
                            outputName
                    );

                } else {
                    output = new File(json.getString("source"));
                    cleanupAnchor = output;
                }

                checkCancellation(task);
                requireTracks(output, !"mp3".equals(kind), "merge".equals(kind) || "mp3".equals(kind)
                        || json.optBoolean("has_audio", false));
                Uri uri = saveToDownloads(task, output);
                savedBytes += output.length();
                savedUris.add(uri);
                savedNames.add(output.getName());
                mime = mimeForName(output.getName());
            }

            String displayName = savedNames.size() == 1
                    ? savedNames.get(0)
                    : "Карусель · " + savedNames.size() + " файлов";

            synchronized (queueLock) {
                checkCancellation(task);
                publishSavedFiles(task, savedUris);
                committed = recordHistory(task, savedUris, displayName, mime, savedBytes);
                if (!committed) throw new IllegalStateException("Не удалось сохранить запись о загрузке");
                task.finished = true;
                persistQueueLocked();
            }
            String detail = displayName;
            int actualQuality = json.optInt("actual_quality");
            if (actualQuality > 0) detail += " · " + actualQuality + "p";
            if ("single".equals(kind) && json.has("has_audio") && !json.optBoolean("has_audio"))
                detail += " · В исходном видео нет звука";
            publishComplete(task, savedUris, displayName, mime, detail);
            showCompletedNotification(task, savedUris, displayName, mime);

            if (cleanupAnchor != null) {
                cleanupSessionContaining(root, cleanupAnchor);
            }

        } catch (Throwable e) {
            String message = e.getMessage();
            if (message == null || message.trim().isEmpty()) {
                message = e.getClass().getSimpleName();
            }

            if (task.interrupted) return;
            if (task.cancelled || e instanceof TaskCancelled || message.contains("CANCELLED_BY_USER")) {
                synchronized (queueLock) {
                    if (!paused.contains(task)) paused.add(task);
                    persistQueueLocked();
                }
                publishCancelled(task);
            } else if (!committed) {
                synchronized (queueLock) {
                    if (!task.cancelled) {
                        paused.add(task);
                        recordFailure(task);
                        persistQueueLocked();
                    }
                }
                String userMessage = friendlyError(message);
                publishError(task, userMessage);
                showErrorNotification(task, userMessage);
            }

        } finally {
            if (!committed) for (Uri uri : savedUris) {
                try { getContentResolver().delete(uri, null, null); } catch (RuntimeException ignored) {}
            }
            if (!committed) clearPendingMedia();
            if (wakeLock != null && wakeLock.isHeld()) {
                try { wakeLock.release(); } catch (RuntimeException ignored) {}
            }
            progressFile.delete();
            cancelFile.delete();
        }
    }

    private void monitorProgress(Task task, File progressFile, AtomicBoolean running) {
        String last = "";

        while (running.get()) {
            try {
                if (progressFile.exists()) {
                    String line;
                    try (BufferedReader reader = new BufferedReader(new FileReader(progressFile))) {
                        line = reader.readLine();
                    }

                    if (line != null && !line.equals(last)) {
                        last = line;
                        String[] p = line.split("\\t", -1);

                        if (p.length >= 6) {
                            int percent = Integer.parseInt(p[0]);
                            String stage = p[1];
                            long downloaded = Long.parseLong(p[2]);
                            long total = Long.parseLong(p[3]);
                            long speed = Long.parseLong(p[4]);
                            long eta = Long.parseLong(p[5]);

                            publishProgress(
                                    task,
                                    percent,
                                    stage,
                                    progressDetails(downloaded, total, speed, eta)
                                            + (p.length >= 8 && !p[7].isEmpty() && !"0".equals(p[7])
                                                ? " · " + p[7] + "p" : "")
                                            + (p.length >= 7 && !p[6].isEmpty() ? " · " + p[6] : "")
                            );
                        }
                    }
                }

                Thread.sleep(180);

            } catch (Throwable ignored) {
                try {
                    Thread.sleep(250);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    private void publishProgress(Task task, int percent, String stage, String details) {
        if (task.interrupted || task.finished || (task.cancelled && !"Отмена…".equals(stage))) return;
        Intent intent = new Intent(EVENT_PROGRESS);
        intent.setPackage(getPackageName());
        intent.putExtra(EXTRA_TASK_ID, task.id);
        intent.putExtra(EXTRA_PERCENT, percent);
        intent.putExtra(EXTRA_STAGE, stage);
        intent.putExtra(EXTRA_DETAILS, details);
        sendBroadcast(intent);

        main.post(() -> {
            synchronized (queueLock) {
                if (currentTask == task && !destroyed)
                    ensureForeground(stage, queueSizeIncludingCurrent(), percent);
            }
        });
    }

    private void publishComplete(
            Task task,
            ArrayList<Uri> uris,
            String name,
            String mime,
            String detail
    ) {
        Intent intent = new Intent(EVENT_COMPLETE);
        intent.setPackage(getPackageName());
        intent.putExtra(EXTRA_TASK_ID, task.id);
        intent.putExtra(EXTRA_URL, task.url);
        intent.putExtra(EXTRA_MODE, task.mode);
        intent.putExtra(EXTRA_NAME, name);
        intent.putExtra(EXTRA_DETAILS, detail);
        intent.putExtra(EXTRA_MIME, mime);
        intent.putExtra(EXTRA_URIS_JSON, urisToJson(uris).toString());
        sendBroadcast(intent);
    }

    private void publishError(Task task, String message) {
        Intent intent = new Intent(EVENT_ERROR);
        intent.setPackage(getPackageName());
        intent.putExtra(EXTRA_TASK_ID, task.id);
        intent.putExtra(EXTRA_URL, task.url);
        intent.putExtra(EXTRA_MODE, task.mode);
        intent.putExtra(EXTRA_MESSAGE, message);
        sendBroadcast(intent);
    }

    private void publishCancelled(Task task) {
        Intent intent = new Intent(EVENT_ERROR);
        intent.setPackage(getPackageName());
        intent.putExtra(EXTRA_TASK_ID, task.id);
        intent.putExtra(EXTRA_URL, task.url);
        intent.putExtra(EXTRA_MODE, task.mode);
        intent.putExtra(EXTRA_MESSAGE, "Отменено");
        sendBroadcast(intent);
    }

    private void broadcastQueue() {
        try {
            JSONArray arr = new JSONArray();

            Task current = currentTask;
            if (current != null) {
                arr.put(taskJson(current, "current"));
            }

            synchronized (queueLock) {
                for (Task task : queue) arr.put(taskJson(task, "queued"));
                for (Task task : paused) if (task != current) arr.put(taskJson(task, "paused"));
            }

            Intent intent = new Intent(EVENT_QUEUE);
            intent.setPackage(getPackageName());
            intent.putExtra(EXTRA_QUEUE_JSON, arr.toString());
            sendBroadcast(intent);

        } catch (Throwable ignored) {
        }
    }

    private static JSONObject taskJson(Task task, String state) throws Exception {
        JSONObject object = new JSONObject();
        object.put("id", task.id);
        object.put("url", task.url);
        object.put("mode", task.mode);
        object.put("state", state);
        return object;
    }

    private int queueSizeIncludingCurrent() {
        synchronized (queueLock) {
            return queue.size() + (currentTask == null ? 0 : 1);
        }
    }

    private void ensureForeground(String stage, int count, int percent) {
        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(
                        count > 1
                                ? "Хвать · ещё " + (count - 1) + " в очереди"
                                : "Хвать"
                )
                .setContentText(stage)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setContentIntent(mainPendingIntent());

        if (percent >= 0) {
            builder.setProgress(100, Math.min(100, percent), false);
        } else {
            builder.setProgress(100, 0, true);
        }

        Task current = currentTask;
        if (current != null) {
            Intent cancel = new Intent(this, DownloadService.class);
            cancel.setAction(ACTION_CANCEL);
            cancel.putExtra(EXTRA_TASK_ID, current.id);

            PendingIntent cancelPi = PendingIntent.getService(
                    this,
                    current.id.hashCode(),
                    cancel,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
            );

            builder.addAction(
                    new Notification.Action.Builder(R.drawable.ic_notification, "Отменить", cancelPi).build()
            );
        }

        startForeground(FOREGROUND_ID, builder.build());
    }

    private void showCompletedNotification(
            Task task,
            ArrayList<Uri> uris,
            String name,
            String mime
    ) {
        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Готово")
                .setContentText(name)
                .setAutoCancel(true)
                .setContentIntent(mainPendingIntent());

        PendingIntent openPi = openPendingIntent(
                uris,
                mime,
                task.id.hashCode() + 11
        );
        PendingIntent sharePi = sharePendingIntent(
                uris,
                mime,
                task.id.hashCode() + 12
        );
        PendingIntent folderPi = folderPendingIntent(
                task.id.hashCode() + 13
        );

        if (openPi != null) {
            builder.addAction(
                    new Notification.Action.Builder(R.drawable.ic_notification, "Открыть", openPi).build()
            );
        }
        if (sharePi != null) {
            builder.addAction(
                    new Notification.Action.Builder(R.drawable.ic_notification, "Поделиться", sharePi).build()
            );
        }
        if (folderPi != null) {
            builder.addAction(
                    new Notification.Action.Builder(R.drawable.ic_notification, "Папка", folderPi).build()
            );
        }

        getSystemService(NotificationManager.class).notify(
                5000 + Math.abs(task.id.hashCode() % 1000),
                builder.build()
        );
    }

    private void showErrorNotification(Task task, String message) {
        Intent retry = new Intent(this, DownloadService.class);
        retry.setAction(ACTION_RETRY);
        retry.putExtra(EXTRA_TASK_ID, task.id);
        retry.putExtra(EXTRA_URL, task.url);
        retry.putExtra(EXTRA_MODE, task.mode);

        PendingIntent retryPi = PendingIntent.getService(
                this,
                task.id.hashCode() + 20,
                retry,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        Notification notification = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Не удалось скачать")
                .setContentText(shorten(message, 90))
                .setStyle(new Notification.BigTextStyle().bigText(message))
                .setAutoCancel(true)
                .setContentIntent(mainPendingIntent())
                .addAction(
                        new Notification.Action.Builder(R.drawable.ic_notification, "Повторить", retryPi).build()
                )
                .build();

        getSystemService(NotificationManager.class).notify(
                6000 + Math.abs(task.id.hashCode() % 1000),
                notification
        );
    }

    private PendingIntent mainPendingIntent() {
        Intent intent = new Intent(this, MainActivity.class);
        intent.addFlags(
                Intent.FLAG_ACTIVITY_SINGLE_TOP
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
        );

        return PendingIntent.getActivity(
                this,
                1,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    private PendingIntent openPendingIntent(
            ArrayList<Uri> uris,
            String mime,
            int requestCode
    ) {
        if (uris.isEmpty()) return null;

        Intent open = new Intent(Intent.ACTION_VIEW);
        open.setDataAndType(
                uris.get(0),
                "*/*".equals(mime) ? null : mime
        );
        open.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);

        return PendingIntent.getActivity(
                this,
                requestCode,
                open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    private PendingIntent sharePendingIntent(
            ArrayList<Uri> uris,
            String mime,
            int requestCode
    ) {
        if (uris.isEmpty()) return null;

        Intent share;
        if (uris.size() == 1) {
            share = new Intent(Intent.ACTION_SEND);
            share.putExtra(Intent.EXTRA_STREAM, uris.get(0));
        } else {
            share = new Intent(Intent.ACTION_SEND_MULTIPLE);
            share.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
        }

        share.setType(mime);
        share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);

        Intent chooser = Intent.createChooser(share, "Поделиться");

        return PendingIntent.getActivity(
                this,
                requestCode,
                chooser,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    private PendingIntent folderPendingIntent(int requestCode) {
        Intent folder = new Intent(
                Intent.ACTION_VIEW,
                MediaStore.Downloads.EXTERNAL_CONTENT_URI
        );

        return PendingIntent.getActivity(
                this,
                requestCode,
                folder,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    private void createNotificationChannel() {
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "Загрузки Хвать",
                NotificationManager.IMPORTANCE_LOW
        );
        channel.setDescription("Прогресс фоновых загрузок");

        getSystemService(NotificationManager.class)
                .createNotificationChannel(channel);
    }

    private Uri saveToDownloads(Task task, File source) throws Exception {
        checkCancellation(task);
        final String name = source.getName(), mime = mimeForName(name);
        final String relative;
        final Uri collection;
        if (mime.startsWith("video/")) {
            collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
            relative = Environment.DIRECTORY_MOVIES + "/Hvati";
        } else if (mime.startsWith("image/")) {
            collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
            relative = Environment.DIRECTORY_PICTURES + "/Hvati";
        } else if (mime.startsWith("audio/")) {
            collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
            relative = Environment.DIRECTORY_MUSIC + "/Hvati";
        } else {
            collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
            relative = Environment.DIRECTORY_DOWNLOADS + "/Hvati";
        }
        ensureSpace(Environment.getExternalStorageDirectory(), source.length());
        final ContentResolver resolver = getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, relative);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = resolver.insert(collection, values);
        if (uri == null) throw new IllegalStateException("Android не создал файл в медиатеке");
        long started = android.os.SystemClock.elapsedRealtime();
        try {
            trackPendingMedia(uri);
            long length = source.length(), written = 0, last = 0;
            try (InputStream in = new FileInputStream(source); OutputStream out = resolver.openOutputStream(uri)) {
                if (out == null) throw new IllegalStateException("Android не открыл файл для записи");
                byte[] buffer = new byte[1024 * 512];
                while (true) {
                    checkCancellation(task);
                    int n = in.read(buffer);
                    if (n == -1) break;
                    out.write(buffer, 0, n);
                    written += n;
                    long now = android.os.SystemClock.elapsedRealtime();
                    if (now - last >= 250) {
                        int percent = length > 0 ? (int) Math.min(99, 100.0 * written / length) : -1;
                        publishProgress(task, percent, "Сохраняю файл…", formatBytes(written) + " / " + formatBytes(length));
                        last = now;
                    }
                }
                checkCancellation(task);
                out.flush();
            }
            if (written == 0 || written != length) throw new IllegalStateException("Запись файла не завершена");
            checkCancellation(task);
            // Keep the entry hidden until all outputs have been written.
            logStage("media_write", android.os.SystemClock.elapsedRealtime() - started, written);
            return uri;
        } catch (Throwable e) {
            try { resolver.delete(uri, null, null); } catch (RuntimeException ignored) {}
            throw e;
        }
    }

    private void publishSavedFiles(Task task, List<Uri> uris) throws Exception {
        ContentValues done = new ContentValues();
        done.put(MediaStore.MediaColumns.IS_PENDING, 0);
        long started = android.os.SystemClock.elapsedRealtime();
        for (Uri uri : uris) {
            checkCancellation(task);
            if (getContentResolver().update(uri, done, null, null) != 1)
                throw new IllegalStateException("Ошибка регистрации файла в медиатеке");
        }
        logStage("media_index", android.os.SystemClock.elapsedRealtime() - started, 0);
    }

    private static final class Tracks {
        String video = "", audio = "";
        long durationMs;
    }

    private Tracks requireTracks(File file, boolean video, boolean audio) throws Exception {
        if (!file.isFile() || file.length() == 0) throw new IllegalStateException("Файл пуст");
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getAbsolutePath());
            Tracks tracks = new Tracks();
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/") && tracks.video.isEmpty()) tracks.video = mime;
                if (mime != null && mime.startsWith("audio/") && tracks.audio.isEmpty()) tracks.audio = mime;
                if (format.containsKey(MediaFormat.KEY_DURATION))
                    tracks.durationMs = Math.max(tracks.durationMs, format.getLong(MediaFormat.KEY_DURATION) / 1000);
            }
            if ((video && tracks.video.isEmpty()) || (audio && tracks.audio.isEmpty()))
                throw new IllegalStateException("Проверка медиа: нет ожидаемой дорожки");
            if (video || audio) {
                for (int i = 0; i < extractor.getTrackCount(); i++) {
                    String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                    if (mime == null || !(video && mime.startsWith("video/") || audio && mime.startsWith("audio/"))) continue;
                    extractor.selectTrack(i);
                    if (extractor.getSampleTime() < 0) {
                        throw new IllegalStateException("Проверка медиа: дорожка не читается");
                    }
                    extractor.unselectTrack(i);
                }
            }
            return tracks;
        } finally {
            extractor.release();
        }
    }

    private boolean runFfmpeg(Task task, String stage, long durationMs, String[] args) throws Exception {
        final CountDownLatch ended = new CountDownLatch(1);
        final long started = android.os.SystemClock.elapsedRealtime();
        final java.util.concurrent.atomic.AtomicLong last = new java.util.concurrent.atomic.AtomicLong();
        publishProgress(task, -1, stage, "");
        FFmpegSession session;
        synchronized (task) {
            checkCancellation(task);
            session = FFmpegKit.executeWithArgumentsAsync(args, complete -> ended.countDown(), null,
                    stats -> {
                        if (task.cancelled || task.interrupted) return;
                        long now = android.os.SystemClock.elapsedRealtime(), was = last.get();
                        if (now - was < 300 || !last.compareAndSet(was, now)) return;
                        double time = stats.getTime();
                        int percent = durationMs > 0 && time >= 0
                                ? (int) Math.min(99.0, 100.0 * time / durationMs) : -1;
                        publishProgress(task, percent, stage, "");
                    });
            task.ffmpegSessionId = session.getSessionId();
        }
        try {
            while (!ended.await(220, TimeUnit.MILLISECONDS)) {
                if (task.cancelled || task.interrupted) FFmpegKit.cancel(session.getSessionId());
            }
            checkCancellation(task);
            return ReturnCode.isSuccess(session.getReturnCode());
        } finally {
            synchronized (task) { task.ffmpegSessionId = -1; }
            logStage("ffmpeg", android.os.SystemClock.elapsedRealtime() - started, 0);
        }
    }

    private static File processingDirectory(File root, File input) throws Exception {
        File base = root.getCanonicalFile();
        File dir = input.getCanonicalFile().getParentFile();
        while (dir != null && !base.equals(dir.getParentFile())) dir = dir.getParentFile();
        if (dir == null || !base.equals(dir.getParentFile())) throw new IllegalStateException("Ошибка пути обработки");
        File target = new File(dir, "processing");
        if (!target.isDirectory() && !target.mkdirs()) throw new IllegalStateException("Ошибка папки обработки");
        return target;
    }

    private static File safeTarget(File directory, String name, String extension) {
        String leaf = new File(name).getName().replaceAll("(?i)\\.(mp3|mp4|mkv)$", "");
        if (leaf.isEmpty() || ".".equals(leaf) || "..".equals(leaf)) leaf = "download";
        return new File(directory, leaf + "." + extension);
    }

    private File convertToMp3(Task task, File source, File dir, String outputName) throws Exception {
        Tracks tracks = requireTracks(source, false, true);
        File target = safeTarget(dir, outputName, "mp3");
        ensureSpace(dir, tracks.durationMs > 0 ? tracks.durationMs * 24L + 1048576 : source.length());
        boolean ok = false;
        try {
            String[] args = {"-y", "-i", source.getAbsolutePath(), "-vn", "-map_metadata", "0",
                    "-codec:a", "libmp3lame", "-b:a", "192k", target.getAbsolutePath()};
            if (!runFfmpeg(task, "Конвертирую в MP3…", tracks.durationMs, args))
                throw new IllegalStateException("Ошибка обработки FFmpeg: MP3");
            requireTracks(target, false, true);
            ok = true;
            return target;
        } finally {
            if (!ok) target.delete();
        }
    }

    private static boolean mp4Video(String mime) {
        return "video/avc".equals(mime) || "video/hevc".equals(mime) || "video/av01".equals(mime);
    }

    private File mergeVideoAudio(Task task, File video, File audio, File dir, String outputName) throws Exception {
        Tracks v = requireTracks(video, true, false), a = requireTracks(audio, false, true);
        long duration = Math.max(v.durationMs, a.durationMs);
        ensureSpace(dir, video.length() + audio.length() + Math.max(32L << 20, duration * 24L));
        boolean mp4 = mp4Video(v.video);
        File target = safeTarget(dir, outputName, mp4 ? "mp4" : "mkv");
        try {
            if (attemptMerge(task, video, audio, target, duration, !mp4 || "audio/mp4a-latm".equals(a.audio))) return target;
            checkCancellation(task);
            if (mp4) {
                target = safeTarget(dir, outputName, "mkv");
                if (attemptMerge(task, video, audio, target, duration, true)) return target;
            }
            throw new IllegalStateException("Ошибка обработки FFmpeg: склейка дорожек");
        } finally {
            if (task.cancelled || task.interrupted) target.delete();
        }
    }

    private boolean attemptMerge(Task task, File video, File audio, File target, long duration, boolean copyAudio) throws Exception {
        ArrayList<String> cmd = new ArrayList<>(Arrays.asList("-y", "-i", video.getAbsolutePath(), "-i",
                audio.getAbsolutePath(), "-map", "0:v:0", "-map", "1:a:0", "-c:v", "copy", "-c:a", copyAudio ? "copy" : "aac"));
        if (!copyAudio) cmd.addAll(Arrays.asList("-b:a", "192k"));
        cmd.add(target.getAbsolutePath());
        boolean ok = false;
        try {
            if (!runFfmpeg(task, "Склеиваю видео и звук…", duration, cmd.toArray(new String[0]))) return false;
            try { requireTracks(target, true, true); } catch (Exception invalid) { return false; }
            ok = true;
            return true;
        } finally {
            if (!ok) target.delete();
        }
    }

    private void ensureSpace(File directory, long needed) {
        long available = new StatFs(directory.getAbsolutePath()).getAvailableBytes();
        if (available < needed) throw new IllegalStateException("Мало свободного места: " + formatBytes(available));
    }

    private void cleanupSessionContaining(File root, File file) {
        try {
            File cursor = file.isDirectory()
                    ? file
                    : file.getParentFile();

            while (
                    cursor != null
                            && cursor.getParentFile() != null
                            && !cursor.getParentFile().equals(root)
            ) {
                cursor = cursor.getParentFile();
            }

            if (
                    cursor != null
                            && cursor.getParentFile() != null
                            && cursor.getParentFile().equals(root)
            ) {
                deleteRecursively(cursor);
            }

        } catch (Throwable ignored) {
        }
    }

    private void deleteRecursively(File file) {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        file.delete();
    }

    private static final String PREF_PENDING_URIS = "pending_media_v1";
    private SharedPreferences prefs() { return getSharedPreferences(PREFS, MODE_PRIVATE); }

    private void trackPendingMedia(Uri uri) throws Exception {
        JSONArray pending = new JSONArray(prefs().getString(PREF_PENDING_URIS, "[]"));
        pending.put(uri.toString());
        if (!prefs().edit().putString(PREF_PENDING_URIS, pending.toString()).commit())
            throw new IllegalStateException("Не удалось сохранить состояние записи");
    }

    private void clearPendingMedia() {
        prefs().edit().remove(PREF_PENDING_URIS).commit();
    }

    private void recoverPendingMedia() {
        try {
            JSONArray pending = new JSONArray(prefs().getString(PREF_PENDING_URIS, "[]"));
            for (int i = 0; i < pending.length(); i++) {
                Uri uri = Uri.parse(pending.getString(i));
                try { getContentResolver().delete(uri, null, null); } catch (RuntimeException ignored) {}
            }
        } catch (Exception ignored) {}
        clearPendingMedia();
    }

    private void recordFailure(Task task) {
        try {
            JSONArray old = new JSONArray(prefs().getString(PREF_HISTORY, "[]"));
            JSONArray fresh = new JSONArray();
            JSONObject row = taskJson(task, "paused");
            row.put("name", "Не удалось скачать");
            row.put("task_id", task.id);
            row.put("time", System.currentTimeMillis());
            row.put("mime", "*/*");
            row.put("status", "failed");
            row.put("uris", new JSONArray());
            fresh.put(row);
            for (int i = 0; i < old.length() && fresh.length() < 100; i++) {
                JSONObject previous = old.optJSONObject(i);
                if (previous != null && !task.id.equals(previous.optString("task_id"))) fresh.put(previous);
            }
            prefs().edit().putString(PREF_HISTORY, fresh.toString()).apply();
        } catch (Exception ignored) {}
    }

    private boolean recordHistory(
            Task task,
            ArrayList<Uri> uris,
            String name,
            String mime,
            long bytes
    ) {
        try {
            SharedPreferences prefs = getSharedPreferences(
                    PREFS,
                    MODE_PRIVATE
            );

            JSONArray old = new JSONArray(
                    prefs.getString(PREF_HISTORY, "[]")
            );
            JSONArray fresh = new JSONArray();

            JSONObject item = new JSONObject();
            long now = System.currentTimeMillis();
            item.put("time", now);
            item.put("bytes", bytes);
            item.put("task_id", task.id);
            item.put("status", "complete");
            item.put("name", name);
            item.put("mime", mime);
            item.put("mode", task.mode);
            item.put("url", task.url);
            item.put("uris", urisToJson(uris));

            fresh.put(item);

            for (
                    int i = 0;
                    i < old.length() && fresh.length() < 100;
                    i++
            ) {
                JSONObject previous = old.optJSONObject(i);
                if (previous != null && !task.id.equals(previous.optString("task_id"))) fresh.put(previous);
            }

            JSONObject stats = new JSONObject(prefs.getString(PREF_STATS, "{}"));
            String month = new SimpleDateFormat("yyyy-MM", Locale.ROOT).format(new Date(now));
            JSONObject total = stats.optJSONObject(month);
            if (total == null) total = new JSONObject();
            total.put("count", total.optLong("count") + 1);
            total.put("bytes", total.optLong("bytes") + bytes);
            stats.put(month, total);
            return prefs.edit().putString(PREF_HISTORY, fresh.toString())
                    .putString(PREF_STATS, stats.toString()).remove(PREF_PENDING_URIS).commit();
        } catch (Exception ignored) {
            return false;
        }
    }

    private static final String PREF_DIAGNOSTICS = "download_diagnostics";
    public static String copyDiagnostics(Context context) {
        String log = context.getSharedPreferences(PREFS, MODE_PRIVATE).getString(PREF_DIAGNOSTICS, "");
        return "Hvati " + BuildConfig.VERSION_NAME + " · Android " + Build.VERSION.SDK_INT
                + " · yt-dlp 2026.12.6 · FFmpegKit 8.1.7\n" + log;
    }

    private synchronized void logStage(String stage, long ms, long bytes) {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        String previous = prefs.getString(PREF_DIAGNOSTICS, "");
        String row = System.currentTimeMillis() + " " + stage + " " + ms + " ms " + bytes + " bytes\n";
        String all = previous + row;
        if (all.length() > 8000) {
            int boundary = all.indexOf('\n', all.length() - 7600);
            if (boundary >= 0) all = all.substring(boundary + 1);
        }
        prefs.edit().putString(PREF_DIAGNOSTICS, all).apply();
    }

    private String friendlyError(String raw) {
        String lower = raw.toLowerCase(Locale.ROOT);
        String code; String message;
        if (lower.contains("sign in to confirm") || lower.contains("login required") || lower.contains("требуется авторизация")) {
            code = "authorization"; message = "Площадка требует вход. Для этой ссылки загрузка без входа недоступна.";
        } else if (lower.contains("javascript") || lower.contains("js runtime") || lower.contains("ejs")) {
            code = "js_runtime"; message = "Не удалось обработать JavaScript площадки.";
        } else if (lower.contains("нет места") || lower.contains("мало свободного места") || lower.contains("no space left") || lower.contains("enospc") || lower.contains("insufficient_space")) {
            code = "no_space"; message = "Недостаточно места для загрузки и обработки файла.";
        } else if (lower.contains("format") || lower.contains("видеопоток") || lower.contains("подходящего качества")) {
            code = "format"; message = "Нет подходящего формата для этого качества.";
        } else if (lower.contains("timed out") || lower.contains("timeout") || lower.contains("connect") || lower.contains("failed to resolve") || lower.contains("network")) {
            code = "network"; message = "Соединение прервалось. Проверь интернет и продолжи загрузку.";
        } else if (lower.contains("404") || lower.contains("removed") || lower.contains("deleted")) {
            code = "removed"; message = "Видео недоступно или удалено.";
        } else if (lower.contains("expired") || lower.contains("410")) {
            code = "expired"; message = "Срок ссылки истёк. Вставь свежую ссылку.";
        } else if (lower.contains("ffmpeg") || lower.contains("проверка медиа")) {
            code = "processing"; message = "Не удалось обработать медиафайл.";
        } else if (lower.contains("mediastore") || lower.contains("медиатек") || lower.contains("запис")) {
            code = "storage"; message = "Не удалось сохранить файл.";
        } else if (lower.contains("unexpected response") || lower.contains("unsupported url")) {
            code = "source"; message = "Площадка не отдала файл или изменила способ его выдачи.";
        } else {
            code = "unknown"; message = "Загрузка прервалась. Можно продолжить из очереди.";
        }
        logStage("error_" + code, 0, 0);
        return message;
    }

    private JSONArray urisToJson(List<Uri> uris) {
        JSONArray arr = new JSONArray();
        for (Uri uri : uris) {
            arr.put(uri.toString());
        }
        return arr;
    }

    private String mimeForName(String name) {
        String lower = name.toLowerCase(Locale.ROOT);

        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".avif")) return "image/avif";
        if (lower.endsWith(".heic") || lower.endsWith(".heif")) {
            return "image/heif";
        }
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".mp4")) return "video/mp4";
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".mov")) return "video/quicktime";
        if (lower.endsWith(".m4a")) return "audio/mp4";
        if (lower.endsWith(".opus") || lower.endsWith(".ogg")) return "audio/ogg";
        if (lower.endsWith(".m4v")) return "video/x-m4v";
        if (lower.endsWith(".mkv")) return "video/x-matroska";

        return "application/octet-stream";
    }

    private String progressDetails(
            long downloaded,
            long total,
            long speed,
            long eta
    ) {
        StringBuilder builder = new StringBuilder();

        if (downloaded > 0) {
            builder.append(formatBytes(downloaded));
        }

        if (total > 0) {
            if (builder.length() > 0) builder.append(" / ");
            builder.append(formatBytes(total));
        }

        if (speed > 0) {
            if (builder.length() > 0) builder.append(" · ");
            builder.append(formatBytes(speed)).append("/с");
        }

        if (eta >= 0) {
            if (builder.length() > 0) builder.append(" · ");
            builder.append("~").append(formatEta(eta));
        }

        return builder.toString();
    }

    private String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " Б";

        double kb = bytes / 1024.0;
        if (kb < 1024) {
            return String.format(
                    Locale.getDefault(),
                    "%.1f КБ",
                    kb
            );
        }

        double mb = kb / 1024.0;
        if (mb < 1024) {
            return String.format(
                    Locale.getDefault(),
                    "%.1f МБ",
                    mb
            );
        }

        return String.format(
                Locale.getDefault(),
                "%.2f ГБ",
                mb / 1024.0
        );
    }

    private String formatEta(long seconds) {
        if (seconds < 60) return seconds + " с";

        long minutes = seconds / 60;
        long rest = seconds % 60;
        return minutes + " мин " + rest + " с";
    }

    private String shorten(String value, int max) {
        if (value == null) return "Ошибка";
        return value.length() <= max
                ? value
                : value.substring(0, max - 1) + "…";
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
