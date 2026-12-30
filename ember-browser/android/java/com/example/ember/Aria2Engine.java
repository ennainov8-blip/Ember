package com.example.ember;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pengelola proses lokal {@code libaria2c.so} dan klien JSON-RPC 2.0 aria2c
 * (mendukung daemon lokal bawaan maupun endpoint RPC eksternal seperti Termux/server).
 */
final class Aria2Engine {
    static final String BINARY_NAME = "libaria2c.so";
    private static final int RPC_TIMEOUT_MS = 8000;

    static final class Status {
        final String gid;
        final String status; // active, waiting, paused, error, complete, removed
        final long totalLength;
        final long completedLength;
        final long downloadSpeed;
        final int connections;
        final String filePath;
        final String errorMessage;
        final String followedBy;

        Status(JSONObject obj) {
            this.gid = obj.optString("gid", "");
            this.status = obj.optString("status", "");
            this.totalLength = parseLong(obj.optString("totalLength", "0"));
            this.completedLength = parseLong(obj.optString("completedLength", "0"));
            this.downloadSpeed = parseLong(obj.optString("downloadSpeed", "0"));
            this.connections = (int) parseLong(obj.optString("connections", "0"));
            this.errorMessage = obj.optString("errorMessage", "");
            JSONArray files = obj.optJSONArray("files");
            String path = "";
            if (files != null && files.length() > 0) {
                JSONObject first = files.optJSONObject(0);
                if (first != null) path = first.optString("path", "");
            }
            this.filePath = path;
            JSONArray followed = obj.optJSONArray("followedBy");
            this.followedBy = (followed != null && followed.length() > 0)
                    ? followed.optString(0, "") : "";
        }

        private static long parseLong(String value) {
            try {
                return Long.parseLong(value);
            } catch (Exception ignored) {
                return 0;
            }
        }
    }

    private final Context context;
    private final Prefs prefs;
    private final AtomicInteger rpcId = new AtomicInteger(1);

    private Process process;
    private String localRpcUrl = "";
    private String localSecret = "";
    private String activeMode = ""; // "local", "remote", atau ""
    private String cachedVersion = "";

    Aria2Engine(Context context, Prefs prefs) {
        this.context = context.getApplicationContext();
        this.prefs = prefs;
    }

    File localBinary() {
        String libDir = context.getApplicationInfo().nativeLibraryDir;
        if (libDir == null || libDir.isEmpty()) return null;
        File bin = new File(libDir, BINARY_NAME);
        return bin.isFile() ? bin : null;
    }

    boolean hasLocalBinary() {
        File bin = localBinary();
        return bin != null && bin.canExecute();
    }

    boolean isUsingRemote() {
        return "remote".equals(activeMode);
    }

    boolean isUsingLocal() {
        return "local".equals(activeMode);
    }

    String activeMode() {
        return activeMode;
    }

    String version() {
        return cachedVersion;
    }

    private String endpointUrl() {
        if ("remote".equals(activeMode)) return prefs.aria2RpcUrl();
        if ("local".equals(activeMode)) return localRpcUrl;
        return "";
    }

    private String endpointSecret() {
        if ("remote".equals(activeMode)) return prefs.aria2RpcSecret();
        if ("local".equals(activeMode)) return localSecret;
        return "";
    }

    /** Pastikan aria2c aktif sesuai preferensi. Mengembalikan true bila siap menerima RPC. */
    synchronized boolean ensureReady() {
        int mode = prefs.downloadEngine();
        if (mode == Prefs.DL_SYSTEM || !prefs.useAria2()) {
            stopLocal();
            activeMode = "";
            return false;
        }

        if (mode == Prefs.DL_ARIA2_REMOTE) {
            stopLocal();
            if (checkRemote(prefs.aria2RpcUrl(), prefs.aria2RpcSecret())) {
                activeMode = "remote";
                return true;
            }
            activeMode = "";
            return false;
        }

        if (mode == Prefs.DL_ARIA2_LOCAL) {
            if (startOrCheckLocal()) {
                activeMode = "local";
                return true;
            }
            activeMode = "";
            return false;
        }

        // Mode otomatis: utamakan biner lokal bawaan, lalu RPC eksternal jika disetel.
        if (hasLocalBinary() && startOrCheckLocal()) {
            activeMode = "local";
            return true;
        }
        String remoteUrl = prefs.aria2RpcUrl();
        if (!remoteUrl.isEmpty() && checkRemote(remoteUrl, prefs.aria2RpcSecret())) {
            activeMode = "remote";
            return true;
        }
        activeMode = "";
        return false;
    }

