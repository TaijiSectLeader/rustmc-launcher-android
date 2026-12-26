package net.kdt.pojavlaunch.mcwtools;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import net.kdt.pojavlaunch.Tools;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * MC Weather 手机版工具箱：Android WebView 原生桥。
 * 负责录屏、本地/在线音乐、地图导入导出、JVM/画质优化、整合包安装、启动日志诊断与网络请求。
 */
public class McwBridge {
    public static volatile String lastPickedUri = "";
    private final Context ctx;
    private final Activity activity;
    private final WebView webView;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private static MediaPlayer sPlayer;
    private static String sPlayingPath = "";
    private static final Object PLAYER_LOCK = new Object();

    public McwBridge(Context ctx, Activity activity, WebView webView) {
        this.ctx = ctx.getApplicationContext();
        this.activity = activity;
        this.webView = webView;
    }

    /* ---------------- JS bridge entry ---------------- */
    @JavascriptInterface
    public void post(final String id, final String method, final String paramsJson) {
        pool.execute(() -> {
            try {
                JSONObject params;
                try {
                    params = paramsJson == null || paramsJson.isEmpty() ? new JSONObject() : new JSONObject(paramsJson);
                } catch (Exception e) {
                    params = new JSONObject();
                }
                Object result = dispatch(method, params);
                resolve(id, result);
            } catch (Throwable t) {
                reject(id, t.getMessage() == null ? t.toString() : t.getMessage());
            }
        });
    }

    private Object dispatch(String method, JSONObject p) throws Exception {
        switch (method) {
            case "info": return info();
            case "settings.get": return settingsGet();
            case "settings.set": settingsSet(p); return ok();
            case "ui.close": activity.runOnUiThread(() -> activity.finish()); return ok();
            case "files.lastPickedUri": {
                JSONObject o = new JSONObject();
                o.put("uri", lastPickedUri == null ? "" : lastPickedUri);
                return o;
            }
            case "record.start": return recordStart(p);
            case "record.stop": return recordStop();
            case "record.status": return McwScreenRecorderService.statusJson();
            case "record.list": return recordList();
            case "record.delete": return recordDelete(p);
            case "record.share": {
                JSONObject o = new JSONObject();
                o.put("unsupported", true);
                return o;
            }
            case "music.list": return musicList();
            case "music.lyrics": return musicLyrics(p);
            case "music.play": return musicPlay(p);
            case "music.pause": musicPause(); return ok();
            case "music.resume": musicResume(); return ok();
            case "music.stop": musicStop(); return ok();
            case "music.status": return musicStatus();
            case "music.download": return musicDownload(p);
            case "maps.list": return mapsList();
            case "maps.delete": return mapsDelete(p);
            case "maps.rename": return mapsRename(p);
            case "maps.importUri": return mapsImportUri(p);
            case "maps.importBase64": return mapsImportBase64(p);
            case "maps.export": return mapsExport(p);
            case "maps.share": {
                JSONObject o = new JSONObject();
                o.put("unsupported", true);
                return o;
            }
            case "opt.get": return optGet();
            case "opt.save": optSave(p); return ok();
            case "opt.applyGameOptions": return optApplyGameOptions();
            case "mods.install": return modsInstall(p);
            case "modpack.installUrl": return modpackInstallUrl(p);
            case "modpack.installBase64": return modpackInstallBase64(p);
            case "ai.diagnose": return aiDiagnose();
            case "http.request": return httpRequest(p);
            default: throw new Exception("未知的原生方法：" + method);
        }
    }

    private void resolve(String id, Object result) {
        try {
            JSONArray arr = new JSONArray();
            arr.put(id);
            arr.put(result == null ? JSONObject.NULL : result.toString());
            arr.put(JSONObject.NULL);
            evalJs("window.__mcwResolve.apply(null," + arr.toString() + ");");
        } catch (Throwable ignored) {}
    }

    private void resolveRaw(String id, String json) {
        try {
            JSONArray arr = new JSONArray();
            arr.put(id);
            arr.put(json == null ? "{}" : json);
            arr.put(JSONObject.NULL);
            evalJs("window.__mcwResolve.apply(null," + arr.toString() + ");");
        } catch (Throwable ignored) {}
    }

    private void reject(String id, String msg) {
        try {
            JSONArray arr = new JSONArray();
            arr.put(id);
            arr.put(JSONObject.NULL);
            arr.put(msg == null ? "unknown error" : msg);
            evalJs("window.__mcwResolve.apply(null," + arr.toString() + ");");
        } catch (Throwable ignored) {}
    }

    private void evalJs(final String js) {
        activity.runOnUiThread(() -> {
            try { webView.evaluateJavascript(js, null); } catch (Throwable ignored) {}
        });
    }

