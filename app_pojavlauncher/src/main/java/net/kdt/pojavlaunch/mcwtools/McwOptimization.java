package net.kdt.pojavlaunch.mcwtools;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.List;

/**
 * MC Weather 手机版工具箱：JVM 启动优化设置。
 * 设置在工具箱页面保存到 SharedPreferences，启动游戏时由 JREUtils 读取并追加到 JVM 参数。
 */
public final class McwOptimization {
    public static final String PREFS = "mcw_tools";
    public static final String KEY_LOW_MEMORY = "opt_low_memory";
    public static final String KEY_THREAD_TUNING = "opt_thread_tuning";
    public static final String KEY_GC_TUNING = "opt_gc_tuning";

    private McwOptimization() {}

    public static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 根据用户勾选的优化项生成额外 JVM 参数（不影响用户设置的内存上限）。 */
    public static List<String> buildExtraArgs(Context ctx) {
        SharedPreferences p = prefs(ctx);
        List<String> out = new ArrayList<>();
        if (p.getBoolean(KEY_LOW_MEMORY, false)) {
            // 参考 HMCL 低内存思路：G1GC + 较小的保留区/更积极的回收
            out.add("-XX:+UseG1GC");
            out.add("-XX:G1NewSizePercent=20");
            out.add("-XX:G1ReservePercent=20");
            out.add("-XX:MaxGCPauseMillis=50");
            out.add("-XX:+ParallelRefProcEnabled");
        }
        if (p.getBoolean(KEY_GC_TUNING, false)) {
            out.add("-XX:+UseStringDeduplication");
            out.add("-XX:+DisableExplicitGC");
        }
        if (p.getBoolean(KEY_THREAD_TUNING, false)) {
            int cores = Runtime.getRuntime().availableProcessors();
            int main = Math.max(2, cores - 1);
            int boot = Math.max(2, Math.max(2, cores / 2));
            out.add("-DminecraftMainThreadPoolSize=" + main);
            out.add("-DminecraftBootstrapThreadPoolSize=" + boot);
        }
        return out;
    }
}