    private boolean checkRemote(String url, String secret) {
        if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) {
            return false;
        }
        try {
            JSONObject resp = callRaw(url, secret, "aria2.getVersion", new JSONArray());
            JSONObject result = resp.optJSONObject("result");
            if (result != null) {
                cachedVersion = result.optString("version", "?");
                return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    String testRemote(String url, String secret) throws IOException {
        try {
            JSONObject resp = callRaw(url, secret, "aria2.getVersion", new JSONArray());
            if (resp.has("error") && !resp.isNull("error")) {
                JSONObject err = resp.optJSONObject("error");
                throw new IOException(err != null ? err.optString("message", "RPC error") : "RPC error");
            }
            JSONObject result = resp.optJSONObject("result");
            if (result == null) throw new IOException("Respons tidak valid");
            return result.optString("version", "?");
        } catch (IOException error) {
            throw error;
        } catch (Exception error) {
            throw new IOException(error.getMessage() == null ? "Gagal terhubung" : error.getMessage());
        }
    }

    private boolean startOrCheckLocal() {
        if (process != null && isAlive(process) && !localRpcUrl.isEmpty()) {
            try {
                JSONObject resp = callRaw(localRpcUrl, localSecret, "aria2.getVersion", new JSONArray());
                JSONObject result = resp.optJSONObject("result");
                if (result != null) {
                    cachedVersion = result.optString("version", "?");
                    return true;
                }
            } catch (Exception ignored) {
            }
        }
        stopLocal();
        File bin = localBinary();
        if (bin == null) return false;
        if (!bin.canExecute()) {
            // Pada beberapa ROM lama izin eksekusi mungkin perlu dipastikan.
            bin.setExecutable(true, false);
        }

        int port = findFreePort();
        if (port <= 0) return false;
        String secret = UUID.randomUUID().toString().replace("-", "");
        File workDir = DownloadFiles.workingDir(context);
        File sessionFile = new File(context.getFilesDir(), "aria2.session");
        try {
            if (!sessionFile.exists()) sessionFile.createNewFile();
        } catch (IOException ignored) {
        }

        int conns = prefs.aria2Connections();
        int concurrent = prefs.aria2Concurrent();
        List<String> cmd = new ArrayList<>();
        cmd.add(bin.getAbsolutePath());
        cmd.add("--enable-rpc=true");
        cmd.add("--rpc-listen-all=false");
        cmd.add("--rpc-listen-port=" + port);
        cmd.add("--rpc-secret=" + secret);
        cmd.add("--dir=" + workDir.getAbsolutePath());
        cmd.add("--continue=true");
        cmd.add("--auto-file-renaming=true");
        cmd.add("--allow-overwrite=false");
        cmd.add("--file-allocation=none");
        cmd.add("--max-connection-per-server=" + conns);
        cmd.add("--split=" + conns);
        cmd.add("--min-split-size=1M");
        cmd.add("--max-concurrent-downloads=" + concurrent);
        cmd.add("--max-tries=5");
        cmd.add("--retry-wait=2");
        cmd.add("--timeout=30");
        cmd.add("--connect-timeout=15");
        cmd.add("--enable-color=false");
        cmd.add("--console-log-level=warn");
        cmd.add("--check-certificate=true");
        // Biner statis musl tidak membaca DNS/CA Android: beri eksplisit.
        cmd.add("--async-dns-server=1.1.1.1,8.8.8.8");
        File caBundle = buildCaBundle();
        if (caBundle != null) cmd.add("--ca-certificate=" + caBundle.getAbsolutePath());
        if (sessionFile.isFile()) {
            cmd.add("--input-file=" + sessionFile.getAbsolutePath());
            cmd.add("--save-session=" + sessionFile.getAbsolutePath());
            cmd.add("--save-session-interval=15");
        }

        try {
            ProcessBuilder builder = new ProcessBuilder(cmd);
            builder.directory(workDir);
            builder.redirectErrorStream(true);
            process = builder.start();
            drainOutput(process.getInputStream());
            localRpcUrl = "http://127.0.0.1:" + port + "/jsonrpc";
            localSecret = secret;

            long deadline = System.currentTimeMillis() + 4000;
            while (System.currentTimeMillis() < deadline) {
                if (!isAlive(process)) break;
                if (checkRemote(localRpcUrl, localSecret)) {
                    return true;
                }
                try {
                    Thread.sleep(150);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } catch (Exception ignored) {
        }
        stopLocal();
        return false;
    }


    /** Gabungkan sertifikat sistem Android menjadi satu berkas PEM untuk aria2c. */
    private File buildCaBundle() {
        File out = new File(context.getFilesDir(), "ca-bundle.pem");
        if (out.isFile() && out.length() > 0) return out;
        File dir = new File("/etc/security/cacerts");
        File[] certs = dir.listFiles();
        if (certs == null || certs.length == 0) return null;
        try (FileOutputStream fos = new FileOutputStream(out)) {
            byte[] buf = new byte[8192];
            for (File cert : certs) {
                try (FileInputStream fis = new FileInputStream(cert)) {
                    int n;
                    while ((n = fis.read(buf)) > 0) fos.write(buf, 0, n);
                } catch (IOException ignored) {
                }
                fos.write('\n');
            }
        } catch (IOException e) {
            return null;
        }
        return out.length() > 0 ? out : null;
    }

    private static boolean isAlive(Process proc) {
        try {
            proc.exitValue();
            return false;
        } catch (IllegalThreadStateException running) {
            return true;
        }
    }

    private static void drainOutput(InputStream stream) {
        Thread thread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                while (reader.readLine() != null) {
                    // Cegah pipe penuh yang dapat membuat proses aria2c berhenti.
                }
            } catch (Exception ignored) {
            }
        }, "aria2-stdout");
        thread.setDaemon(true);
        thread.start();
    }

    private static int findFreePort() {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        } catch (IOException ignored) {
            return -1;
        }
    }

