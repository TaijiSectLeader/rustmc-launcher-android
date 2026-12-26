package net.kdt.pojavlaunch.mcwtools;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;

import org.json.JSONObject;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * MC Weather 手机版：使用 MediaProjection + MediaRecorder 录制整个屏幕为 H.264 MP4。
 * 录屏在独立前台服务中运行，切换到游戏或其它应用不会中断。
 */
public class McwScreenRecorderService extends Service {
    public static final String ACTION_START = "net.kdt.pojavlaunch.mcwtools.RECORD_START";
    public static final String ACTION_STOP = "net.kdt.pojavlaunch.mcwtools.RECORD_STOP";
    private static final String CHANNEL_ID = "mcw_screen_record";
    private static final int NOTIF_ID = 0x4D43;

    // 静态状态供工具箱桥接查询
    private static volatile boolean sRecording = false;
    private static volatile boolean sStarting = false;
    private static volatile long sStartedAt = 0L;
    private static volatile String sFile = "";
    private static volatile String sError = "";

    private MediaProjection mProjection;
    private MediaRecorder mRecorder;
    private VirtualDisplay mVirtualDisplay;
    private File mOutputFile;
    private boolean mStopping = false;

    public static File recordingsDir(Context ctx) {
        File dir = new File(ctx.getExternalFilesDir(null), "recordings");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static void start(Context ctx, int resultCode, Intent data, int fps, String quality, String resolution) {
        sStarting = true;
        sError = "";
        Intent i = new Intent(ctx, McwScreenRecorderService.class);
        i.setAction(ACTION_START);
        i.putExtra("resultCode", resultCode);
        i.putExtra("data", data);
        i.putExtra("fps", fps);
        i.putExtra("quality", quality == null ? "medium" : quality);
        i.putExtra("resolution", resolution == null ? "original" : resolution);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i); else ctx.startService(i);
    }

    public static void cancelled() {
        sStarting = false;
        sError = "已取消录屏授权";
    }

    private static String uniqueName(Context ctx) {
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        File dir = recordingsDir(ctx);
        File f = new File(dir, "mcweather_" + ts + ".mp4");
        int n = 1;
        while (f.exists()) {
            f = new File(dir, "mcweather_" + ts + "_" + n + ".mp4");
            n++;
        }
        return f.getAbsolutePath();
    }