    private JSONObject ok() throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        return o;
    }

    /* ---------------- paths ---------------- */
    private void ensureTools() {
        if (Tools.DIR_GAME_NEW == null || Tools.DIR_GAME_HOME == null) {
            try { Tools.initStorageConstants(ctx); } catch (Throwable ignored) {}
        }
    }

    private File gameDir() {
        ensureTools();
        if (Tools.DIR_GAME_NEW != null) return new File(Tools.DIR_GAME_NEW);
        File f = ctx.getExternalFilesDir(null);
        return f == null ? new File(ctx.getFilesDir(), ".minecraft") : new File(f, ".minecraft");
    }

    private File savesDir() {
        File f = new File(gameDir(), "saves");
        if (!f.exists()) f.mkdirs();
        return f;
    }

    private File recordingsDir() {
        return McwScreenRecorderService.recordingsDir(ctx);
    }

    private File appMusicDir() {
        File f = new File(ctx.getExternalFilesDir(null), "Music");
        if (!f.exists()) f.mkdirs();
        return f;
    }

    private File exportsDir() {
        File f = new File(ctx.getExternalFilesDir("exports"), "MCWWeather");
        if (!f.exists()) f.mkdirs();
        return f;
    }

    /* ---------------- info / settings ---------------- */
    private JSONObject info() throws Exception {
        JSONObject o = new JSONObject();
        o.put("platform", "android");
        String ver = "0.16.0";
        try {
            ver = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Exception ignored) {}
        o.put("appVersion", ver);
        File gd = gameDir();
        o.put("gameDir", gd.getAbsolutePath());
        JSONArray saves = new JSONArray();
        saves.put(savesDir().getAbsolutePath());
        o.put("savesDirs", saves);
        JSONArray musicDirs = new JSONArray();
        musicDirs.put(appMusicDir().getAbsolutePath());
        musicDirs.put(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC).getAbsolutePath());
        o.put("musicDirs", musicDirs);
        o.put("recordingsDir", recordingsDir().getAbsolutePath());
        o.put("exportsDir", exportsDir().getAbsolutePath());
        o.put("logFile", new File(gd, "logs/latest.log").getAbsolutePath());
        o.put("cores", Runtime.getRuntime().availableProcessors());
        try {
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            ActivityManager am = (ActivityManager) activity.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) am.getMemoryInfo(mi);
            o.put("ramMb", mi.totalMem / 1024 / 1024);
        } catch (Throwable ignored) {}
        JSONArray versions = new JSONArray();
        String loaderHint = "vanilla";
        File vdir = new File(gd, "versions");
        File[] vfiles = vdir.listFiles();
        if (vfiles != null) {
            List<File> list = new ArrayList<>();
            for (File f : vfiles) if (f.isDirectory()) list.add(f);
            Collections.sort(list, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            for (File f : list) {
                if (versions.length() >= 8) break;
                versions.put(f.getName());
            }
            for (File f : list) {
                String n = f.getName().toLowerCase(Locale.ROOT);
                if (n.contains("neoforge")) { loaderHint = "neoforge"; break; }
                if (n.contains("fabric")) { loaderHint = "fabric"; break; }
                if (n.contains("forge")) { loaderHint = "forge"; break; }
                if (n.contains("quilt")) { loaderHint = "quilt"; break; }
            }
        }
        o.put("versions", versions);
        o.put("loaderHint", loaderHint);
        return o;
    }

    private SharedPreferences sp() {
        return ctx.getSharedPreferences(McwOptimization.PREFS, Context.MODE_PRIVATE);
    }

    private Object settingsGet() {
        String raw = sp().getString("settings_json", "{}");
        try {
            return new JSONObject(raw);
        } catch (Exception e) {
            resolveRawLaterJustReturn();
            return new JSONObject();
        }
    }

    private void resolveRawLaterJustReturn() {}

    private void settingsSet(JSONObject p) {
        JSONObject v = p.optJSONObject("value");
        sp().edit().putString("settings_json", v == null ? "{}" : v.toString()).apply();
    }

    /* ---------------- recording ---------------- */
    private JSONObject recordStart(JSONObject p) throws Exception {
        int fps = p.optInt("fps", 30);
        String quality = p.optString("quality", "medium");
        String resolution = p.optString("resolution", "original");
        if (activity instanceof McwToolsActivity) {
            ((McwToolsActivity) activity).requestScreenCapture(fps, quality, resolution);
            return ok();
        }
        throw new Exception("当前界面不支持录屏授权");
    }

    private JSONObject recordStop() throws Exception {
        Intent i = new Intent(ctx, McwScreenRecorderService.class);
        i.setAction(McwScreenRecorderService.ACTION_STOP);
        ctx.startService(i);
        // 等待服务写完 MP4
        for (int n = 0; n < 30; n++) {
            JSONObject st = McwScreenRecorderService.statusJson();
            if (!st.optBoolean("recording", false) && !st.optBoolean("starting", false)) break;
            Thread.sleep(100);
        }
        return ok();
    }

    private JSONArray recordList() {
        JSONArray arr = new JSONArray();
        File[] files = recordingsDir().listFiles((d, name) -> name.toLowerCase(Locale.ROOT).endsWith(".mp4"));
        if (files == null) return arr;
        List<File> list = new ArrayList<>();
        Collections.addAll(list, files);
        Collections.sort(list, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (File f : list) {
            try {
                JSONObject o = new JSONObject();
                o.put("name", f.getName());
                o.put("path", f.getAbsolutePath());
                o.put("size", f.length());
                o.put("mtime", f.lastModified());
                arr.put(o);
            } catch (Exception ignored) {}
        }
        return arr;
    }

    private JSONObject recordDelete(JSONObject p) throws Exception {
        String path = p.optString("path", "");
        if (path.isEmpty()) throw new Exception("缺少文件路径");
        File f = new File(path);
        String dir = recordingsDir().getCanonicalPath();
        if (!f.getCanonicalPath().startsWith(dir + File.separator)) throw new Exception("不允许删除录屏目录以外的文件");
        if (f.exists() && !f.delete()) throw new Exception("删除失败");
        return ok();
    }

    /* ---------------- music ---------------- */
    private JSONObject scanSongs() throws Exception {
        JSONArray songs = new JSONArray();
        Set<String> seen = new HashSet<>();
        // 1) 系统媒体库（系统“音乐”文件夹 + 下载目录中的音频）
        try {
            String[] proj = {MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.TITLE,
                    MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.DURATION, MediaStore.Audio.Media.DATA};
            Cursor c = ctx.getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, proj,
                    MediaStore.Audio.Media.IS_MUSIC + "!=0", null, MediaStore.Audio.Media.DATE_ADDED + " DESC");
            if (c != null) {
                int count = 0;
                while (c.moveToNext() && count < 600) {
                    long id = c.getLong(0);
                    String name = c.getString(1);
                    if (name == null || name.isEmpty()) continue;
                    String ext = ext(name);
                    if (!isAudioExt(ext)) continue;
                    String title = c.getString(2);
                    String artist = c.getString(3);
                    long dur = c.getLong(4);
                    String data = c.getString(5);
                    String uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id).toString();
                    if (!seen.add(uri)) continue;
                    JSONObject o = new JSONObject();
                    o.put("name", name);
                    o.put("title", title == null || title.isEmpty() ? stripExt(name) : title);
                    o.put("artist", artist == null || "<unknown>".equals(artist) ? "" : artist);
                    o.put("path", uri);
                    o.put("dataPath", data == null ? "" : data);
                    o.put("size", 0);
                    o.put("durationMs", dur);
                    o.put("hasLyrics", data != null && lyricFileFor(new File(data)) != null);
                    songs.put(o);
                    count++;
                }
                c.close();
            }
        } catch (Throwable ignored) {}

        // 2) 工具箱自带的音乐文件夹（下载的歌曲放这里）
        File[] direct = appMusicDir().listFiles();
        if (direct != null) {
            List<File> list = new ArrayList<>();
            for (File f : direct) if (f.isFile() && isAudioExt(ext(f.getName()))) list.add(f);
            Collections.sort(list, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            for (File f : list) {
                String path = f.getAbsolutePath();
                if (!seen.add(path)) continue;
                JSONObject o = new JSONObject();
                o.put("name", f.getName());
                o.put("title", stripExt(f.getName()));
                o.put("artist", "");
                o.put("path", path);
                o.put("dataPath", path);
                o.put("size", f.length());
                o.put("durationMs", 0);
                o.put("hasLyrics", lyricFileFor(f) != null);
                songs.put(o);
            }
        }
        JSONObject out = new JSONObject();
        out.put("songs", songs);
        return out;
    }

    private JSONObject musicList() throws Exception {
        return scanSongs();
    }

    private static String ext(String name) {
        int i = name.lastIndexOf('.');
        return i < 0 ? "" : name.substring(i + 1).toLowerCase(Locale.ROOT);
    }

    private static String stripExt(String name) {
        int i = name.lastIndexOf('.');
        return i <= 0 ? name : name.substring(0, i);
    }

    private static boolean isAudioExt(String e) {
        return e.equals("mp3") || e.equals("flac") || e.equals("wav") || e.equals("ogg") || e.equals("m4a") || e.equals("aac") || e.equals("opus");
    }

    private File lyricFileFor(File audio) {
        if (audio == null) return null;
        String base = stripExt(audio.getName());
        File dir = audio.getParentFile();
        if (dir == null) return null;
        String[] candidates = {base + ".lrc", base + ".LRC", base + ".Lrc"};
        for (String n : candidates) {
            File f = new File(dir, n);
            if (f.exists()) return f;
        }
        return null;
    }

    private JSONObject musicLyrics(JSONObject p) throws Exception {
        JSONObject o = new JSONObject();
        String dataPath = p.optString("dataPath", "");
        String path = dataPath.isEmpty() ? p.optString("path", "") : dataPath;
        File audio = path.startsWith("content://") ? null : new File(path);
        File lrc = audio == null ? null : lyricFileFor(audio);
        if (lrc == null && !dataPath.isEmpty()) lrc = lyricFileFor(new File(dataPath));
        if (lrc != null && lrc.isFile()) o.put("lrc", readTextSmart(lrc));
        else o.put("lrc", "");
        return o;
    }

    private static String readTextSmart(File f) throws IOException {
        byte[] data = readAllBytes(f);
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data)).toString();
        } catch (Exception e) {
            try {
                return new String(data, Charset.forName("GB18030"));
            } catch (Throwable t) {
                return new String(data, StandardCharsets.UTF_8);
            }
        }
    }

    private JSONObject musicPlay(JSONObject p) throws Exception {
        String path = p.optString("path", "");
        if (path.isEmpty()) throw new Exception("缺少歌曲路径");
        JSONObject out = new JSONObject();
        synchronized (PLAYER_LOCK) {
            stopPlayerLocked();
            MediaPlayer mp = new MediaPlayer();
            if (path.startsWith("content://")) mp.setDataSource(ctx, Uri.parse(path));
            else mp.setDataSource(path);
            mp.prepare();
            mp.start();
            sPlayer = mp;
            sPlayingPath = path;
            out.put("ok", true);
            out.put("durationMs", mp.getDuration());
        }
        return out;
    }

    private void stopPlayerLocked() {
        if (sPlayer != null) {
            try { sPlayer.stop(); } catch (Throwable ignored) {}
            try { sPlayer.reset(); sPlayer.release(); } catch (Throwable ignored) {}
            sPlayer = null;
        }
        sPlayingPath = "";
    }

    private void musicPause() {
        synchronized (PLAYER_LOCK) {
            if (sPlayer != null && sPlayer.isPlaying()) {
                try { sPlayer.pause(); } catch (Throwable ignored) {}
            }
        }
    }

    private void musicResume() {
        synchronized (PLAYER_LOCK) {
            if (sPlayer != null) {
                try { sPlayer.start(); } catch (Throwable ignored) {}
            }
        }
    }

    private void musicStop() {
        synchronized (PLAYER_LOCK) { stopPlayerLocked(); }
    }

    private JSONObject musicStatus() {
        JSONObject o = new JSONObject();
        synchronized (PLAYER_LOCK) {
            try {
                boolean playing = false, exists = sPlayer != null;
                int pos = 0, dur = 0;
                if (sPlayer != null) {
                    try { playing = sPlayer.isPlaying(); } catch (Throwable ignored) {}
                    try { pos = sPlayer.getCurrentPosition(); } catch (Throwable ignored) {}
                    try { dur = sPlayer.getDuration(); if (dur < 0) dur = 0; } catch (Throwable ignored) {}
                }
                o.put("playing", playing);
                o.put("positionMs", pos);
                o.put("durationMs", dur);
                o.put("path", sPlayingPath == null ? "" : sPlayingPath);
                o.put("exists", exists);
            } catch (Exception ignored) {}
        }
        return o;
    }

    private JSONObject musicDownload(JSONObject p) throws Exception {
        String url = p.optString("url", "");
        String name = sanitizeFileName(p.optString("name", "song.mp3"));
        if (!isAudioExt(ext(name))) name = name + ".mp3";
        File out = new File(appMusicDir(), name);
        downloadToFile(url, out);
        JSONObject o = new JSONObject();
        o.put("path", out.getAbsolutePath());
        o.put("size", out.length());
        return o;
    }

    /* ---------------- maps ---------------- */
    private JSONObject mapsList() throws Exception {
        JSONObject out = new JSONObject();
        JSONArray arr = new JSONArray();
        File dir = savesDir();
        File[] files = dir.listFiles();
        if (files != null) {
            List<File> list = new ArrayList<>();
            for (File f : files) if (f.isDirectory() && !f.getName().startsWith(".")) list.add(f);
            Collections.sort(list, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            for (File f : list) {
                JSONObject o = new JSONObject();
                o.put("name", f.getName());
                o.put("path", f.getAbsolutePath());
                o.put("size", dirSize(f));
                o.put("mtime", f.lastModified());
                o.put("source", "saves");
                arr.put(o);
            }
        }
        out.put("maps", arr);
        return out;
    }

    private long dirSize(File f) {
        if (f.isFile()) return f.length();
        long total = 0;
        File[] children = f.listFiles();
        if (children != null) for (File c : children) total += dirSize(c);
        return total;
    }

    private File resolveMap(String name) throws Exception {
        if (name == null || name.isEmpty() || name.contains("/") || name.contains("\\") || name.equals(".") || name.equals(".."))
            throw new Exception("非法的地图名称");
        File dir = savesDir().getCanonicalFile();
        File target = new File(dir, name).getCanonicalFile();
        if (!target.getPath().startsWith(dir.getPath() + File.separator)) throw new Exception("非法的地图路径");
        return target;
    }

    private boolean deleteRecursive(File f) {
        if (f.isDirectory()) {
            File[] cs = f.listFiles();
            if (cs != null) for (File c : cs) deleteRecursive(c);
        }
        return f.delete();
    }

    private JSONObject mapsDelete(JSONObject p) throws Exception {
        File target = resolveMap(p.optString("name", ""));
        if (!target.exists()) throw new Exception("地图不存在");
        if (!deleteRecursive(target)) throw new Exception("删除失败，请检查存储空间或文件占用");
        return ok();
    }

    private JSONObject mapsRename(JSONObject p) throws Exception {
        String name = p.optString("name", "");
        String newName = p.optString("newName", "").trim();
        if (newName.isEmpty()) throw new Exception("新名称不能为空");
        if (newName.matches(".*[\\\\/:*?\"<>|].*")) throw new Exception("名称不能包含 \\ / : * ? \" < > |");
        File src = resolveMap(name);
        File dst = resolveMap(newName);
        if (!src.exists()) throw new Exception("地图不存在");
        if (dst.exists()) throw new Exception("同名地图已存在");
        if (!src.renameTo(dst)) throw new Exception("重命名失败");
        return ok();
    }

    private JSONObject mapsImportUri(JSONObject p) throws Exception {
        String uriStr = p.optString("uri", "");
        String name = sanitizeFileName(p.optString("name", "导入地图"));
        if (uriStr.isEmpty()) throw new Exception("未获取到选择的 zip 文件");
        File tmp = new File(ctx.getCacheDir(), "map_import_" + System.currentTimeMillis() + ".zip");
        try (InputStream in = ctx.getContentResolver().openInputStream(Uri.parse(uriStr));
             OutputStream out = new FileOutputStream(tmp)) {
            if (in == null) throw new Exception("无法读取文件");
            copyStream(in, out);
        }
        try {
            return importZipMaps(tmp, name);
        } finally {
            tmp.delete();
        }
    }

    private JSONObject mapsImportBase64(JSONObject p) throws Exception {
        String name = sanitizeFileName(p.optString("name", "导入地图"));
        String b64 = p.optString("data", "");
        if (b64.isEmpty()) throw new Exception("空文件");
        byte[] data = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
        File tmp = new File(ctx.getCacheDir(), "map_import_" + System.currentTimeMillis() + ".zip");
        try (OutputStream out = new FileOutputStream(tmp)) { out.write(data); }
        try {
            return importZipMaps(tmp, name);
        } finally {
            tmp.delete();
        }
    }

    /** 导入地图 zip：优先按 zip 内单一顶层文件夹命名，若 zip 根目录直接就是地图则用传入名称。 */
    private JSONObject importZipMaps(File zipFile, String fallbackName) throws Exception {
        File saves = savesDir().getCanonicalFile();
        String targetName = fallbackName;
        boolean stripRoot = false;
        try (ZipFile zf = new ZipFile(zipFile)) {
            List<String> names = new ArrayList<>();
            java.util.Enumeration<? extends ZipEntry> en = zf.entries();
            String common = null;
            boolean rootHasFile = false, hasLevel = false, allSameTop = true;
            Set<String> topDirs = new HashSet<>();
            boolean zipHasAnyLevel = false;
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String n = e.getName().replace('\\', '/');
                if (n.startsWith("__MACOSX/") || n.isEmpty()) continue;
                names.add(n);
                if (n.equals("level.dat") || n.endsWith("/level.dat")) zipHasAnyLevel = true;
                if (n.length() > 1 && n.charAt(n.length() - 1) == '/' && n.indexOf('/') == n.length() - 1) continue;
                if (!n.contains("/")) { if (!e.isDirectory()) { rootHasFile = true; allSameTop = false; } continue; }
                String top = n.substring(0, n.indexOf('/'));
                if (top.isEmpty()) continue;
                if (n.endsWith("/level.dat") && n.indexOf('/') == n.lastIndexOf('/')) hasLevel = true;
                topDirs.add(top);
                if (common == null) common = top;
                else if (!common.equals(top)) { allSameTop = false; }
            }
            if (names.isEmpty()) throw new Exception("zip 为空");
            if (!rootHasFile && topDirs.size() > 1 && zipHasAnyLevel) {
                // 多个顶层文件夹且包含 level.dat：当作多地图压缩包逐个导入
                return importMultiMapZip(zf, names, saves);
            }
            if (allSameTop && common != null && !rootHasFile) {
                boolean hasRootLevel = names.contains(common + "/level.dat");
                if (hasRootLevel) {
                    targetName = sanitizeFileName(common);
                    stripRoot = true;
                }
            }
        }
        File target = new File(saves, targetName).getCanonicalFile();
        if (!target.getPath().startsWith(saves.getPath() + File.separator)) throw new Exception("非法的地图名称");
        backupIfExists(target);
        extractZipToDir(zipFile, target, stripRoot ? 1 : 0);
        JSONObject o = new JSONObject();
        o.put("imported", targetName);
        o.put("path", target.getAbsolutePath());
        return o;
    }

    private JSONObject importMultiMapZip(ZipFile zf, List<String> names, File saves) throws Exception {
        Set<String> topDirs = new HashSet<>();
        for (String n : names) {
            String[] parts = n.split("/");
            if (parts.length >= 2 && !parts[0].isEmpty() && !parts[0].startsWith("__MACOSX")) topDirs.add(parts[0]);
        }
        int imported = 0;
        for (String top : topDirs) {
            boolean hasLevel = names.contains(top + "/level.dat");
            if (!hasLevel) continue;
            File target = new File(saves, sanitizeFileName(top)).getCanonicalFile();
            if (!target.getPath().startsWith(saves.getPath() + File.separator)) continue;
            backupIfExists(target);
            extractZipToDir(zf, target, 1, top);
            imported++;
        }
        if (imported == 0) throw new Exception("zip 中没有找到地图（缺少 level.dat）");
        JSONObject o = new JSONObject();
        o.put("imported", "共 " + imported + " 个地图");
        return o;
    }

    private void backupIfExists(File target) {
        if (!target.exists()) return;
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        File bak = new File(target.getParentFile(), target.getName() + ".bak_" + ts);
        // 直接重命名旧地图作为备份，避免覆盖用户存档
        target.renameTo(bak);
    }

    private void extractZipToDir(File zipFile, File dest, int stripParts) throws IOException {
        try (ZipFile zf = new ZipFile(zipFile)) {
            extractZipToDir(zf, dest, stripParts, null);
        }
    }

    private void extractZipToDir(ZipFile zf, File dest, int stripParts, String onlyTop) throws IOException {
        dest.mkdirs();
        String destPath = dest.getCanonicalPath();
        java.util.Enumeration<? extends ZipEntry> en = zf.entries();
        while (en.hasMoreElements()) {
            ZipEntry e = en.nextElement();
            String n = e.getName().replace('\\', '/');
            if (n.startsWith("__MACOSX/") || n.isEmpty()) continue;
            String[] parts = n.split("/");
            if (onlyTop != null) {
                if (!parts[0].equals(onlyTop)) continue;
                if (parts.length <= 1) continue;
                n = n.substring(onlyTop.length() + 1);
            } else if (stripParts > 0) {
                int idx = -1;
                for (int i = 0; i < stripParts; i++) idx = n.indexOf('/', idx + 1);
                if (idx < 0 || idx >= n.length() - 1) continue;
                n = n.substring(idx + 1);
            }
            if (n.isEmpty() || n.contains("..")) continue;
            File out = new File(dest, n);
            String cp = out.getCanonicalPath();
            if (!cp.startsWith(destPath + File.separator) && !cp.equals(destPath)) continue;
            if (e.isDirectory()) { out.mkdirs(); continue; }
            File parent = out.getParentFile();
            if (parent != null) parent.mkdirs();
            try (InputStream in = zf.getInputStream(e); OutputStream os = new FileOutputStream(out)) {
                copyStream(in, os);
            }
        }
    }

    private JSONObject mapsExport(JSONObject p) throws Exception {
        String name = p.optString("name", "");
        File src = resolveMap(name);
        if (!src.isDirectory()) throw new Exception("地图不存在");
        String fileName = sanitizeFileName(name) + ".zip";
        File tmp = new File(ctx.getCacheDir(), "map_export_" + System.currentTimeMillis() + ".zip");
        zipDirectory(src, tmp);
        String savedPath = null;
        try {
            savedPath = saveToPublicDownloads(tmp, fileName, "application/zip");
        } catch (Throwable ignored) {}
        // 同时在工具箱导出目录保留一份，保证一定有文件
        File local = new File(exportsDir(), fileName);
        copyFile(tmp, local);
        tmp.delete();
        JSONObject o = new JSONObject();
        o.put("path", savedPath != null ? savedPath : local.getAbsolutePath());
        o.put("localPath", local.getAbsolutePath());
        o.put("size", local.length());
        return o;
    }

    private String saveToPublicDownloads(File src, String displayName, String mime) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, displayName);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/MCWWeather");
            Uri uri = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new Exception("无法创建下载文件");
            try (OutputStream os = ctx.getContentResolver().openOutputStream(uri);
                 InputStream in = new FileInputStream(src)) {
                if (os == null) throw new Exception("无法写入下载目录");
                copyStream(in, os);
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            ctx.getContentResolver().update(uri, done, null, null);
            return "下载/MCWWeather/" + displayName;
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "MCWWeather");
            dir.mkdirs();
            File out = new File(dir, displayName);
            copyFile(src, out);
            return out.getAbsolutePath();
        }
    }

    private void zipDirectory(File dir, File zipOut) throws IOException {
        String base = dir.getName();
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zipOut), StandardCharsets.UTF_8)) {
            zipRecursive(zos, dir, base);
        }
    }

    private void zipRecursive(ZipOutputStream zos, File f, String entryPath) throws IOException {
        if (f.isDirectory()) {
            File[] cs = f.listFiles();
            if (cs == null) return;
            if (cs.length == 0) {
                zos.putNextEntry(new ZipEntry(entryPath + "/"));
                zos.closeEntry();
            }
            for (File c : cs) zipRecursive(zos, c, entryPath + "/" + c.getName());
        } else {
            zos.putNextEntry(new ZipEntry(entryPath));
            try (InputStream in = new FileInputStream(f)) { copyStream(in, zos); }
            zos.closeEntry();
        }
    }

    /* ---------------- optimization ---------------- */
    private JSONObject optGet() throws Exception {
        SharedPreferences p = sp();
        JSONObject o = new JSONObject();
        o.put("lowMemory", p.getBoolean(McwOptimization.KEY_LOW_MEMORY, false));
        o.put("threadTuning", p.getBoolean(McwOptimization.KEY_THREAD_TUNING, false));
        o.put("gcTuning", p.getBoolean(McwOptimization.KEY_GC_TUNING, false));
        o.put("cores", Runtime.getRuntime().availableProcessors());
        try {
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            ActivityManager am = (ActivityManager) activity.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) am.getMemoryInfo(mi);
            o.put("ramMb", mi.totalMem / 1024 / 1024);
        } catch (Throwable ignored) {}
        return o;
    }

    private void optSave(JSONObject p) {
        sp().edit()
                .putBoolean(McwOptimization.KEY_LOW_MEMORY, p.optBoolean("lowMemory", false))
                .putBoolean(McwOptimization.KEY_THREAD_TUNING, p.optBoolean("threadTuning", false))
                .putBoolean(McwOptimization.KEY_GC_TUNING, p.optBoolean("gcTuning", false))
                .apply();
    }

    private JSONObject optApplyGameOptions() throws Exception {
        File options = new File(gameDir(), "options.txt");
        Map<String, String> map = new HashMap<>();
        List<String> order = new ArrayList<>();
        if (options.isFile()) {
            File backup = new File(options.getParentFile(), "options.txt.mcw.bak");
            copyFile(options, backup);
            String text = readTextSmart(options);
            for (String line : text.split("\\r?\\n")) {
                int idx = line.indexOf(':');
                if (idx <= 0) continue;
                String k = line.substring(0, idx);
                map.put(k, line.substring(idx + 1));
                if (!order.contains(k)) order.add(k);
            }
        }
        Map<String, String> set = new HashMap<>();
        set.put("renderDistance", "8");
        set.put("simulationDistance", "8");
        set.put("graphicsMode", "0");
        set.put("particles", "2");
        set.put("entityDistanceScaling", "0.75");
        set.put("maxFps", "60");
        set.put("clouds", "true");
        set.put("renderClouds", "true");
        set.put("biomeBlendRadius", "2");
        set.put("mipmapLevels", "2");
        set.put("ao", "true");
        set.put("enableVsync", "false");
        for (Map.Entry<String, String> e : set.entrySet()) {
            if (!map.containsKey(e.getKey())) order.add(e.getKey());
            map.put(e.getKey(), e.getValue());
        }
        StringBuilder sb = new StringBuilder();
        for (String k : order) sb.append(k).append(':').append(map.get(k)).append('\n');
        try (OutputStream os = new FileOutputStream(options)) {
            os.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        }
        JSONObject o = ok();
        o.put("path", options.getAbsolutePath());
        o.put("backup", new File(options.getParentFile(), "options.txt.mcw.bak").getAbsolutePath());
        return o;
    }

    /* ---------------- mods / modpack ---------------- */
    private JSONObject modsInstall(JSONObject p) throws Exception {
        String url = p.optString("url", "");
        String fileName = sanitizeFileName(p.optString("fileName", "mod.jar"));
        String target = p.optString("target", "mods");
        if (!target.equals("mods") && !target.equals("resourcepacks") && !target.equals("shaderpacks")) target = "mods";
        File dir = new File(gameDir(), target);
        if (!dir.exists()) dir.mkdirs();
        File out = new File(dir, fileName);
        downloadToFile(url, out);
        JSONObject o = ok();
        o.put("path", out.getAbsolutePath());
        o.put("size", out.length());
        return o;
    }

    private JSONObject modpackInstallUrl(JSONObject p) throws Exception {
        String url = p.optString("url", "");
        if (url.isEmpty()) throw new Exception("缺少整合包网址");
        String name = "modpack.zip";
        try {
            String path = Uri.parse(url).getLastPathSegment();
            if (path != null && !path.isEmpty()) name = sanitizeFileName(path);
        } catch (Throwable ignored) {}
        File tmp = new File(ctx.getCacheDir(), "modpack_dl_" + System.currentTimeMillis() + "_" + name);
        downloadToFile(url, tmp);
        try {
            return installPackFile(tmp, name);
        } finally {
            tmp.delete();
        }
    }

    private JSONObject modpackInstallBase64(JSONObject p) throws Exception {
        String name = sanitizeFileName(p.optString("name", "modpack.zip"));
        String b64 = p.optString("data", "");
        if (b64.isEmpty()) throw new Exception("空文件");
        byte[] data = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
        File tmp = new File(ctx.getCacheDir(), "modpack_b64_" + System.currentTimeMillis() + "_" + name);
        try (OutputStream os = new FileOutputStream(tmp)) { os.write(data); }
        try {
            return installPackFile(tmp, name);
        } finally { tmp.delete(); }
    }

    private JSONObject installPackFile(File file, String name) throws Exception {
        boolean isMrpack = name.toLowerCase(Locale.ROOT).endsWith(".mrpack");
        if (!isMrpack) {
            try (ZipFile zf = new ZipFile(file)) {
                isMrpack = zf.getEntry("modrinth.index.json") != null;
            } catch (Throwable ignored) {}
        }
        String summary = isMrpack ? installMrpack(file) : installPlainZip(file);
        JSONObject o = ok();
        o.put("summary", summary);
        return o;
    }

    private String installMrpack(File file) throws Exception {
        File gd = gameDir();
        int downloaded = 0, overrides = 0, failed = 0;
        List<String> errors = new ArrayList<>();
        try (ZipFile zf = new ZipFile(file)) {
            ZipEntry idxEntry = zf.getEntry("modrinth.index.json");
            if (idxEntry == null) throw new Exception("mrpack 缺少 modrinth.index.json");
            String json;
            try (InputStream in = zf.getInputStream(idxEntry)) { json = new String(readAll(in), StandardCharsets.UTF_8); }
            JSONObject idx = new JSONObject(json);
            JSONArray files = idx.optJSONArray("files");
            if (files != null) {
                for (int i = 0; i < files.length(); i++) {
                    JSONObject f = files.optJSONObject(i);
                    if (f == null) continue;
                    String rel = f.optString("path", "");
                    if (rel.isEmpty() || rel.contains("..") || rel.startsWith("/")) continue;
                    JSONArray dl = f.optJSONArray("downloads");
                    if (dl == null || dl.length() == 0) continue;
                    File out = new File(gd, rel);
                    String cp = out.getCanonicalPath();
                    if (!cp.startsWith(gd.getCanonicalPath() + File.separator)) continue;
                    boolean done = false;
                    for (int k = 0; k < dl.length() && !done; k++) {
                        try {
                            File parent = out.getParentFile();
                            if (parent != null) parent.mkdirs();
                            downloadToFile(dl.optString(k, ""), out);
                            downloaded++;
                            done = true;
                        } catch (Throwable t) {
                            errors.add(rel + "：" + t.getMessage());
                        }
                    }
                    if (!done) failed++;
                }
            }
            // 解压 overrides / client-overrides
            java.util.Enumeration<? extends ZipEntry> en = zf.entries();
            String gdPath = gd.getCanonicalPath();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String n = e.getName().replace('\\', '/');
                String rel = null;
                if (n.startsWith("overrides/")) rel = n.substring("overrides/".length());
                else if (n.startsWith("client-overrides/")) rel = n.substring("client-overrides/".length());
                if (rel == null || rel.isEmpty() || rel.contains("..")) continue;
                File out = new File(gd, rel);
                String cp = out.getCanonicalPath();
                if (!cp.equals(gdPath) && !cp.startsWith(gdPath + File.separator)) continue;
                if (e.isDirectory()) { out.mkdirs(); continue; }
                File parent = out.getParentFile();
                if (parent != null) parent.mkdirs();
                try (InputStream in = zf.getInputStream(e); OutputStream os = new FileOutputStream(out)) {
                    copyStream(in, os);
                }
                overrides++;
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("mrpack 安装完成：下载 ").append(downloaded).append(" 个文件，解压 overrides ").append(overrides).append(" 个文件");
        if (failed > 0) {
            sb.append("，失败 ").append(failed).append(" 个");
            if (!errors.isEmpty()) {
                sb.append("\n失败详情：\n");
                for (int i = 0; i < Math.min(5, errors.size()); i++) sb.append("· ").append(errors.get(i)).append('\n');
            }
        }
        sb.append("\n安装目录：").append(gd.getAbsolutePath());
        return sb.toString();
    }

    private String installPlainZip(File file) throws Exception {
        File gd = gameDir();
        gd.mkdirs();
        String gdPath = gd.getCanonicalPath();
        int count = 0;
        boolean stripRoot = false;
        String root = null;
        try (ZipFile zf = new ZipFile(file)) {
            List<String> names = new ArrayList<>();
            java.util.Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String n = e.getName().replace('\\', '/');
                if (n.startsWith("__MACOSX/") || n.isEmpty()) continue;
                names.add(n);
            }
            if (names.isEmpty()) throw new Exception("整合包 zip 为空");
            boolean allTop = true;
            for (String n : names) {
                if (!n.contains("/")) { allTop = false; break; }
                String top = n.substring(0, n.indexOf('/'));
                if (root == null) root = top;
                else if (!root.equals(top)) { allTop = false; break; }
            }
            stripRoot = allTop && root != null && (names.contains(root + "/mods/") || names.contains(root + "/manifest.json") || names.contains(root + "/minecraftinstance.json") || names.contains(root + "/mmc-pack.json") || names.contains(root + "/instance.cfg"));
            if (stripRoot) {
                // 如果是“整合包名/overrides/...” 型结构，保留正常解压
            }
            java.util.Enumeration<? extends ZipEntry> en2 = zf.entries();
            while (en2.hasMoreElements()) {
                ZipEntry e = en2.nextElement();
                String n = e.getName().replace('\\', '/');
                if (n.startsWith("__MACOSX/") || n.isEmpty()) continue;
                if (stripRoot) {
                    int idx = n.indexOf('/');
                    if (idx < 0 || idx >= n.length() - 1) continue;
                    n = n.substring(idx + 1);
                }
                if (n.isEmpty() || n.contains("..")) continue;
                File out = new File(gd, n);
                String cp = out.getCanonicalPath();
                if (!cp.startsWith(gdPath + File.separator) && !cp.equals(gdPath)) continue;
                if (e.isDirectory()) { out.mkdirs(); continue; }
                File parent = out.getParentFile();
                if (parent != null) parent.mkdirs();
                try (InputStream in = zf.getInputStream(e); OutputStream os = new FileOutputStream(out)) {
                    copyStream(in, os);
                }
                count++;
            }
        }
        return "zip 整合包安装完成：已解压 " + count + " 个文件到\n" + gd.getAbsolutePath() + "\n重启游戏后在版本列表中选择对应实例/版本即可。";
    }

    /* ---------------- AI diagnose ---------------- */
    private JSONObject aiDiagnose() throws Exception {
        File gd = gameDir();
        File log = new File(gd, "logs/latest.log");
        if (!log.isFile()) {
            File alt = new File(gd, "logs/latest.log.gz");
            if (alt.isFile()) log = alt;
        }
        if (!log.isFile()) {
            File alt2 = new File(gd, "logs/debug.log");
            if (alt2.isFile()) log = alt2;
        }
        JSONObject o = new JSONObject();
        o.put("logFile", log.isFile() ? log.getAbsolutePath() : "");
        o.put("source", log.getName());
        o.put("log", log.isFile() ? tailFile(log, 48 * 1024, 450) : "");
        File crashDir = new File(gd, "crash-reports");
        File newest = null;
        File[] crashes = crashDir.listFiles();
        if (crashes != null) {
            for (File c : crashes) {
                if (!c.isFile()) continue;
                if (newest == null || c.lastModified() > newest.lastModified()) newest = c;
            }
        }
        o.put("crashFile", newest == null ? "" : newest.getAbsolutePath());
        o.put("crash", newest == null ? "" : tailFile(newest, 24 * 1024, 300));
        return o;
    }

    private String tailFile(File f, int maxBytes, int maxLines) {
        try {
            long len = f.length();
            long start = Math.max(0, len - maxBytes);
            try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
                raf.seek(start);
                byte[] buf = new byte[(int) (len - start)];
                raf.readFully(buf);
                String text;
                if (f.getName().endsWith(".gz")) {
                    try (InputStream in = new GZIPInputStream(new java.io.ByteArrayInputStream(buf))) {
                        text = new String(readAll(in), StandardCharsets.UTF_8);
                    }
                } else {
                    text = new String(buf, StandardCharsets.UTF_8);
                }
                String[] lines = text.split("\\r?\\n");
                int from = Math.max(0, lines.length - maxLines);
                StringBuilder sb = new StringBuilder();
                for (int i = from; i < lines.length; i++) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(lines[i]);
                }
                return sb.toString();
            }
        } catch (Throwable t) {
            return "";
        }
    }

    /* ---------------- http ---------------- */
    private JSONObject httpRequest(JSONObject p) throws Exception {
        String url = p.optString("url", "");
        String method = p.optString("method", "GET").toUpperCase(Locale.ROOT);
        if (url.isEmpty()) throw new Exception("缺少 URL");
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(45000);
        conn.setRequestMethod(method);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "MCWeatherLauncher/0.16 (Android)");
        conn.setRequestProperty("Accept-Encoding", "gzip");
        JSONObject headers = p.optJSONObject("headers");
        if (headers != null) {
            java.util.Iterator<String> it = headers.keys();
            while (it.hasNext()) {
                String k = it.next();
                conn.setRequestProperty(k, headers.optString(k, ""));
            }
        }
        if (method.equals("POST") || method.equals("PUT")) {
            conn.setDoOutput(true);
            String body = p.optString("body", "");
            conn.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
        }
        int code = conn.getResponseCode();
        InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String body = "";
        if (in != null) {
            String enc = conn.getContentEncoding();
            if (enc != null && enc.toLowerCase(Locale.ROOT).contains("gzip")) {
                try (InputStream gz = new GZIPInputStream(in)) { body = new String(readLimited(gz, 8 * 1024 * 1024), StandardCharsets.UTF_8); }
            } else {
                try (InputStream raw = in) { body = new String(readLimited(raw, 8 * 1024 * 1024), StandardCharsets.UTF_8); }
            }
        }
        conn.disconnect();
        JSONObject o = new JSONObject();
        o.put("status", code);
        o.put("body", body);
        return o;
    }

    /* ---------------- io utils ---------------- */
    private static void downloadToFile(String urlStr, File dest) throws Exception {
        if (urlStr == null || urlStr.isEmpty()) throw new Exception("空下载地址");
        File parent = dest.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        HttpURLConnection conn = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                conn = (HttpURLConnection) new URL(urlStr).openConnection();
                conn.setConnectTimeout(20000);
                conn.setReadTimeout(60000);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("User-Agent", "MCWeatherLauncher/0.16 (Android)");
                conn.setRequestProperty("Accept", "*/*");
                int code = conn.getResponseCode();
                if (code >= 400) throw new Exception("HTTP " + code);
                File tmp = new File(dest.getAbsolutePath() + ".part");
                try (InputStream in = conn.getInputStream(); OutputStream os = new FileOutputStream(tmp)) {
                    copyStream(in, os);
                }
                if (dest.exists()) dest.delete();
                if (!tmp.renameTo(dest)) {
                    copyFile(tmp, dest);
                    tmp.delete();
                }
                return;
            } catch (Exception e) {
                if (attempt == 1) throw e;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
    }

    private static void copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    private static void copyFile(File src, File dst) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null) parent.mkdirs();
        try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) {
            copyStream(in, out);
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        copyStream(in, bos);
        return bos.toByteArray();
    }

    private static byte[] readAllBytes(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) { return readAll(in); }
    }

    private static byte[] readLimited(InputStream in, int max) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[32 * 1024];
        int n, total = 0;
        while ((n = in.read(buf)) > 0) {
            int take = Math.min(n, max - total);
            if (take > 0) { bos.write(buf, 0, take); total += take; }
            if (total >= max) break;
        }
        return bos.toByteArray();
    }

    private static String sanitizeFileName(String s) {
        if (s == null) return "file";
        String r = s.replace('\\', '_').replace('/', '_').replace(':', '_').replace('*', '_')
                .replace('?', '_').replace('"', '_').replace('<', '_').replace('>', '_').replace('|', '_').trim();
        while (r.startsWith(".")) r = r.substring(1);
        if (r.isEmpty()) r = "file";
        return r.length() > 150 ? r.substring(r.length() - 150) : r;
    }
}