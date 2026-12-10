package com.shaolin.magnettv;

import android.content.Context;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 跑在电视 0.0.0.0:8899 的轻量局域网 HTTP 控制台服务。
 * 零第三方重框架依赖，占用内存不到 1MB，电脑/手机浏览器打开即可贴磁力推送全屏播放。
 */
public final class LanWebServer {

    public static final int WEB_PORT = 8899;

    private final Context appContext;
    private final AppController controller;
    private ServerSocket serverSocket;
    private ExecutorService pool;
    private volatile boolean running = false;
    private String cachedHtml = null;

    public LanWebServer(Context context, AppController controller) {
        this.appContext = context.getApplicationContext();
        this.controller = controller;
    }

    public synchronized void start() {
        if (running && serverSocket != null && !serverSocket.isClosed()) {
            return;
        }
        stop();
        running = true;
        pool = Executors.newCachedThreadPool();
        Thread acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    serverSocket = new ServerSocket();
                    serverSocket.setReuseAddress(true);
                    serverSocket.bind(new InetSocketAddress("0.0.0.0", WEB_PORT));
                    while (running && !serverSocket.isClosed()) {
                        final Socket client = serverSocket.accept();
                        pool.execute(new Runnable() {
                            @Override
                            public void run() {
                                handleClient(client);
                            }
                        });
                    }
                } catch (Exception ignored) {
                }
            }
        }, "lan-web-8899");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public synchronized void stop() {
        running = false;
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (Exception ignored) {}
            serverSocket = null;
        }
        if (pool != null) {
            pool.shutdownNow();
            pool = null;
        }
    }

    private void handleClient(Socket socket) {
        try {
            socket.setSoTimeout(8000);
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();

            // 读取 HTTP Header（上限 16KB 防恶意请求撑内存）
            ByteArrayOutputStream headerBuf = new ByteArrayOutputStream();
            int state = 0;
            int b;
            while (headerBuf.size() < 16384 && (b = in.read()) != -1) {
                headerBuf.write(b);
                if ((state == 0 || state == 2) && b == '\r') state++;
                else if ((state == 1 || state == 3) && b == '\n') state++;
                else state = 0;
                if (state == 4) break;
            }
            String headerStr = new String(headerBuf.toByteArray(), StandardCharsets.UTF_8);
            String[] lines = headerStr.split("\r\n");
            if (lines.length == 0 || lines[0].isEmpty()) {
                socket.close();
                return;
            }

            String[] reqParts = lines[0].split(" ");
            if (reqParts.length < 2) {
                socket.close();
                return;
            }
            String method = reqParts[0].toUpperCase(Locale.US);
            String rawPath = reqParts[1];
            int qIdx = rawPath.indexOf('?');
            String path = qIdx >= 0 ? rawPath.substring(0, qIdx) : rawPath;

            int contentLength = 0;
            for (int i = 1; i < lines.length; i++) {
                String lower = lines[i].toLowerCase(Locale.US);
                if (lower.startsWith("content-length:")) {
                    try {
                        contentLength = Integer.parseInt(lines[i].substring(15).trim());
                    } catch (Exception ignored) {}
                }
            }

            if ("OPTIONS".equals(method)) {
                writeResponse(out, "200 OK", "text/plain; charset=utf-8", new byte[0]);
                socket.close();
                return;
            }

            String bodyStr = "";
            if (contentLength > 0 && contentLength <= 262144) {
                byte[] bodyBytes = new byte[contentLength];
                int readTotal = 0;
                while (readTotal < contentLength) {
                    int r = in.read(bodyBytes, readTotal, contentLength - readTotal);
                    if (r == -1) break;
                    readTotal += r;
                }
                bodyStr = new String(bodyBytes, 0, readTotal, StandardCharsets.UTF_8);
            }

            if ("GET".equals(method) && ("/".equals(path) || "/index.html".equals(path))) {
                byte[] htmlBytes = loadIndexHtml().getBytes(StandardCharsets.UTF_8);
                writeResponse(out, "200 OK", "text/html; charset=utf-8", htmlBytes);
            } else if ("GET".equals(method) && "/api/status".equals(path)) {
                String json = controller.buildStatusJson();
                writeResponse(out, "200 OK", "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
            } else if ("POST".equals(method) && "/api/play".equals(path)) {
                JSONObject req = new JSONObject(bodyStr.isEmpty() ? "{}" : bodyStr);
                String url = req.optString("url", "").trim();
                int fileIdx = req.optInt("fileIndex", -1);
                JSONObject resp = new JSONObject();
                if (url.isEmpty()) {
                    resp.put("ok", false);
                    resp.put("error", "链接不能为空");
                } else if ("POST".equals(method) && "/api/tuning".equals(path)) {
                JSONObject req = new JSONObject(bodyStr.isEmpty() ? "{}" : bodyStr);
                int connLim = req.optInt("connectionsLimit", 110);
                boolean ipv6 = req.optBoolean("enableIpv6", false);
                boolean enc = req.optBoolean("forceEncrypt", false);
                int upKb = req.optInt("uploadLimitKb", 200);
                boolean ok = controller.getDaemon().applyLiveTuning(connLim, ipv6, enc, upKb);
                JSONObject resp = new JSONObject();
                resp.put("ok", ok);
                writeResponse(out, "200 OK", "application/json; charset=utf-8", resp.toString().getBytes(StandardCharsets.UTF_8));
            } else {
                    controller.requestPlayFromAnyThread(url, fileIdx);
                    resp.put("ok", true);
                }
                writeResponse(out, "200 OK", "application/json; charset=utf-8", resp.toString().getBytes(StandardCharsets.UTF_8));
            } else if ("POST".equals(method) && "/api/control".equals(path)) {
                JSONObject req = new JSONObject(bodyStr.isEmpty() ? "{}" : bodyStr);
                String action = req.optString("action", "");
                controller.dispatchRemoteControl(action, req);
                JSONObject resp = new JSONObject();
                resp.put("ok", true);
                writeResponse(out, "200 OK", "application/json; charset=utf-8", resp.toString().getBytes(StandardCharsets.UTF_8));
            } else {
                writeResponse(out, "404 Not Found", "text/plain; charset=utf-8", "Not Found".getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        } finally {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private void writeResponse(OutputStream out, String status, String contentType, byte[] body) throws Exception {
        String headers = "HTTP/1.1 " + status + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
                + "Access-Control-Allow-Headers: Content-Type\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.UTF_8));
        if (body.length > 0) {
            out.write(body);
        }
        out.flush();
    }

    private synchronized String loadIndexHtml() {
        if (cachedHtml != null) return cachedHtml;
        try {
            InputStream is = appContext.getAssets().open("web/index.html");
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            is.close();
            cachedHtml = new String(bos.toByteArray(), StandardCharsets.UTF_8);
            return cachedHtml;
        } catch (Exception e) {
            return "<html><body>Web UI Load Error</body></html>";
        }
    }
}