    synchronized void stopLocal() {
        if (process == null) return;
        try {
            if (!localRpcUrl.isEmpty() && isAlive(process)) {
                callRaw(localRpcUrl, localSecret, "aria2.shutdown", new JSONArray());
            }
        } catch (Exception ignored) {
        }
        try {
            process.destroy();
        } catch (Exception ignored) {
        }
        process = null;
        localRpcUrl = "";
        localSecret = "";
        if ("local".equals(activeMode)) activeMode = "";
    }

    synchronized void applyOptions() {
        if (activeMode.isEmpty()) return;
        try {
            JSONObject opts = new JSONObject();
            opts.put("max-concurrent-downloads", String.valueOf(prefs.aria2Concurrent()));
            opts.put("max-connection-per-server", String.valueOf(prefs.aria2Connections()));
            JSONArray params = new JSONArray().put(opts);
            call("aria2.changeGlobalOption", params);
        } catch (Exception ignored) {
        }
    }

    String addUri(String uri, String outFilename, String referer, String userAgent,
                  String cookie, String origin) throws Exception {
        if (!ensureReady()) throw new IOException("aria2c tidak tersedia");
        int conns = prefs.aria2Connections();
        JSONObject opts = new JSONObject();
        opts.put("continue", "true");
        opts.put("auto-file-renaming", "true");
        opts.put("allow-overwrite", "false");
        opts.put("split", String.valueOf(conns));
        opts.put("max-connection-per-server", String.valueOf(conns));
        opts.put("min-split-size", "1M");
        if (isUsingLocal()) {
            opts.put("dir", DownloadFiles.workingDir(context).getAbsolutePath());
        }
        if (outFilename != null && !outFilename.isEmpty() && !uri.startsWith("magnet:")) {
            opts.put("out", outFilename);
        }
        JSONArray headers = new JSONArray();
        addHeader(headers, "Referer", referer);
        addHeader(headers, "User-Agent", userAgent);
        addHeader(headers, "Cookie", cookie);
        addHeader(headers, "Origin", origin);
        if (headers.length() > 0) opts.put("header", headers);

        JSONArray params = new JSONArray()
                .put(new JSONArray().put(uri))
                .put(opts);
        JSONObject resp = call("aria2.addUri", params);
        ensureNoRpcError(resp);
        return resp.getString("result");
    }

