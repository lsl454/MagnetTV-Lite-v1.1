package com.shaolin.magnettv;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 全局状态与跨线程调度中心：
 * 连接 :8899 网页端、127.0.0.1:18090 内存流引擎与前台电视播放器。
 */
public final class AppController {

    public interface PlayerCommandListener {
        void onRemoteTogglePlayPause();
        void onRemoteSeekTo(long positionMs);
        void onRemoteSeekDelta(long deltaMs);
        void onRemoteSelectFile(int fileId);
        void onRemoteStopAndExit();
    }

    private static AppController instance;

    public static synchronized AppController get(Context context) {
        if (instance == null) {
            instance = new AppController(context.getApplicationContext());
        }
        return instance;
    }

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final TorrServerDaemon daemon;
    private final LanWebServer webServer;

    private WeakReference<Activity> activeActivityRef = new WeakReference<Activity>(null);
    private WeakReference<PlayerCommandListener> playerListenerRef = new WeakReference<PlayerCommandListener>(null);

    // 供 :8899 网页端轮询的实时遥测快照
    private volatile String stateLabel = "空闲待命";
    private volatile String currentTitle = "当前未在播放";
    private volatile String activeHash = "";
    private volatile int selectedFileId = -1;
    private volatile long positionMs = 0L;
    private volatile long durationMs = 0L;
    private volatile long downloadSpeedBps = 0L;
    private volatile int activePeers = 0;
    private volatile int totalPeers = 0;
    private volatile long cacheUsedBytes = 0L;
    private volatile List<TorrentApiClient.TorrentFileItem> currentFiles = Collections.emptyList();

    private AppController(Context appContext) {
        this.appContext = appContext;
        // 冷启动先清扫一次 cacheDir，确保上次断电或强退无任何临时残留
        NetworkUtils.deleteDirContents(appContext.getCacheDir());
        this.daemon = new TorrServerDaemon(appContext);
        this.webServer = new LanWebServer(appContext, this);
    }

    public TorrServerDaemon getDaemon() {
        return daemon;
    }

