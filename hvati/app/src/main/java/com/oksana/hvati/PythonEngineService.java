package com.oksana.hvati;

import android.app.Service;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.Process;
import android.os.RemoteException;
import android.system.Os;
import com.chaquo.python.PyObject;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;
import java.io.File;
import java.util.Objects;

/** Separate app process: cancel can terminate blocking Python/HTTP IO without killing the UI or queue. */
public final class PythonEngineService extends Service {
    static final int RUN = 1, STOP = 2, RESULT = 3;
    private static volatile String activeDownload;

    private final Messenger inbound = new Messenger(new Handler(Looper.getMainLooper(), message -> {
        Bundle request = message.getData();
        String id = request.getString("id");
        if (message.what == STOP) {
            if (id != null && id.equals(activeDownload)) Process.killProcess(Process.myPid());
            return true;
        }
        if (message.what != RUN || message.replyTo == null) return false;
        Messenger reply = message.replyTo;
        String action = request.getString("action");
        if (!"probe".equals(action)) {
            if (activeDownload != null) {
                respond(reply, null, "Движок занят");
                return true;
            }
            activeDownload = id;
        }
        new Thread(() -> runPython(request, action, id, reply), "hvati-python-" + action).start();
        return true;
    }));

    @Override public IBinder onBind(Intent intent) { return inbound.getBinder(); }

    private void runPython(Bundle request, String action, String id, Messenger reply) {
        String result = null, error = null;
        try {
            synchronized (Python.class) {
                if (!Python.isStarted()) {
                    File cli = new File(getApplicationInfo().nativeLibraryDir, "libhvati-qjs.so");
                    if (cli.isFile() && cli.canExecute()) Os.setenv("HVATI_QJS", cli.getAbsolutePath(), true);
                    Os.setenv("TMPDIR", getCacheDir().getAbsolutePath(), true);
                    Python.start(new AndroidPlatform(getApplicationContext()));
                }
            }
            Python py = Python.getInstance();
            String url = request.getString("url");
            PyObject value;
            if ("probe".equals(action)) {
                value = py.getModule("probe").callAttr("probe", url);
            } else {
                String mode = request.getString("mode"), root = request.getString("root"),
                        progress = request.getString("progress"), cancel = request.getString("cancel");
                value = "images".equals(mode)
                        ? py.getModule("image_downloader").callAttr("download_images", url, root, progress, cancel)
                        : py.getModule("downloader").callAttr("download", url, mode, root, progress, cancel);
            }
            result = value.toJava(String.class);
        } catch (Exception e) {
            error = e.getMessage();
            if (error == null || error.isEmpty()) error = e.getClass().getSimpleName();
            if (error.length() > 6000) error = error.substring(0, 6000);
        } finally {
            if (!"probe".equals(action) && Objects.equals(id, activeDownload)) activeDownload = null;
            respond(reply, result, error);
        }
    }

    private static void respond(Messenger reply, String result, String error) {
        Message response = Message.obtain(null, RESULT);
        Bundle data = new Bundle();
        data.putString("result", result);
        data.putString("error", error);
        response.setData(data);
        try { reply.send(response); } catch (RemoteException ignored) {}
    }
}