    private static void addHeader(JSONArray target, String name, String value) {
        if (value == null || value.isEmpty()) return;
        String clean = value.replace("\r", "").replace("\n", "").trim();
        if (!clean.isEmpty()) target.put(name + ": " + clean);
    }

    void pause(String gid) throws Exception {
        if (!ensureReady()) return;
        call("aria2.pause", new JSONArray().put(gid));
    }

    void unpause(String gid) throws Exception {
        if (!ensureReady()) return;
        call("aria2.unpause", new JSONArray().put(gid));
    }

    void remove(String gid) {
        try {
            if (!ensureReady()) return;
            call("aria2.forceRemove", new JSONArray().put(gid));
        } catch (Exception ignored) {
        }
        try {
            call("aria2.removeDownloadResult", new JSONArray().put(gid));
        } catch (Exception ignored) {
        }
    }

    Status tellStatus(String gid) throws Exception {
        if (!ensureReady()) throw new IOException("aria2c tidak tersedia");
        JSONArray keys = new JSONArray()
                .put("gid").put("status").put("totalLength").put("completedLength")
                .put("downloadSpeed").put("connections").put("files")
                .put("errorMessage").put("followedBy");
        JSONObject resp = call("aria2.tellStatus", new JSONArray().put(gid).put(keys));
        ensureNoRpcError(resp);
        return new Status(resp.getJSONObject("result"));
    }

    private JSONObject call(String method, JSONArray params) throws Exception {
        return callRaw(endpointUrl(), endpointSecret(), method, params);
    }

    private JSONObject callRaw(String urlText, String secret, String method, JSONArray params)
            throws Exception {
        if (urlText == null || urlText.isEmpty()) throw new IOException("URL RPC kosong");
        JSONArray finalParams = new JSONArray();
        if (secret != null && !secret.isEmpty()) {
            finalParams.put("token:" + secret);
        }
        for (int i = 0; i < params.length(); i++) {
            finalParams.put(params.get(i));
        }
        JSONObject body = new JSONObject();
        body.put("jsonrpc", "2.0");
        body.put("id", "ember-" + rpcId.getAndIncrement());
        body.put("method", method);
        body.put("params", finalParams);

        HttpURLConnection conn = (HttpURLConnection) new URL(urlText).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(RPC_TIMEOUT_MS);
        conn.setReadTimeout(RPC_TIMEOUT_MS);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(payload.length);
        try (OutputStream out = conn.getOutputStream()) {
            out.write(payload);
        }
        int code = conn.getResponseCode();
        InputStream stream = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        if (stream == null) throw new IOException("HTTP " + code);
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) sb.append(line);
        } finally {
            conn.disconnect();
        }
        return new JSONObject(sb.toString());
    }

    private static void ensureNoRpcError(JSONObject resp) throws IOException {
        if (resp.has("error") && !resp.isNull("error")) {
            JSONObject err = resp.optJSONObject("error");
            throw new IOException(err != null ? err.optString("message", "RPC error") : "RPC error");
        }
    }
}