    public void startBackgroundServicesAsync(final Runnable onUpdated) {
        webServer.start();
        TorrentApiClient.refreshDynamicIpTrackersAsync();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                daemon.ensureStarted();
                if (onUpdated != null) {
                    mainHandler.post(onUpdated);
                }
            }
        }, "init-services");
        t.setDaemon(true);
        t.start();
    }

    public void setActiveActivity(Activity activity) {
        this.activeActivityRef = new WeakReference<Activity>(activity);
    }

    public void setPlayerListener(PlayerCommandListener listener) {
        this.playerListenerRef = new WeakReference<PlayerCommandListener>(listener);
    }

    public void updatePlaybackTelemetry(String stateLabel, String title, long posMs, long durMs) {
        this.stateLabel = stateLabel;
        if (title != null && !title.isEmpty()) {
            this.currentTitle = title;
        }
        this.positionMs = Math.max(0L, posMs);
        this.durationMs = Math.max(0L, durMs);
    }

    public void updateTorrentTelemetry(String hash, int fileId, long speedBps, int activePeers,
                                       int totalPeers, long cacheBytes,
                                       List<TorrentApiClient.TorrentFileItem> files) {
        if (hash != null) this.activeHash = hash;
        if (fileId > 0) this.selectedFileId = fileId;
        this.downloadSpeedBps = Math.max(0L, speedBps);
        this.activePeers = Math.max(0, activePeers);
        this.totalPeers = Math.max(0, totalPeers);
        this.cacheUsedBytes = Math.max(0L, cacheBytes);
        if (files != null) {
            this.currentFiles = new ArrayList<TorrentApiClient.TorrentFileItem>(files);
        }
    }

    public void resetTelemetryIdle() {
        this.stateLabel = "空闲待命";
        this.currentTitle = "当前未在播放";
        this.activeHash = "";
        this.selectedFileId = -1;
        this.positionMs = 0L;
        this.durationMs = 0L;
        this.downloadSpeedBps = 0L;
        this.activePeers = 0;
        this.totalPeers = 0;
        this.cacheUsedBytes = 0L;
        this.currentFiles = Collections.emptyList();
    }

    /**
     * 无论是电脑 :8899 网页贴入磁力，还是电视本机点击开播，统一从这里拉起全屏 PlayerActivity
     */
    public void requestPlayFromAnyThread(final String rawUrl, final int fileIndex) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                Activity fg = activeActivityRef.get();
                Context launcher = fg != null ? fg : appContext;
                Intent intent = new Intent(launcher, PlayerActivity.class);
                intent.putExtra(PlayerActivity.EXTRA_RAW_URL, rawUrl);
                intent.putExtra(PlayerActivity.EXTRA_FILE_INDEX, fileIndex);
                if (fg == null) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                }
                launcher.startActivity(intent);
            }
        });
    }

    public void dispatchRemoteControl(final String action, final JSONObject payload) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                PlayerCommandListener listener = playerListenerRef.get();
                if ("stop".equals(action)) {
                    if (listener != null) {
                        listener.onRemoteStopAndExit();
                    } else {
                        purgeMemoryAsync(null);
                    }
                    return;
                }
                if (listener == null) return;
                if ("toggle".equals(action)) {
                    listener.onRemoteTogglePlayPause();
                } else if ("seek".equals(action)) {
                    listener.onRemoteSeekTo(payload.optLong("positionMs", 0L));
                } else if ("seekDelta".equals(action)) {
                    listener.onRemoteSeekDelta(payload.optLong("deltaMs", 0L));
                } else if ("selectFile".equals(action)) {
                    int idx = payload.optInt("index", -1);
                    if (idx > 0) listener.onRemoteSelectFile(idx);
                }
            }
        });
    }

    /**
     * 异步清空所有种子与内存池；若当前电视剩余内存低于 380MB，顺带重启子进程彻底归还物理内存页
     */
    public void purgeMemoryAsync(final Runnable onDoneMainThread) {
        resetTelemetryIdle();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                TorrentApiClient.removeAllTorrents();
                long[] mem = getSystemRamMb();
                if (mem[0] > 0 && mem[0] < 380) {
                    daemon.softRestartReclaimRam();
                }
                System.gc();
                if (onDoneMainThread != null) {
                    mainHandler.post(onDoneMainThread);
                }
            }
        }, "purge-ram");
        t.setDaemon(true);
        t.start();
    }

    public long[] getSystemRamMb() {
        try {
            ActivityManager am = (ActivityManager) appContext.getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            if (am != null) {
                am.getMemoryInfo(mi);
                return new long[]{mi.availMem / (1024L * 1024L), mi.totalMem / (1024L * 1024L)};
            }
        } catch (Exception ignored) {
        }
        return new long[]{0L, 0L};
    }

    public String buildStatusJson() {
        try {
            long[] ram = getSystemRamMb();
            JSONObject obj = new JSONObject();
            obj.put("engineReady", daemon.isReady());
            obj.put("stateLabel", stateLabel);
            obj.put("title", currentTitle);
            obj.put("hash", activeHash);
            obj.put("selectedFileId", selectedFileId);
            obj.put("positionMs", positionMs);
            obj.put("durationMs", durationMs);
            obj.put("downloadSpeedBps", downloadSpeedBps);
            obj.put("activePeers", activePeers);
            obj.put("totalPeers", totalPeers);
            obj.put("cacheUsedBytes", cacheUsedBytes);
            obj.put("cacheLimitBytes", TorrServerDaemon.RAM_CACHE_BYTES);
            obj.put("availRamMb", ram[0]);
            obj.put("totalRamMb", ram[1]);
            obj.put("connectionsLimit", daemon.getConnectionsLimit());
            obj.put("enableIpv6", daemon.isEnableIpv6());
            obj.put("forceEncrypt", daemon.isForceEncrypt());
            obj.put("uploadLimitKb", daemon.getUploadLimitKb());
            obj.put("detectedGlobalIpv6", NetworkUtils.hasGlobalIpv6());

            JSONArray arr = new JSONArray();
            List<TorrentApiClient.TorrentFileItem> snapshot = currentFiles;
            for (TorrentApiClient.TorrentFileItem f : snapshot) {
                JSONObject fObj = new JSONObject();
                fObj.put("id", f.id);
                fObj.put("name", f.displayName);
                fObj.put("length", f.length);
                arr.put(fObj);
            }
            obj.put("files", arr);
            return obj.toString();
        } catch (Exception e) {
            return "{}";
        }
    }
}
