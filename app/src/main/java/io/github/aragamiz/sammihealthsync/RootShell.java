package io.github.aragamiz.sammihealthsync;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

public final class RootShell {
    private RootShell() {}

    public static final class Result {
        public final int code;
        public final String output;

        public Result(int code, String output) {
            this.code = code;
            this.output = output;
        }

        public boolean ok() {
            return code == 0;
        }
    }

    public static boolean isRootGranted() {
        Result r = exec(10, "id -u");
        if (!r.ok()) return false;
        String[] lines = r.output.trim().split("\n");
        return lines.length > 0 && "0".equals(lines[lines.length - 1].trim());
    }

    public static Result exec(long timeoutSec, String... commands) {
        try {
            Process p = new ProcessBuilder("su", "-M").redirectErrorStream(true).start();
            try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8))) {
                for (String cmd : commands) {
                    w.write(cmd);
                    w.newLine();
                }
                w.write("exit");
                w.newLine();
                w.flush();
            }
            StringBuilder sb = new StringBuilder();
            Thread pump = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        sb.append(line).append('\n');
                    }
                } catch (Throwable ignored) {}
            }, "SMHS-ShellPump");
            pump.start();

            if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return new Result(-2, "Root 命令执行超时 (" + timeoutSec + "s)");
            }
            pump.join(1500);
            return new Result(p.exitValue(), sb.toString().trim());
        } catch (Throwable t) {
            return new Result(-1, "无法执行 su: " + t.getMessage());
        }
    }

    public static String shellQuote(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\"'\"'") + "'";
    }
}
