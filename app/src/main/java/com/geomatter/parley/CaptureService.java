package com.geomatter.parley;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;

/**
 * Mirrors what the user sees (passthrough room or a VR app) through MediaProjection and,
 * on request, saves the newest frame as a JPEG. Nothing leaves the device from here:
 * the file is only handed to the claude.ai page when the user attaches it.
 *
 * Adapted from cybernetic-research/claude-vr panel/CaptureService.kt (MIT).
 * Android 14+ requires a foreground service of type mediaProjection, started before
 * getMediaProjection(), and a fresh consent per projection, so one projection is kept
 * for the whole app session and released when the app closes.
 */
public class CaptureService extends Service {

    private static final String TAG = "ClaudeVision";
    private static final String CHANNEL = "capture";
    private static final int MAX_EDGE = 1568; // larger images are downscaled by Claude anyway
    static final String EXTRA_RESULT_CODE = "resultCode";
    static final String EXTRA_RESULT_DATA = "resultData";

    interface Listener {
        void onState(boolean running, String error);
    }

    interface SnapshotCallback {
        void onSnapshot(File jpeg); // null if no frame yet
    }

    static volatile CaptureService instance;
    static Listener listener;

    private HandlerThread thread;
    private Handler handler;
    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private ImageReader reader;
    private Image latest;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        thread = new HandlerThread("capture");
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            goForeground();
        } catch (Exception e) {
            fail("Не удалось запустить захват экрана: " + e);
            return START_NOT_STICKY;
        }
        int code = intent != null ? intent.getIntExtra(EXTRA_RESULT_CODE, 0) : 0;
        Intent data = null;
        if (intent != null) {
            if (Build.VERSION.SDK_INT >= 33) {
                data = intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent.class);
            } else {
                data = intent.getParcelableExtra(EXTRA_RESULT_DATA);
            }
        }
        MediaProjection proj = null;
        if (code == Activity.RESULT_OK && data != null) {
            try {
                proj = getSystemService(MediaProjectionManager.class).getMediaProjection(code, data);
            } catch (Exception e) {
                Log.w(TAG, "getMediaProjection failed", e);
            }
        }
        if (proj == null) {
            fail("Захват экрана не разрешён.");
            return START_NOT_STICKY;
        }
        projection = proj;
        proj.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                release();
            }
        }, handler);
        startVirtualDisplay(proj);
        return START_NOT_STICKY;
    }

    private void startVirtualDisplay(MediaProjection proj) {
        DisplayMetrics dm = new DisplayMetrics();
        Display display = getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        if (display != null) display.getRealMetrics(dm);
        int width = dm.widthPixels > 0 ? dm.widthPixels : 1250;
        int height = dm.heightPixels > 0 ? dm.heightPixels : 1000;
        int dpi = dm.densityDpi > 0 ? dm.densityDpi : 200;

        ImageReader r = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3);
        // Keep draining so the producer never stalls; snapshot() reads whatever is newest.
        r.setOnImageAvailableListener(rd -> {
            Image img = rd.acquireLatestImage();
            if (img == null) return;
            synchronized (CaptureService.this) {
                if (latest != null) latest.close();
                latest = img;
            }
        }, handler);
        reader = r;

        try {
            virtualDisplay = proj.createVirtualDisplay("claude-vision-capture", width, height, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.getSurface(), null, handler);
        } catch (Exception e) {
            Log.w(TAG, "createVirtualDisplay failed", e);
            virtualDisplay = null;
        }
        if (virtualDisplay == null) {
            fail("Захват экрана не запустился.");
            return;
        }
        instance = this;
        notifyState(true, null);
    }

    /** Saves the newest frame to {@code dir} as JPEG; callback runs on the main thread. */
    void snapshot(File dir, SnapshotCallback cb) {
        handler.post(() -> {
            File out = null;
            try {
                Bitmap bmp;
                synchronized (CaptureService.this) {
                    bmp = latest != null ? toBitmap(latest) : null;
                }
                if (bmp != null) {
                    bmp = downscale(bmp);
                    dir.mkdirs();
                    File[] old = dir.listFiles();
                    if (old != null) for (File f : old) f.delete(); // keep only the newest snapshot
                    out = new File(dir, "snapshot-" + System.currentTimeMillis() + ".jpg");
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        bmp.compress(Bitmap.CompressFormat.JPEG, 88, fos);
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "snapshot failed", e);
                out = null;
            }
            final File result = out;
            main.post(() -> cb.onSnapshot(result));
        });
    }

    private static Bitmap toBitmap(Image img) {
        Image.Plane plane = img.getPlanes()[0];
        int pixelStride = plane.getPixelStride();
        int rowPadding = plane.getRowStride() - pixelStride * img.getWidth();
        Bitmap padded = Bitmap.createBitmap(img.getWidth() + rowPadding / pixelStride,
                img.getHeight(), Bitmap.Config.ARGB_8888);
        ByteBuffer buf = plane.getBuffer();
        buf.rewind();
        padded.copyPixelsFromBuffer(buf);
        return rowPadding == 0 ? padded
                : Bitmap.createBitmap(padded, 0, 0, img.getWidth(), img.getHeight());
    }

    private static Bitmap downscale(Bitmap src) {
        int longEdge = Math.max(src.getWidth(), src.getHeight());
        if (longEdge <= MAX_EDGE) return src;
        float scale = (float) MAX_EDGE / longEdge;
        return Bitmap.createScaledBitmap(src, (int) (src.getWidth() * scale),
                (int) (src.getHeight() * scale), true);
    }

    void stopCapture() {
        handler.post(() -> {
            if (projection != null) projection.stop(); // triggers onStop -> release()
            else release();
        });
    }

    private void release() {
        instance = null;
        if (virtualDisplay != null) virtualDisplay.release();
        virtualDisplay = null;
        synchronized (this) {
            if (latest != null) latest.close();
            latest = null;
        }
        if (reader != null) reader.close();
        reader = null;
        projection = null;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        notifyState(false, null);
    }

    private void fail(String msg) {
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        notifyState(false, msg);
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        stopCapture();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        instance = null;
        thread.quitSafely();
        super.onDestroy();
    }

    private void goForeground() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Снимки экрана",
                NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("Claude Vision")
                .setContentText("Снимок делается только по кнопке «Снимок»")
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(1, n);
        }
    }

    private void notifyState(boolean running, String error) {
        main.post(() -> {
            Listener l = listener;
            if (l != null) l.onState(running, error);
        });
    }
}