    public static JSONObject statusJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("recording", sRecording);
            o.put("starting", sStarting);
            o.put("elapsedSec", sRecording ? (System.currentTimeMillis() - sStartedAt) / 1000 : 0);
            o.put("file", sFile == null ? "" : sFile);
            o.put("error", sError == null ? "" : sError);
        } catch (Exception ignored) {}
        return o;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "屏幕录制", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("MC Weather 工具箱录屏时显示的通知");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification() {
        Intent stop = new Intent(this, McwScreenRecorderService.class);
        stop.setAction(ACTION_STOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getService(this, 1, stop, flags);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(this, CHANNEL_ID);
        else b = new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("MC Weather 正在录屏")
                .setContentText("点击停止录屏并保存 MP4")
                .setOngoing(true)
                .setContentIntent(pi)
                .addAction(new Notification.Action.Builder(android.R.drawable.ic_media_pause, "停止录屏", pi).build());
        return b.build();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(intent.getAction())) {
            stopRecordingAndSelf();
            return START_NOT_STICKY;
        }
        if (sRecording || mRecorder != null) {
            return START_NOT_STICKY;
        }
        Notification notif = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIF_ID, notif);
        }
        int resultCode = intent.getIntExtra("resultCode", 0);
        Intent data = intent.getParcelableExtra("data");
        int fps = intent.getIntExtra("fps", 30);
        String quality = intent.getStringExtra("quality");
        String resolution = intent.getStringExtra("resolution");
        try {
            startProjection(resultCode, data, fps, quality, resolution);
        } catch (Throwable e) {
            sError = "录屏启动失败：" + e.getMessage();
            sStarting = false;
            sRecording = false;
            cleanupAfterFail();
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void startProjection(int resultCode, Intent data, int fps, String quality, String resolution) throws Exception {
        if (data == null) throw new IllegalStateException("缺少录屏授权数据");
        MediaProjectionManager mgr = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        mProjection = mgr.getMediaProjection(resultCode, data);
        if (mProjection == null) throw new IllegalStateException("无法创建 MediaProjection");
        mProjection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                // 系统或其他应用中止录屏
                if (!mStopping) stopRecordingAndSelf();
            }
        }, new Handler(Looper.getMainLooper()));

        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        Display display = wm.getDefaultDisplay();
        DisplayMetrics dm = new DisplayMetrics();
        display.getRealMetrics(dm);
        int w = dm.widthPixels, h = dm.heightPixels;
        int maxTarget;
        if ("720p".equals(resolution)) maxTarget = 720;
        else if ("1080p".equals(resolution)) maxTarget = 1080;
        else maxTarget = 1600;
        int longest = Math.max(w, h);
        if (longest > maxTarget) {
            double sc = (double) maxTarget / longest;
            w = (int) (w * sc);
            h = (int) (h * sc);
        }
        // 对齐到 16 的倍数，兼容更多硬件编码器
        w = Math.max(16, (w / 16) * 16);
        h = Math.max(16, (h / 16) * 16);
        int bitrate;
        if ("high".equals(quality)) bitrate = 8_000_000;
        else if ("low".equals(quality)) bitrate = 1_500_000;
        else bitrate = 4_000_000;

        File out = new File(uniqueName(this));
        mOutputFile = out;
        mRecorder = new MediaRecorder();
        mRecorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
        mRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
        mRecorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
        mRecorder.setVideoSize(w, h);
        mRecorder.setVideoFrameRate(fps <= 0 ? 30 : fps);
        mRecorder.setVideoEncodingBitRate(bitrate);
        int rot = display.getRotation();
        int hint = rot == Surface.ROTATION_90 ? 90 : (rot == Surface.ROTATION_180 ? 180 : (rot == Surface.ROTATION_270 ? 270 : 0));
        mRecorder.setOrientationHint(hint);
        mRecorder.setOutputFile(out.getAbsolutePath());
        mRecorder.prepare();
        Surface surface = mRecorder.getSurface();
        DisplayManager dmgr = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        mVirtualDisplay = dmgr.createVirtualDisplay("mcw-screen", w, h, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null);
        mRecorder.start();
        sFile = out.getAbsolutePath();
        sStartedAt = System.currentTimeMillis();
        sRecording = true;
        sStarting = false;
        sError = "";
    }

    private void cleanupAfterFail() {
        mStopping = true;
        try { if (mVirtualDisplay != null) mVirtualDisplay.release(); } catch (Throwable ignored) {}
        try { if (mRecorder != null) mRecorder.release(); } catch (Throwable ignored) {}
        try { if (mProjection != null) mProjection.stop(); } catch (Throwable ignored) {}
        mVirtualDisplay = null; mRecorder = null; mProjection = null;
        mStopping = false;
    }

    private synchronized void stopRecordingAndSelf() {
        if (mStopping) { stopSelf(); return; }
        mStopping = true;
        boolean ok = true;
        File out = mOutputFile;
        if (mRecorder != null) {
            try {
                mRecorder.stop();
            } catch (Throwable e) {
                ok = false; // 录制时间太短或没有帧
            }
            try { mRecorder.reset(); mRecorder.release(); } catch (Throwable ignored) {}
            mRecorder = null;
        }
        try { if (mVirtualDisplay != null) mVirtualDisplay.release(); } catch (Throwable ignored) {}
        mVirtualDisplay = null;
        try { if (mProjection != null) mProjection.stop(); } catch (Throwable ignored) {}
        mProjection = null;
        if (!ok) {
            if (out != null) out.delete();
            sError = "录制时间太短，未生成文件";
            sFile = "";
        } else if (out != null) {
            sFile = out.getAbsolutePath();
        }
        sRecording = false;
        sStarting = false;
        sStartedAt = 0L;
        mStopping = false;
        try {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
            else stopForeground(true);
        } catch (Throwable ignored) {}
        stopSelf();
    }

    @Override
    public void onDestroy() {
        if (sRecording || mRecorder != null) stopRecordingAndSelf();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}