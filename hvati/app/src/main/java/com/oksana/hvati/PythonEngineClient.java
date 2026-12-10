package com.oksana.hvati;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.os.SystemClock;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

final class PythonEngineClient {
    private PythonEngineClient() {}

    static String probe(Context context, String url) throws Exception {
        Bundle data = new Bundle();
        data.putString("url", url);
        return invoke(context, "probe", UUID.randomUUID().toString(), data, () -> false);
    }

    static String invoke(Context context, String action, String id, Bundle data, BooleanSupplier cancelled)
            throws Exception {
        CountDownLatch ended = new CountDownLatch(1);
        AtomicBoolean connected = new AtomicBoolean();
        AtomicReference<Messenger> remote = new AtomicReference<>();
        AtomicReference<String> result = new AtomicReference<>(), error = new AtomicReference<>();
        Messenger reply = new Messenger(new Handler(Looper.getMainLooper(), message -> {
            if (message.what != PythonEngineService.RESULT) return false;
            result.set(message.getData().getString("result"));
            error.set(message.getData().getString("error"));
            ended.countDown();
            return true;
        }));
        data.putString("action", action);
        data.putString("id", id);

        ServiceConnection link = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                if (!connected.compareAndSet(false, true)) return;
                Messenger target = new Messenger(binder);
                if (cancelled.getAsBoolean()) { ended.countDown(); return; }
                Message message = Message.obtain(null, PythonEngineService.RUN);
                message.replyTo = reply;
                message.setData(data);
                try { target.send(message); remote.set(target); }
                catch (RemoteException e) { interrupted(); }
            }
            @Override public void onServiceDisconnected(ComponentName name) { interrupted(); }
            @Override public void onBindingDied(ComponentName name) { interrupted(); }
            @Override public void onNullBinding(ComponentName name) { interrupted(); }
            private void interrupted() {
                error.compareAndSet(null, "Сетевой движок остановлен");
                ended.countDown();
            }
        };
        if (!context.bindService(new Intent(context, PythonEngineService.class), link, Context.BIND_AUTO_CREATE))
            throw new IllegalStateException("Сетевой движок не запустился");
        try {
            long started = SystemClock.elapsedRealtime();
            long cancelAt = -1;
            while (!ended.await(140, TimeUnit.MILLISECONDS)) {
                long now = SystemClock.elapsedRealtime();
                if (cancelled.getAsBoolean()) {
                    Messenger target = remote.get();
                    if (target != null && cancelAt < 0) {
                        cancelAt = now;
                        Message stop = Message.obtain(null, PythonEngineService.STOP);
                        Bundle selection = new Bundle();
                        selection.putString("id", id);
                        stop.setData(selection);
                        try { target.send(stop); } catch (RemoteException ignored) { break; }
                    }
                    if (cancelAt >= 0 && now - cancelAt > 4000 || target == null && now - started > 5000) break;
                }
                if (!connected.get() && now - started > 12000)
                    throw new IllegalStateException("Сетевой движок не ответил");
            }
            if (cancelled.getAsBoolean()) throw new IllegalStateException("CANCELLED_BY_USER");
            if (error.get() != null) throw new IllegalStateException(error.get());
            if (result.get() == null) throw new IllegalStateException("Нет ответа сетевого движка");
            return result.get();
        } finally {
            context.unbindService(link);
        }
    }
}
