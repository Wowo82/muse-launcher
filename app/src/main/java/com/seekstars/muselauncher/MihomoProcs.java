package com.seekstars.muselauncher;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 在 /proc 里找 mihomo 进程（纯 Java，便于测试）。
 *
 * 为什么需要：内核是应用的子进程，应用进程被系统杀掉后它会变成孤儿继续占着 19090 控制口和账号监听口；
 * 新的应用进程拿不到句柄，只靠"controller 能不能访问"判断存活，一旦对方卡了一下（后台被冻结、超时）
 * 就会误判为没在跑，再拉起第二个——后者绑不上端口、抢不到缓存文件锁，成了废进程。
 * 启动前把所有 mihomo 进程找出来清掉，才能保证始终只有一个实例。
 */
public final class MihomoProcs {

    private MihomoProcs() {
    }

    /**
     * @param procRoot   /proc（测试时传临时目录）
     * @param binName    可执行文件名，如 libmihomo.so；按命令行第一个参数的文件名精确匹配
     * @param excludePid 不返回的 pid（本进程）
     */
    public static List<Integer> findPids(File procRoot, String binName, int excludePid) {
        List<Integer> out = new ArrayList<>();
        File[] dirs = procRoot.listFiles();
        if (dirs == null) return out;
        for (File d : dirs) {
            String n = d.getName();
            if (!n.matches("\\d+")) continue;
            int pid;
            try {
                pid = Integer.parseInt(n);
            } catch (NumberFormatException e) {
                continue;
            }
            if (pid == excludePid) continue;
            String first = firstArg(readCmdline(new File(d, "cmdline")));
            if (first.isEmpty()) continue; // 已退出的僵尸进程 cmdline 为空
            if (first.equals(binName) || first.endsWith("/" + binName)) out.add(pid);
        }
        return out;
    }

    /** cmdline 以 NUL 分隔，取第一个参数。 */
    static String firstArg(byte[] raw) {
        if (raw == null || raw.length == 0) return "";
        int end = 0;
        while (end < raw.length && raw[end] != 0) end++;
        return new String(raw, 0, end, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static byte[] readCmdline(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[4096];
            int n = in.read(buf);
            if (n <= 0) return new byte[0];
            byte[] out = new byte[n];
            System.arraycopy(buf, 0, out, 0, n);
            return out;
        } catch (IOException e) {
            return new byte[0];
        }
    }
}
