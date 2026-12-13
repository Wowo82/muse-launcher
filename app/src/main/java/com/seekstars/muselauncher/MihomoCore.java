package com.seekstars.muselauncher;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 内置 mihomo 内核的进程管理。
 *
 * 内核二进制以 libmihomo.so 的名字放在 jniLibs/arm64-v8a（见 scripts/fetch-mihomo.sh），
 * 安装后落在 nativeLibraryDir，这是 Android 10+ 允许应用执行二进制的位置。
 *
 * 幂等：ensureRunning 先看 controller 是否已存活（上一次启动遗留的进程也算），
 * 存活就走 PUT /configs 热重载，不存活才起进程。因此重复调用是安全的。
 * 所有阻塞方法都必须在后台线程调用。
 */
public final class MihomoCore {

    public static final int CONTROLLER_PORT = 19090;
    private static final String HOST = "127.0.0.1";
    private static final String PREFS = "mihomo_core";
    private static final String KEY_SECRET = "controller_secret";
    private static final int START_TIMEOUT_MS = 60_000;

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();
    private static Process process;

    private MihomoCore() {
    }

    /** 结果：ok=true 时 message 为空；失败时是可直接展示的原因（含内核日志尾部）。 */
    public static final class Result {
        public final boolean ok;
        public final String message;

        Result(boolean ok, String message) {
            this.ok = ok;
            this.message = message == null ? "" : message;
        }
    }

    // ---------- 基础信息 ----------

    public static File binary(Context c) {
        return new File(c.getApplicationInfo().nativeLibraryDir, "libmihomo.so");
    }

    /** APK 是否带了内核（非 arm64 设备或构建时没拉取二进制时为 false）。 */
    public static boolean isBundled(Context c) {
        File f = binary(c);
        return f.isFile() && f.length() > 0;
    }

