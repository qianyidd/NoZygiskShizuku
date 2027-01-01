package io.nozygisk.shizuku.demo;

import android.content.Context;
import android.os.Process;
import android.os.RemoteException;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * Shizuku UserService executed inside a root app_process spawned by NoZygiskShizuku.
 * Runs `id` and `getprop ro.build.version.sdk` to verify real privilege execution.
 */
public class RootProbeUserService extends IRootProbeService.Stub {

    public RootProbeUserService() {
    }

    public RootProbeUserService(Context context) {
        // Context-accepting constructor supported by Shizuku API v13
    }

    @Override
    public void destroy() {
        System.exit(0);
    }

    @Override
    public String runProbe() throws RemoteException {
        StringBuilder sb = new StringBuilder();
        sb.append("process.pid = ").append(Process.myPid()).append('\n');
        sb.append("process.uid = ").append(Process.myUid()).append('\n');
        sb.append("selinux     = ").append(readFirstLine("/proc/self/attr/current")).append('\n');
        sb.append("cmd `id`    = ").append(runCommand("id")).append('\n');
        sb.append("cmd `getprop ro.build.version.sdk` = ")
                .append(runCommand("getprop", "ro.build.version.sdk"));
        return sb.toString();
    }

    private static String runCommand(String... args) {
        try {
            ProcessBuilder pb = new ProcessBuilder(args);
            pb.redirectErrorStream(true);
            java.lang.Process p = pb.start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (out.length() > 0) {
                        out.append('\n');
                    }
                    out.append(line);
                }
            }
            int code = p.waitFor();
            if (code != 0) {
                return "(exit=" + code + ") " + out;
            }
            return out.toString().trim();
        } catch (Throwable t) {
            return "ERROR: " + t.getClass().getSimpleName() + ": " + t.getMessage();
        }
    }

    private static String readFirstLine(String path) {
        try (BufferedReader br = new BufferedReader(new FileReader(path))) {
            String line = br.readLine();
            return line == null ? "unknown" : line.replace("\0", "").trim();
        } catch (Throwable t) {
            return "unknown";
        }
    }
}