    private static File home(Context c) {
        File d = new File(c.getFilesDir(), "mihomo");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    private static synchronized String secret(Context c) {
        SharedPreferences sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String s = sp.getString(KEY_SECRET, "");
        if (s == null || s.isEmpty()) {
            byte[] b = new byte[16];
            new SecureRandom().nextBytes(b);
            StringBuilder sb = new StringBuilder();
            for (byte x : b) sb.append(String.format("%02x", x));
            s = sb.toString();
            sp.edit().putString(KEY_SECRET, s).apply();
        }
        return s;
    }

    // ---------- 账号端口 ----------

    /**
     * 同步修正启用内核账号的监听端口（导入账号、端口冲突时需要）。很轻，可在主线程调用。
     */
    public static void prepare(AccountsStore store) {
        synchronized (store) {
            if (MihomoConfigBuilder.assignPorts(store.all())) store.save();
        }
    }

    // ---------- 启动 / 重载 ----------

    /** 后台确保内核按当前账号配置运行；没有任何账号启用内核时不会主动启动。 */
    public static void ensureRunningAsync(Context ctx, AccountsStore store) {
        final Context app = ctx.getApplicationContext();
        EXEC.execute(() -> {
            List<Account> snapshot;
            List<MihomoSub> subs;
            synchronized (store) {
                snapshot = new ArrayList<>(store.all());
                subs = store.getSubscriptions();
            }
            boolean any = false;
            for (Account a : snapshot) {
                if (a.coreNode != null) {
                    any = true;
                    break;
                }
            }
            if (!any) {
                stop(); // 没有账号用内核了，别让它白白占着后台
                return;
            }
            ensureRunning(app, subs, snapshot);
        });
    }

    /** 在内核线程上执行任意阻塞任务（配置页刷新节点用），保证与启动 / 重载串行。 */
    public static void runOnCoreThread(Runnable r) {
        EXEC.execute(r);
    }

    public static synchronized Result ensureRunning(Context ctx, List<MihomoSub> subs, List<Account> accounts) {
        Result r = ensureRunningInner(ctx, subs, accounts);
        if (!r.ok) {
            String first = r.message.split("\n", 2)[0];
            launcherLog(ctx, "ERROR " + first);
        }
        return r;
    }

    private static Result ensureRunningInner(Context ctx, List<MihomoSub> subs, List<Account> accounts) {
        if (!isBundled(ctx)) return new Result(false, "core_missing");
        List<MihomoConfigBuilder.Entry> entries = MihomoConfigBuilder.entriesFor(accounts);
        if (!entries.isEmpty() && (subs == null || subs.isEmpty())) {
            return new Result(false, "no_subscription");
        }
        String secret = secret(ctx);
        File home = home(ctx);
        File cfg = new File(home, "config.yaml");
        File hashFile = new File(home, "config.hash");
        String yaml = MihomoConfigBuilder.build(subs, CONTROLLER_PORT, secret, entries,
                MihomoConfigBuilder.DEFAULT_HEALTH_URL);
        String hash = sha256(yaml);

        boolean alive = MihomoController.alive(HOST, CONTROLLER_PORT, secret);
        // 配置没变就不必再写盘 / 重载（onResume 会频繁调用到这里）
        if (alive && cfg.isFile() && hash.equals(readText(hashFile))) {
            return withSelections(waitForListeners(entries, null, 10_000), entries, secret);
        }
        try {
            writeAtomic(cfg, yaml);
        } catch (IOException e) {
            return new Result(false, "write_config_failed: " + e.getMessage());
        }
        if (alive) {
            if (MihomoController.reload(HOST, CONTROLLER_PORT, secret, cfg.getAbsolutePath())) {
                launcherLog(ctx, "reload config (" + entries.size() + " listeners)");
                writeQuietly(hashFile, hash);
                return withSelections(waitForListeners(entries, null, 30_000), entries, secret);
            }
            // 热重载失败：能杀就杀掉重来，遗留进程（句柄丢失）则只能报错
            if (process == null) return new Result(false, "reload_failed" + logTail(home));
            stopLocked();
        }

        try {
            File log = new File(home, "core.log");
            ProcessBuilder pb = new ProcessBuilder(binary(ctx).getAbsolutePath(),
                    "-d", home.getAbsolutePath(), "-f", cfg.getAbsolutePath());
            pb.directory(home);
            pb.redirectErrorStream(true);
            if (log.length() > 256 * 1024) {
                //noinspection ResultOfMethodCallIgnored
                log.delete();
            }
            // 追加而不是覆盖：这样界面上"清空日志"截断文件时，内核后续写入不会留下空洞
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(log));
            process = pb.start();
            launcherLog(ctx, "start core (" + entries.size() + " listeners)");
        } catch (IOException e) {
            return new Result(false, "start_failed: " + e.getMessage());
        }

        long deadline = System.currentTimeMillis() + START_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            if (!isRunning(process)) {
                process = null;
                return new Result(false, "exited" + logTail(home));
            }
            if (MihomoController.alive(HOST, CONTROLLER_PORT, secret)) {
                writeQuietly(hashFile, hash);
                return withSelections(
                        waitForListeners(entries, process, deadline - System.currentTimeMillis()),
                        entries, secret);
            }
            sleep(300);
        }
        stopLocked();
        return new Result(false, "timeout" + logTail(home));
    }

    /**
     * 固定节点账号：组里默认是 REJECT（失败即断网），这里把它选到指定节点。
     * 订阅刚加载时节点可能还没就绪，重试几次；一直选不上（节点已被订阅删除）就保持 REJECT。
     */
    private static Result withSelections(Result r, List<MihomoConfigBuilder.Entry> entries, String secret) {
        if (!r.ok) return r;
        for (MihomoConfigBuilder.Entry e : entries) {
            if (!e.pinned()) continue;
            for (int i = 0; i < 20; i++) {
                String name = MihomoNodeRef.parse(e.node).name;
                if (MihomoController.selectProxy(HOST, CONTROLLER_PORT, secret, e.group, name)) break;
                sleep(500);
            }
        }
        return r;
    }

    private static Result waitForListeners(List<MihomoConfigBuilder.Entry> entries, Process p, long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(timeoutMs, 3000);
        for (MihomoConfigBuilder.Entry e : entries) {
            boolean up = false;
            while (System.currentTimeMillis() < deadline) {
                if (p != null && !isRunning(p)) return new Result(false, "exited");
                if (portOpen(e.port)) {
                    up = true;
                    break;
                }
                sleep(300);
            }
            if (!up) return new Result(false, "listener_timeout");
        }
        return new Result(true, "");
    }

    public static synchronized void stop() {
        stopLocked();
    }

    /** controller 是否存活（内核是否在跑）。阻塞调用。 */
    public static boolean isAlive(Context ctx) {
        return MihomoController.alive(HOST, CONTROLLER_PORT, secret(ctx));
    }

    /** 重启内核：先停本进程启动的，遗留进程走 /restart，再按当前配置拉起。 */
    public static synchronized Result restart(Context ctx, List<MihomoSub> subs, List<Account> accounts) {
        launcherLog(ctx, "restart requested");
        stopLocked();
        if (MihomoController.alive(HOST, CONTROLLER_PORT, secret(ctx))) {
            MihomoController.restart(HOST, CONTROLLER_PORT, secret(ctx));
            sleep(1500);
        }
        //noinspection ResultOfMethodCallIgnored
        new File(home(ctx), "config.hash").delete(); // 强制重新套用配置
        return ensureRunning(ctx, subs, accounts);
    }

    // ---------- 日志 ----------

    /** 启动器自己的事件日志（启动 / 重载 / 失败原因），和内核日志分开存放。 */
    static void launcherLog(Context ctx, String msg) {
        File f = new File(home(ctx), "launcher.log");
        try {
            if (f.length() > 64 * 1024) {
                String keep = MihomoLog.tail(readWhole(f), 16 * 1024);
                writeAtomic(f, keep);
            }
            String line = new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)
                    .format(new java.util.Date()) + "  " + msg + "\n";
            try (FileOutputStream out = new FileOutputStream(f, true)) {
                out.write(line.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException ignored) {
        }
    }

    /** 给界面展示 / 复制用的日志文本：启动器事件 + 内核输出，订阅链接已脱敏。 */
    public static String readLogs(Context ctx, int maxChars) {
        File home = home(ctx);
        String launcher = MihomoLog.tail(readWhole(new File(home, "launcher.log")), maxChars / 4);
        String core = MihomoLog.tail(readWhole(new File(home, "core.log")), maxChars);
        StringBuilder sb = new StringBuilder();
        sb.append("== launcher ==\n").append(launcher.isEmpty() ? "(empty)\n" : launcher);
        sb.append("\n== mihomo ==\n").append(core.isEmpty() ? "(empty)\n" : core);
        return MihomoLog.maskUrls(sb.toString());
    }

    public static void clearLogs(Context ctx) {
        File home = home(ctx);
        for (String n : new String[]{"launcher.log", "core.log"}) {
            try (RandomAccessFile r = new RandomAccessFile(new File(home, n), "rw")) {
                r.setLength(0);
            } catch (IOException ignored) {
            }
        }
    }

    private static String readWhole(File f) {
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            int n = (int) Math.min(r.length(), 256 * 1024);
            r.seek(r.length() - n);
            byte[] b = new byte[n];
            r.readFully(b);
            return new String(b, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    private static void stopLocked() {
        if (process != null) {
            process.destroy();
            process = null;
        }
    }

    // ---------- 订阅 / 节点 ----------

    /** 立即重新拉取所有订阅（并行；单个订阅失败不影响其它）。内核需已在运行。 */
    public static void refreshSubscriptions(Context ctx, List<MihomoSub> subs) {
        final String secret = secret(ctx);
        forEachParallel(subs, s -> MihomoController.updateProvider(HOST, CONTROLLER_PORT, secret, s.id));
    }

    /**
     * 对所有订阅的节点测速，再读回节点和延迟（延迟 0 = 不通 / 超时）。
     * 各订阅并行处理，结果按订阅顺序合并；全部失败返回 null。
     */
    public static List<MihomoController.Node> fetchNodesWithDelay(Context ctx, List<MihomoSub> subs) {
        final String secret = secret(ctx);
        final java.util.Map<String, List<MihomoController.Node>> got =
                new java.util.concurrent.ConcurrentHashMap<>();
        forEachParallel(subs, s -> {
            MihomoController.healthCheck(HOST, CONTROLLER_PORT, secret, s.id);
            List<MihomoController.Node> n = MihomoController.providerNodeInfo(HOST, CONTROLLER_PORT, secret, s.id);
            if (n != null) got.put(s.id, n);
        });
        if (got.isEmpty()) return null;
        List<MihomoController.Node> all = new ArrayList<>();
        for (MihomoSub s : subs) {
            List<MihomoController.Node> n = got.get(s.id);
            if (n != null) all.addAll(n);
        }
        return all;
    }

    private interface SubTask {
        void run(MihomoSub s);
    }

    private static void forEachParallel(List<MihomoSub> subs, SubTask task) {
        if (subs == null || subs.isEmpty()) return;
        List<Thread> threads = new ArrayList<>();
        for (MihomoSub s : subs) {
            Thread t = new Thread(() -> task.run(s));
            t.start();
            threads.add(t);
        }
        for (Thread t : threads) {
            try {
                t.join(70_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    // ---------- 工具 ----------

    private static boolean isRunning(Process p) {
        try {
            p.exitValue();
            return false;
        } catch (IllegalThreadStateException e) {
            return true;
        }
    }

    private static boolean portOpen(int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(HOST, port), 300);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(s.hashCode());
        }
    }

    private static void writeAtomic(File f, String text) throws IOException {
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        if (!tmp.renameTo(f)) throw new IOException("rename failed");
    }

    private static void writeQuietly(File f, String text) {
        try {
            writeAtomic(f, text);
        } catch (IOException ignored) {
        }
    }

    private static String readText(File f) {
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            byte[] b = new byte[(int) Math.min(r.length(), 4096)];
            r.readFully(b);
            return new String(b, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    /** 内核日志最后一小段（订阅拉取失败、配置报错都会写在这里）。 */
    private static String logTail(File home) {
        File log = new File(home, "core.log");
        try (RandomAccessFile r = new RandomAccessFile(log, "r")) {
            long len = r.length();
            int n = (int) Math.min(len, 400);
            r.seek(len - n);
            byte[] b = new byte[n];
            r.readFully(b);
            String t = new String(b, StandardCharsets.UTF_8).trim();
            return t.isEmpty() ? "" : "\n" + t;
        } catch (IOException e) {
            return "";
        }
    }
}
