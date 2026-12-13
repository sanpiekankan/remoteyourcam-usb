package com.remotecam.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.hardware.usb.*;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.util.Size;
import android.util.Log;

import com.remoteyourcam.usb.ptp.*;
import com.remoteyourcam.usb.ptp.model.LiveViewData;
import com.remoteyourcam.usb.ptp.model.ObjectInfo;

import java.io.*;
import java.nio.ByteBuffer;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Application-context session owner. All observable state is confined to the main thread. */
final class CameraController implements Camera.CameraListener {
    interface Observer { void onStateChanged(); void onFrame(Bitmap bitmap); }

    interface MediaLibraryCallback {
        void onStarted();
        default void onStorages(Map<Integer, String> storages, List<String> warnings) { }
        void onProgress(int loaded, int total);
        /** Incremental snapshot of everything loaded so far; posted while scanning continues. */
        default void onBatch(List<CameraMediaEntry> entries) { }
        void onLoaded(List<CameraMediaEntry> entries);
        void onError(String message);
    }

    interface ThumbnailCallback {
        void onLoaded(CameraMediaEntry entry, Bitmap bitmap);
        void onError(CameraMediaEntry entry, String message);
    }

    /** Live feed: fired the moment the camera reports (or delivers) a brand new image. */
    interface NewMediaListener {
        void onMediaAdded(CameraMediaEntry entry);
    }

    interface MediaPreviewCallback {
        void onStarted(CameraMediaEntry entry);
        void onLoaded(CameraMediaEntry entry, Bitmap bitmap, String note);
        void onError(CameraMediaEntry entry, String message);
    }

    interface DownloadCallback {
        void onStarted(int totalFiles, long totalBytes);
        void onFileStarted(int index, int totalFiles, String filename, long fileBytes, long totalBytes);
        void onFileProgress(int index, int totalFiles, String filename, long fileProgressBytes, long fileBytes,
                            long completedBytes, long totalBytes, long bytesPerSecond, String stage);
        void onCompleted(int successCount, int totalFiles, long totalBytes, List<String> errors);
        void onError(String message);
    }

    interface VideoPreviewCallback {
        void onProgress(CameraMediaEntry entry, long bytes, long total);
        /** The caller must release this pinned file, even when its preview request is stale. */
        void onLoaded(CameraMediaEntry entry, File file, long durationMillis);
        void onError(CameraMediaEntry entry, String message);
    }

    enum Status { DISCONNECTED, PERMISSION, CONNECTING, CONNECTED, ERROR }

    private static final long CAMERA_WAIT_SECONDS = 25L;
    private static final long LIVE_POLL_INTERVAL_MS = 2500L;
    /** Event-capable cameras (Eos, Nikon) get a much longer poll interval because
     *  ObjectAdded events already push new photos.  Shortening the poll cycle
     *  prevents the camera from repeatedly entering the &quot;transferring…&quot; state
     *  while the user is rating photos on the camera body. */
    private static final long LIVE_POLL_QUIET_MS = 30_000L;
    private static final int LIBRARY_CHUNK = 24;
    private static final int THUMBNAIL_CACHE_MAX = 120;
    private static final int THUMBNAIL_MAX_SIDE = 400;
    private static final String DOWNLOAD_CHANNEL_ID = "camera_downloads";
    private static final int DOWNLOAD_NOTIFICATION_ID = 3101;

    /** Lower value runs first. Preview work jumps ahead of library scanning and downloads. */
    private static final int PRIORITY_CONNECT = 0;
    private static final int PRIORITY_PREVIEW = 1;
    private static final int PRIORITY_VISIBLE_RATING = 2;
    private static final int PRIORITY_THUMBNAIL = 3;
    private static final int PRIORITY_LIBRARY = 4;
    private static final int PRIORITY_DOWNLOAD = 5;
    private static final int PRIORITY_RATING = 6;

    private final Context context;
    private final UsbManager usb;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicLong ioSequence = new AtomicLong();
    private final ThreadPoolExecutor io = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new PriorityBlockingQueue<>());
    private final String permissionAction;
    private final NotificationManager notifications;

    private volatile int generation;
    private volatile int libraryGeneration;
    private int thumbnailGeneration;
    private volatile int downloadGeneration;
    private UsbDevice selected;
    private volatile PtpCamera camera;
    private Observer observer;
    private boolean foreground;
    private boolean framePending;
    private boolean liveRequested;
    private volatile boolean closed;
    private volatile boolean downloadActive;
    private final Object videoCacheLock = new Object();
    private final Map<File, Integer> videoPins = new HashMap<>();
    private File cachedVideo;
    private String cachedVideoKey;
    private final File videoCacheDirectory;
    private final Set<Integer> receivedHandles = new HashSet<>();
    private final Set<Integer> thumbnailRequests = new HashSet<>();
    private final Set<Integer> livePublishedHandles = new LinkedHashSet<>();
    private NewMediaListener newMediaListener;
    private int capturedHandle = -1;
    private volatile Map<Integer, String> storageLabels = Collections.emptyMap();

    /** Metadata index cached for the session, so re-opening the gallery never re-reads every object. */
    private final List<CameraMediaEntry> mediaCache = new ArrayList<>();
    private final Map<Integer, CameraMediaEntry> mediaByHandle = new HashMap<>();
    /** Bounded LRU: keeps scrolling smooth without holding thousands of bitmaps. */
    private final LinkedHashMap<Integer, Bitmap> thumbnailCache = new LinkedHashMap<>(64, 0.75f, true);
    private boolean liveFeedEnabled;
    private volatile int liveFeedGeneration;
    private volatile boolean libraryScanning;

    volatile Status status = Status.DISCONNECTED;
    String message = "连接相机，开始创作";
    Bitmap frame;
    Bitmap lastPhoto;
    String lastFilename = "LSMORE-preview.jpg";
    boolean bulb;
    boolean capturePending;
    boolean focusPending;
    boolean liveTransition;
    int shotCount;

    private final BroadcastReceiver permissionReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            UsbDevice device = deviceExtra(intent);
            if (!permissionAction.equals(intent.getAction()) || !sameDevice(device, selected)
                    || status != Status.PERMISSION) return;
            if (usb.hasPermission(device)) open(device);
            else fail("USB 授权被拒绝。点击连接可重新授权。");
        }
    };

    private final BroadcastReceiver deviceReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            UsbDevice device = deviceExtra(intent);
            if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) {
                if (shouldAutoConnect(device)) {
                    message = "检测到 USB 相机，正在自动连接…";
                    notifyState();
                    connect(device);
                    return;
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(intent.getAction()) && sameDevice(device, selected)) {
                disconnect();
                message = "相机已拔出，请检查 USB 连接";
            }
            notifyState();
        }
    };

    private final Runnable captureTimeout = () -> {
        capturePending = false;
        message = "尚未收到照片事件；请检查相机存储卡和拍摄状态";
        notifyState();
    };
    private final Runnable liveTimeout = () -> {
        liveTransition = false;
        liveRequested = false;
        message = "实时取景未响应，请重连相机";
        notifyState();
    };
    private final Runnable focusTimeout = () -> {
        focusPending = false;
        message = "对焦未响应，请检查镜头 AF 开关";
        notifyState();
    };
    private final Runnable nextFrame = () -> {
        if (foreground && liveRequested && camera != null && camera.isLiveViewOpen() && !framePending) {
            framePending = true;
            camera.getLiveViewPicture(null);
        }
    };

    CameraController(Context context) {
        this.context = context.getApplicationContext();
        usb = (UsbManager) this.context.getSystemService(Context.USB_SERVICE);
        notifications = (NotificationManager) this.context.getSystemService(Context.NOTIFICATION_SERVICE);
        permissionAction = this.context.getPackageName() + ".USB_PERMISSION";
        videoCacheDirectory = new File(this.context.getCacheDir(), "camera-video");
        // Dedicated disposable cache; never traverse or delete user-selected download directories.
        File[] remnants = videoCacheDirectory.listFiles();
        if (remnants != null) for (File file : remnants) if (file.isFile()) file.delete();
        createNotificationChannel();

        IntentFilter permission = new IntentFilter(permissionAction);
        IntentFilter devices = new IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        devices.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            this.context.registerReceiver(permissionReceiver, permission, Context.RECEIVER_NOT_EXPORTED);
            this.context.registerReceiver(deviceReceiver, devices, Context.RECEIVER_EXPORTED);
        } else {
            this.context.registerReceiver(permissionReceiver, permission);
            this.context.registerReceiver(deviceReceiver, devices);
        }
    }

    void observe(Observer observer) { this.observer = observer; notifyState(); }

    void setNewMediaListener(NewMediaListener listener) { this.newMediaListener = listener; }

    boolean hasMediaCache() {
        synchronized (mediaCache) { return !mediaCache.isEmpty(); }
    }

    void clearMediaCache() {
        synchronized (mediaCache) {
            mediaCache.clear();
            mediaByHandle.clear();
        }
        synchronized (thumbnailCache) { thumbnailCache.clear(); }
    }

    /** Starts / stops the live feed poller used while the gallery is on screen. */
    void setLiveFeed(boolean enabled) {
        if (liveFeedEnabled == enabled) return;
        liveFeedEnabled = enabled;
        ++liveFeedGeneration;
        main.removeCallbacks(livePoll);
        if (enabled) main.postDelayed(livePoll, hasEventCamera() ? LIVE_POLL_QUIET_MS : LIVE_POLL_INTERVAL_MS);
    }

    private boolean hasEventCamera() {
        return camera instanceof com.remoteyourcam.usb.ptp.EosCamera
                || camera instanceof com.remoteyourcam.usb.ptp.NikonCamera;
    }

    /**
     * Live feed poll. Cameras differ wildly in whether they emit ObjectAdded events, so the
     * reliable path is to ask for the handle list periodically and diff it against the cache.
     * Eos / Nikon cameras receive a quiet poll interval so the user can operate the camera
     * body (e.g. rate photos) without the poll constantly re-entering the &quot;transferring…&quot;
     * state.
     */
    private final Runnable livePoll = new Runnable() {
        @Override public void run() {
            if (!liveFeedEnabled || closed || !connected()) return;
            long next = hasEventCamera() ? LIVE_POLL_QUIET_MS : LIVE_POLL_INTERVAL_MS;
            // Never race an in-flight scan: both would publish the same handles.
            if (downloadActive || libraryScanning) { main.postDelayed(this, next); return; }
            int poll = liveFeedGeneration;
            submitIo(PRIORITY_LIBRARY, () -> {
                try {
                    if (poll != liveFeedGeneration || libraryScanning) return;
                    StorageIndex index = readStorageIndex();
                    if (!index.warnings.isEmpty()) Log.w("CameraController", String.join("；", index.warnings));
                    List<HandleRef> candidates;
                    synchronized (mediaCache) {
                        candidates = liveCandidates(index.handles, mediaByHandle, 64);
                    }
                    for (HandleRef ref : candidates) {
                        if (poll != liveFeedGeneration || libraryScanning) break;
                        publishObject(ref);
                    }
                } catch (Exception error) {
                    Log.w("CameraController", "无法轮询存储卡，将稍后重试", error);
                } finally {
                    post(() -> {
                        if (poll == liveFeedGeneration) main.postDelayed(this, next);
                    });
                }
            });
        }
    };

    /** Reads one object's metadata, caches it and pushes it to the live feed. */
    private void publishObject(HandleRef ref) {
        final int session = generation;
        try {
            if (!connected() || camera == null) return;
            CameraMediaEntry previous;
            synchronized (mediaCache) { previous = mediaByHandle.get(ref.handle); }
            if (previous != null && (previous.hasKnownStorage() || !CameraMediaEntry.isKnownStorageId(ref.storageId))) return;
            CameraMediaEntry entry = previous == null ? readMediaInfo(ref) : ref.reconcile(previous);
            if (entry == null || (!entry.video && !isImageObject(entry))) return;
            synchronized (mediaCache) {
                if (session != generation) return;
                mediaByHandle.put(entry.handle, entry);
                if (previous != null) mediaCache.remove(previous);
                mediaCache.add(entry);
            }
            post(() -> {
                if (session == generation && newMediaListener != null) newMediaListener.onMediaAdded(entry);
            });
        } catch (Exception error) {
            Log.w("CameraController", "无法读取直播媒体 " + ref.handle, error);
        }
    }

    /** Reuses the bitmap that arrived with the capture event so a new photo shows instantly. */
    boolean applyCapturedThumbnail(CameraMediaEntry entry) {
        if (entry == null || lastPhoto == null || lastPhoto.isRecycled() || capturedHandle != entry.handle) return false;
        entry.thumbnail = prepareThumbnail(lastPhoto);
        cacheThumbnail(entry.handle, entry.thumbnail);
        return entry.thumbnail != null;
    }

    /** Reads the metadata of a freshly created object and pushes it to the live feed. */
    private void publishNewObject(int handle) {
        if (handle <= 0) return;
        synchronized (livePublishedHandles) {
            if (!livePublishedHandles.add(handle)) return;
            if (livePublishedHandles.size() > 512) {
                Integer first = livePublishedHandles.iterator().next();
                livePublishedHandles.remove(first);
            }
        }
        final int session = generation;
        submitIo(PRIORITY_PREVIEW, () -> {
            if (session == generation && !libraryScanning)
                publishObject(new HandleRef(handle, CameraMediaEntry.UNKNOWN_STORAGE_ID, "相机存储"));
        });
    }
    Camera camera() { return camera; }
    boolean connected() { return status == Status.CONNECTED && camera != null && camera.isSessionOpen(); }
    boolean live() { return liveRequested; }
    boolean hasBackgroundWork() { return downloadActive; }

    List<UsbDevice> devices() {
        List<UsbDevice> result = new ArrayList<>();
        for (UsbDevice device : usb.getDeviceList().values()) {
            if ((device.getVendorId() == PtpConstants.CanonVendorId || device.getVendorId() == PtpConstants.NikonVendorId)
                    && findInterface(device) != null) result.add(device);
        }
        result.sort(Comparator.comparing(UsbDevice::getDeviceName));
        return result;
    }

    void connect(UsbDevice device) {
        if (closed || device == null) return;
        disconnect();
        selected = device;
        if (usb.hasPermission(device)) { open(device); return; }
        status = Status.PERMISSION;
        message = "请在系统弹窗中允许访问 USB 相机";
        notifyState();
        PendingIntent permission = PendingIntent.getBroadcast(context, ++generation,
                new Intent(permissionAction).setPackage(context.getPackageName()),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        try { usb.requestPermission(device, permission); }
        catch (RuntimeException e) { fail("无法请求 USB 授权：" + e.getMessage()); }
    }

    private void open(UsbDevice device) {
        status = Status.CONNECTING;
        message = "正在打开 PTP 会话…";
        notifyState();
        int token = ++generation;
        submitIo(PRIORITY_CONNECT, () -> {
            UsbDeviceConnection connection = null;
            try {
                UsbInterface intf = findInterface(device);
                if (intf == null) throw new IllegalStateException("未找到 PTP 接口");
                connection = usb.openDevice(device);
                if (connection == null) throw new IllegalStateException("设备已拔出或没有 USB 权限");
                if (!connection.claimInterface(intf, true)) throw new IllegalStateException("USB 接口被其他应用占用");
                UsbDeviceConnection opened = connection;
                main.post(() -> {
                    if (closed || token != generation) { opened.close(); return; }
                    UsbEndpoint in = endpoint(intf, UsbConstants.USB_DIR_IN);
                    UsbEndpoint out = endpoint(intf, UsbConstants.USB_DIR_OUT);
                    PtpUsbConnection transport = new PtpUsbConnection(opened, in, out, device.getVendorId(), device.getProductId());
                    camera = device.getVendorId() == PtpConstants.CanonVendorId
                            ? new EosCamera(transport, this, null) : new NikonCamera(transport, this, null);
                    camera.setCapturedPictureSampleSize(2);
                });
            } catch (RuntimeException e) {
                if (connection != null) connection.close();
                main.post(() -> { if (!closed && token == generation) fail("连接失败：" + e.getMessage()); });
            }
        });
    }

    void setForeground(boolean foreground) {
        this.foreground = foreground;
        if (!foreground) {
            main.removeCallbacks(nextFrame);
            framePending = false;
            if (liveRequested && camera != null && camera.isLiveViewOpen()) camera.setLiveView(false);
            return;
        }
        if (liveRequested && camera != null && !camera.isLiveViewOpen() && !liveTransition) {
            liveTransition = true;
            camera.setLiveView(true);
            main.postDelayed(liveTimeout, 10000);
            notifyState();
        } else if (liveRequested && camera != null && camera.isLiveViewOpen() && !framePending) {
            main.post(nextFrame);
        }
    }

    void toggleLive() {
        if (!connected() || !camera.isLiveViewSupported() || liveTransition) return;
        liveRequested = !liveRequested;
        framePending = false;
        liveTransition = true;
        main.removeCallbacks(nextFrame);
        camera.setLiveView(liveRequested);
        main.postDelayed(liveTimeout, 10000);
        notifyState();
    }

    void capture() {
        if (!connected() || liveTransition || (capturePending && !bulb)) return;
        if (!bulb) {
            capturePending = true;
            main.postDelayed(captureTimeout, 15000);
        }
        camera.capture();
        message = bulb ? "正在结束 B 门曝光…" : "拍摄命令已发送…";
        notifyState();
    }

    void focus() {
        if (!connected() || !camera.isAutoFocusSupported() || focusPending) return;
        focusPending = true;
        main.postDelayed(focusTimeout, 10000);
        camera.focus();
        notifyState();
    }

    void focusAt(float x, float y) {
        if (connected() && liveRequested && camera.isLiveViewAfAreaSupported()) camera.setLiveViewAfArea(x, y);
    }

    void loadMediaLibrary(MediaLibraryCallback callback) {
        loadMediaLibrary(callback, false);
    }

    /** @param forceFull true = re-read every object even when a cached index already exists. */
    void loadMediaLibrary(MediaLibraryCallback callback, boolean forceFull) {
        if (!connected() || camera == null) {
            post(() -> callback.onError("请先连接相机"));
            return;
        }
        if (forceFull) clearMediaCache();
        else synchronized (mediaCache) {
            for (CameraMediaEntry entry : mediaCache) {
                entry.photoRating = null;
                entry.previewRating = null;
            }
        }
        final int token = ++libraryGeneration;
        libraryScanning = true;
        submitIo(PRIORITY_LIBRARY, () -> {
            if (!validLibraryToken(token)) return;
            postLibrary(token, callback::onStarted);
            try {
                StorageIndex index = readStorageIndex();
                if (!validLibraryToken(token)) return;
                postLibrary(token, () -> callback.onStorages(index.storages, index.warnings));
                List<CameraMediaEntry> kept = new ArrayList<>();
                List<HandleRef> missing = new ArrayList<>();
                synchronized (mediaCache) {
                    for (HandleRef ref : index.handles) {
                        CameraMediaEntry cached = mediaByHandle.get(ref.handle);
                        CameraMediaEntry entry = cached == null ? null : ref.reconcile(cached);
                        if (entry == null) missing.add(ref);
                        else kept.add(entry);
                    }
                }
                if (missing.isEmpty()) {
                    kept.sort(sortByNewest());
                    synchronized (mediaCache) { setMediaCacheLocked(kept); }
                    libraryScanning = false;
                    postLibrary(token, () -> callback.onLoaded(new ArrayList<>(kept)));
                    return;
                }
                readMetadataChunks(token, missing, kept, callback);
            } catch (Exception e) {
                if (!validLibraryToken(token)) return;
                libraryScanning = false;
                postLibrary(token, () -> callback.onError(e.getMessage() == null ? "读取相机照片失败" : e.getMessage()));
            }
        });
    }

    /**
     * Reads metadata for {@code refs} in small chunks queued at library priority so thumbnail /
     * preview requests (PRIORITY_PREVIEW) interleave between chunks: the grid fills in live.
     */
    private void readMetadataChunks(int token, List<HandleRef> refs, List<CameraMediaEntry> base,
                                    MediaLibraryCallback callback) {
        final int total = refs.size();
        final List<CameraMediaEntry> accumulated = Collections.synchronizedList(new ArrayList<>(base));
        final AtomicBoolean failed = new AtomicBoolean(false);
        for (int start = 0; start < total; start += LIBRARY_CHUNK) {
            final int from = start;
            final int to = Math.min(total, start + LIBRARY_CHUNK);
            final boolean lastChunk = to == total;
            submitIo(PRIORITY_LIBRARY, () -> {
                if (failed.get() || !validLibraryToken(token)) return;
                try {
                    List<CameraMediaEntry> batch = new ArrayList<>();
                    for (int i = from; i < to; i++) {
                        if (!validLibraryToken(token)) return;
                        CameraMediaEntry item = readMediaInfo(refs.get(i));
                        if (item != null && (item.video || isImageObject(item))) batch.add(item);
                        final int loaded = i + 1;
                        postLibrary(token, () -> callback.onProgress(loaded, total));
                    }
                    accumulated.addAll(batch);
                    List<CameraMediaEntry> snapshot = new ArrayList<>(accumulated);
                    postLibrary(token, () -> callback.onBatch(snapshot));
                    if (lastChunk) {
                        accumulated.sort(sortByNewest());
                        if (!validLibraryToken(token)) return;
                        synchronized (mediaCache) { setMediaCacheLocked(new ArrayList<>(accumulated)); }
                        libraryScanning = false;
                        postLibrary(token, () -> callback.onLoaded(new ArrayList<>(accumulated)));
                    }
                } catch (Exception e) {
                    if (failed.compareAndSet(false, true) && validLibraryToken(token)) {
                        libraryScanning = false;
                        postLibrary(token, () -> callback.onError(e.getMessage() == null ? "读取相机照片失败" : e.getMessage()));
                    }
                }
            });
        }
        if (total == 0) {
            accumulated.sort(sortByNewest());
            synchronized (mediaCache) { setMediaCacheLocked(new ArrayList<>(accumulated)); }
            libraryScanning = false;
            postLibrary(token, () -> callback.onLoaded(new ArrayList<>(accumulated)));
        }
    }

    private void postLibrary(int token, Runnable callback) {
        post(() -> { if (validLibraryToken(token)) callback.run(); });
    }

    private static Comparator<CameraMediaEntry> sortByNewest() {
        return Comparator
                .comparing((CameraMediaEntry entry) -> entry.captureDateTime(), Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparingInt(entry -> -entry.handle);
    }

    private void setMediaCacheLocked(List<CameraMediaEntry> entries) {
        mediaCache.clear();
        mediaByHandle.clear();
        for (CameraMediaEntry entry : entries) {
            mediaCache.add(entry);
            mediaByHandle.put(entry.handle, entry);
        }
    }

    boolean canReadPhotoRatings() {
        PtpCamera active = camera;
        return active != null && connected() && active.supportsObjectPrefix();
    }

    void loadPhotoRatings(List<CameraMediaEntry> batch, boolean visible, BooleanSupplier cancelled,
                          Consumer<String> callback) {
        readNextPhotoRating(batch.iterator(), generation, camera,
                visible ? PRIORITY_VISIBLE_RATING : PRIORITY_RATING, cancelled, callback);
    }

    private void readNextPhotoRating(Iterator<CameraMediaEntry> batch, int session, PtpCamera active,
                                     int priority, BooleanSupplier cancelled, Consumer<String> callback) {
        submitIo(priority, () -> {
            if (cancelled.getAsBoolean() || session != generation) return;
            String error = null;
            try {
                if (active == null || !active.supportsObjectPrefix())
                    throw new IOException("当前相机不支持分段读取照片星标");
                while (batch.hasNext()) {
                    CameraMediaEntry entry = batch.next();
                    if (!entry.needsOriginalRating()) continue;
                    PhotoRating.RangeReader reader = (offset, length) -> {
                        if (cancelled.getAsBoolean() || session != generation) throw new IOException("星标读取已取消");
                        return readPhotoRange(active, entry.handle, offset, length);
                    };
                    int rating;
                    try {
                        rating = PhotoRating.readRemote(entry.sizeBytes,
                                "jpg".equals(entry.extension) || "jpeg".equals(entry.extension), reader);
                    } catch (IOException unavailable) {
                        if (cancelled.getAsBoolean() || session != generation) return;
                        Log.w("CameraController", "无法读取照片 " + entry.handle + " 的星标", unavailable);
                        rating = PhotoRating.UNKNOWN;
                    }
                    synchronized (mediaCache) {
                        if (cancelled.getAsBoolean() || session != generation) return;
                        entry.photoRating = rating;
                    }
                    // Yield the camera worker to thumbnail and large-preview requests between reads.
                    if (batch.hasNext()) {
                        if (!closed && !cancelled.getAsBoolean() && session == generation)
                            readNextPhotoRating(batch, session, active, priority, cancelled, callback);
                        return;
                    }
                }
            } catch (IOException | IllegalStateException failure) {
                Log.w("CameraController", "读取照片星标失败", failure);
                error = "星标读取中断，请刷新后重试：" + failure.getMessage();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                error = "星标读取已中断，请刷新后重试";
            }
            String message = error;
            post(() -> {
                if (session == generation && !cancelled.getAsBoolean()) callback.accept(message);
            });
        });
    }

    private byte[] readPhotoRange(PtpCamera active, int handle, long offset, int length)
            throws IOException, InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<byte[]> bytes = new AtomicReference<>();
        AtomicReference<IOException> failure = new AtomicReference<>();
        active.retrieveObjectRange(handle, offset, length, (prefix, cause) -> {
            bytes.set(prefix);
            failure.set(cause);
            latch.countDown();
        });
        if (!latch.await(CAMERA_WAIT_SECONDS, TimeUnit.SECONDS))
            throw new IllegalStateException("读取照片星标超时");
        if (failure.get() != null) throw failure.get();
        return bytes.get();
    }

    void loadThumbnail(CameraMediaEntry entry, ThumbnailCallback callback) {
        if (entry == null) return;
        if (entry.thumbnail != null && !entry.thumbnail.isRecycled()) {
            cacheThumbnail(entry.handle, entry.thumbnail);
            post(() -> callback.onLoaded(entry, entry.thumbnail));
            return;
        }
        Bitmap cached = cachedThumbnail(entry.handle);
        if (cached != null) {
            entry.thumbnail = cached;
            post(() -> callback.onLoaded(entry, cached));
            return;
        }
        synchronized (thumbnailRequests) {
            if (!thumbnailRequests.add(entry.handle)) return;
        }
        int session = generation;
        int scan = libraryGeneration;
        submitIo(PRIORITY_THUMBNAIL, () -> {
            try {
                if (session != generation) return;
                ThumbnailData result = retrieveThumbnailSync(entry.handle);
                if (session != generation) return;
                if (!entry.video && result.metadata != null) {
                    int rating = PhotoRating.read(result.metadata);
                    synchronized (mediaCache) {
                        if (session != generation) return;
                        if (scan == libraryGeneration && rating != PhotoRating.UNKNOWN) entry.previewRating = rating;
                    }
                }
                Bitmap thumb = result.bitmap;
                if (thumb == null) throw new IllegalStateException("相机未返回缩略图");
                entry.thumbnail = prepareThumbnail(thumb);
                cacheThumbnail(entry.handle, entry.thumbnail);
                post(() -> { if (session == generation) callback.onLoaded(entry, entry.thumbnail); });
            } catch (Exception e) {
                post(() -> {
                    if (session == generation) callback.onError(entry, e.getMessage() == null ? "缩略图读取失败" : e.getMessage());
                });
            } finally {
                synchronized (thumbnailRequests) { thumbnailRequests.remove(entry.handle); }
            }
        });
    }

    void loadLargePreview(CameraMediaEntry entry, Size target, MediaPreviewCallback callback) {
        if (entry == null) return;
        if (entry.video) {
            post(() -> callback.onError(entry, "视频请使用播放按钮"));
            return;
        }
        if (!connected() || camera == null) {
            post(() -> callback.onError(entry, "相机未连接"));
            return;
        }
        int session = generation;
        int scan = libraryGeneration;
        submitIo(PRIORITY_PREVIEW, () -> {
            if (session != generation) return;
            post(() -> callback.onStarted(entry));
            try {
                DownloadedObject object = retrieveObjectSync(entry.handle, null);
                if (object == null || object.data == null) throw new IllegalStateException("无法读取相机原始文件");
                int rating = PhotoRating.readWithEmbeddedPreview(object.data, object.data.length, null);
                synchronized (mediaCache) {
                    if (session != generation) return;
                    if (scan == libraryGeneration) entry.photoRating = rating;
                }
                Bitmap bitmap = decodePreviewBitmap(entry, object.data, target);
                if (bitmap == null && entry.thumbnail != null) {
                    post(() -> callback.onLoaded(entry, entry.thumbnail, "RAW 文件无法直接解码，已显示内嵌预览"));
                    return;
                }
                if (bitmap == null) throw new IllegalStateException("无法解码图片预览");
                String note = entry.raw ? "RAW 文件显示的是相机内嵌预览；下载后可在专业应用查看原始数据" : "已加载高质量预览";
                post(() -> callback.onLoaded(entry, bitmap, note));
            } catch (Exception e) {
                post(() -> callback.onError(entry, e.getMessage() == null ? "加载原图失败" : e.getMessage()));
            }
        });
    }

    void loadVideoPreview(CameraMediaEntry entry, AtomicBoolean cancelled, VideoPreviewCallback callback) {
        final int session = generation;
        submitIo(PRIORITY_PREVIEW, () -> {
            File temporary = null;
            File ready = null;
            boolean pinned = false;
            try {
                if (!entry.video) throw new IOException("该文件不是视频");
                BooleanSupplier stopped = () -> cancelled.get() || session != generation || closed;
                if (stopped.getAsBoolean()) return;
                synchronized (videoCacheLock) {
                    if (videoCacheKey(entry, session).equals(cachedVideoKey)
                            && cachedVideo != null && cachedVideo.isFile()) ready = cachedVideo;
                }
                if (ready == null) {
                    requireCamera();
                    if (!videoCacheDirectory.isDirectory() && !videoCacheDirectory.mkdirs())
                        throw new IOException("无法创建视频缓存目录");
                    if (videoCacheDirectory.getUsableSpace() < entry.sizeBytes + 16 * 1024 * 1024L)
                        throw new IOException("手机空间不足，无法缓存视频");
                    temporary = File.createTempFile("video-", ".part", videoCacheDirectory);
                    long[] lastUi = {0L};
                    try (OutputStream output = new BufferedOutputStream(new FileOutputStream(temporary), 64 * 1024)) {
                        retrieveStreamSync(entry, output, (handle, bytes, total) -> {
                            long now = System.nanoTime();
                            if (!stopped.getAsBoolean() && (bytes == total || now - lastUi[0] >= 150_000_000L)) {
                                lastUi[0] = now;
                                post(() -> callback.onProgress(entry, bytes, total));
                            }
                        }, stopped);
                    }
                    if (stopped.getAsBoolean()) return;
                    String ext = entry.extension.isEmpty() ? "video" : entry.extension;
                    ready = new File(videoCacheDirectory, temporary.getName().replace(".part", "." + ext));
                    if (!temporary.renameTo(ready)) throw new IOException("无法完成视频缓存");
                    temporary = null;
                    synchronized (videoCacheLock) {
                        File previous = cachedVideo;
                        cachedVideo = ready;
                        cachedVideoKey = videoCacheKey(entry, session);
                        if (previous != null && !videoPins.containsKey(previous)) previous.delete();
                    }
                }
                if (stopped.getAsBoolean()) return;
                long duration = 0;
                try (MediaMetadataRetriever metadata = new MediaMetadataRetriever()) {
                    metadata.setDataSource(ready.getAbsolutePath());
                    String value = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                    if (value != null) duration = Long.parseLong(value);
                    Bitmap frame = metadata.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 512, 512);
                    if (frame != null) entry.thumbnail = prepareThumbnail(frame);
                } catch (Exception ignored) {
                    // Unsupported metadata / codec does not prevent caching or downloading the original.
                }
                if (stopped.getAsBoolean()) return;
                synchronized (videoCacheLock) {
                    videoPins.merge(ready, 1, Integer::sum);
                    pinned = true;
                }
                File result = ready;
                long finalDuration = duration;
                post(() -> {
                    if (cancelled.get() || session != generation || closed) releaseVideo(result);
                    else callback.onLoaded(entry, result, finalDuration);
                });
            } catch (Exception e) {
                if (!cancelled.get()) post(() -> callback.onError(entry,
                        e.getMessage() == null ? "视频读取失败" : e.getMessage()));
            } finally {
                if (temporary != null) temporary.delete();
                // Completed files belong to the cache; pinned files belong to the preview callback.
                if (!pinned && ready != null) {
                    synchronized (videoCacheLock) {
                        if (!ready.equals(cachedVideo) && !videoPins.containsKey(ready)) ready.delete();
                    }
                }
            }
        });
    }

    void releaseVideo(File file) {
        if (file == null) return;
        synchronized (videoCacheLock) {
            int remaining = videoPins.getOrDefault(file, 0) - 1;
            if (remaining > 0) videoPins.put(file, remaining);
            else {
                videoPins.remove(file);
                if (!file.equals(cachedVideo) || closed) file.delete();
            }
        }
    }

    private String videoCacheKey(CameraMediaEntry entry, int session) {
        return session + ":" + entry.storageId + ":" + entry.handle + ":" + entry.sizeBytes
                + ":" + entry.modificationDate;
    }

    private long retrieveStreamSync(CameraMediaEntry entry, OutputStream output,
                                    Camera.TransferProgressListener progress, BooleanSupplier cancelled) throws Exception {
        PtpCamera active = requireCamera();
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Exception> error = new AtomicReference<>();
        AtomicLong bytes = new AtomicLong();
        AtomicLong lastProgress = new AtomicLong(System.nanoTime());
        AtomicBoolean abort = new AtomicBoolean();
        Object outputLock = new Object();
        // On disconnect/timeout the USB worker can still be finishing a filesystem write.
        // Gate all writes so returning from this method makes caller-owned stream cleanup safe.
        OutputStream guardedOutput = new OutputStream() {
            @Override public void write(int value) throws IOException {
                synchronized (outputLock) {
                    if (abort.get()) throw new IOException("传输已中止");
                    output.write(value);
                }
            }
            @Override public void write(byte[] data, int offset, int count) throws IOException {
                synchronized (outputLock) {
                    if (abort.get()) throw new IOException("传输已中止");
                    output.write(data, offset, count);
                }
            }
            @Override public void flush() throws IOException {
                synchronized (outputLock) {
                    if (abort.get()) throw new IOException("传输已中止");
                    output.flush();
                }
            }
        };
        active.retrieveObjectStream((handle, info, count, failure) -> {
            bytes.set(count);
            error.set(failure);
            latch.countDown();
        }, entry.handle, guardedOutput, (handle, count, total) -> {
            lastProgress.set(System.nanoTime());
            if (progress != null) progress.onTransferProgress(handle, count, total);
        }, () -> abort.get() || cancelled.getAsBoolean());
        // USB bulk reads have their own 30s no-progress timeout. Allow response/queue overhead.
        try {
            while (!latch.await(1, TimeUnit.SECONDS)) {
                if (!active.isSessionOpen() || System.nanoTime() - lastProgress.get() > 60_000_000_000L) {
                    post(() -> { if (camera == active) fail("媒体传输中断或长时间无进展，请重新连接相机"); });
                    throw new IOException("媒体传输中断或长时间无进展，请重新连接相机");
                }
            }
        } finally {
            if (latch.getCount() != 0) {
                abort.set(true);
                active.shutdownHard();
                synchronized (outputLock) { /* Wait for the last in-flight write; future writes are rejected. */ }
            }
        }
        if (error.get() != null) throw error.get();
        if (cancelled.getAsBoolean()) throw new IOException("读取已取消");
        return bytes.get();
    }

    void downloadMedia(Uri treeUri, List<CameraMediaEntry> entries, DownloadCallback callback) {
        if (treeUri == null) {
            post(() -> callback.onError("请先选择下载目录"));
            return;
        }
        if (!connected() || camera == null) {
            post(() -> callback.onError("相机未连接"));
            return;
        }
        if (entries == null || entries.isEmpty()) {
            post(() -> callback.onError("请先选择要下载的媒体"));
            return;
        }
        final int token = ++downloadGeneration;
        downloadActive = true;
        long totalBytes = 0L;
        for (CameraMediaEntry entry : entries) totalBytes += Math.max(0, entry.sizeBytes);
        final long finalTotalBytes = totalBytes;
        final int session = generation;
        submitIo(PRIORITY_DOWNLOAD, () -> {
            if (token != downloadGeneration) return;
            updateDownloadNotification("准备下载", "共 " + entries.size() + " 个文件");
            postDownload(token, () -> callback.onStarted(entries.size(), finalTotalBytes));
            int successCount = 0;
            long completedBytes = 0L;
            List<String> errors = new ArrayList<>();
            ContentResolver resolver = context.getContentResolver();
            try {
                Uri parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri));
                for (int i = 0; i < entries.size(); i++) {
                    if (token != downloadGeneration || !connected() || camera == null) return;
                    CameraMediaEntry entry = entries.get(i);
                    String displayName = displayName(entry);
                    final int index = i + 1;
                    postDownload(token, () -> callback.onFileStarted(index, entries.size(), displayName, Math.max(0, entry.sizeBytes), finalTotalBytes));
                    long fileBytes = Math.max(0, entry.sizeBytes);
                    long completedBeforeFile = completedBytes;
                    long[] throughput = {System.nanoTime(), 0L};
                    long[] lastUi = {0L};
                    Uri fileUri = null;
                    File cached = null;

                    try {
                        String fileName = sanitizeFilename(entry.filename, entry.handle, entry.extension);
                        fileUri = DocumentsContract.createDocument(resolver, parent, mimeTypeFor(entry), fileName);
                        if (fileUri == null) throw new IllegalStateException("无法在下载目录中创建文件");
                        synchronized (videoCacheLock) {
                            if (entry.video && videoCacheKey(entry, session).equals(cachedVideoKey)
                                    && cachedVideo != null && cachedVideo.isFile()) {
                                cached = cachedVideo;
                                videoPins.merge(cached, 1, Integer::sum);
                            }
                        }
                        final String stage = cached == null ? "从相机读取并保存" : "从缓存保存到手机";
                        BooleanSupplier stopped = () -> token != downloadGeneration || session != generation || closed;
                        Camera.TransferProgressListener progress = (handle, bytes, total) -> {
                            long now = System.nanoTime();
                            if (stopped.getAsBoolean() || (bytes != total && now - lastUi[0] < 150_000_000L)) return;
                            lastUi[0] = now;
                            long bps = speed(throughput, bytes);
                            postDownload(token, () -> callback.onFileProgress(index, entries.size(), fileName,
                                    bytes, total, completedBeforeFile + bytes, finalTotalBytes, bps, stage));
                            updateDownloadNotification("下载中", fileName + " · " + percent(bytes, total));
                        };
                        long written;
                        try (OutputStream raw = resolver.openOutputStream(fileUri, "w")) {
                            if (raw == null) throw new IOException("无法写入目标文件");
                            try (OutputStream output = new BufferedOutputStream(raw, 64 * 1024)) {
                                if (cached == null) written = retrieveStreamSync(entry, output, progress, stopped);
                                else {
                                    written = 0L;
                                    try (InputStream input = new BufferedInputStream(new FileInputStream(cached))) {
                                        byte[] buffer = new byte[64 * 1024];
                                        int count;
                                        while ((count = input.read(buffer)) != -1) {
                                            if (stopped.getAsBoolean()) throw new IOException("下载已取消");
                                            output.write(buffer, 0, count);
                                            written += count;
                                            progress.onTransferProgress(entry.handle, written, cached.length());
                                        }
                                    }
                                    output.flush();
                                }
                                if (stopped.getAsBoolean()) throw new IOException("下载已取消");
                            }
                        }
                        completedBytes += written;
                        successCount++;
                        fileUri = null; // Only complete files survive cleanup.
                    } catch (Exception e) {
                        errors.add(displayName + "： " + (e.getMessage() == null ? "下载失败" : e.getMessage()));
                        long failedOverall = completedBeforeFile;
                        postDownload(token, () -> callback.onFileProgress(index, entries.size(), displayName,
                                0, fileBytes, failedOverall, finalTotalBytes, 0, "下载失败"));
                    } finally {
                        if (cached != null) releaseVideo(cached);
                        if (fileUri != null) {
                            try {
                                if (!DocumentsContract.deleteDocument(resolver, fileUri))
                                    errors.add(displayName + "：未完成文件清理失败");
                            } catch (Exception e) {
                                errors.add(displayName + "：未完成文件清理失败");
                            }
                        }
                    }
                }
            } catch (Exception e) {
                errors.add(e.getMessage() == null ? "下载目录不可用" : e.getMessage());
            } finally {
                if (token == downloadGeneration) {
                    downloadActive = false;
                    cancelDownloadNotification();
                }
            }

            int finalSuccess = successCount;
            long finalCompletedBytes = completedBytes;
            postDownload(token, () -> callback.onCompleted(finalSuccess, entries.size(), finalCompletedBytes, errors));
        });
    }

    private void postDownload(int token, Runnable callback) {
        post(() -> { if (token == downloadGeneration) callback.run(); });
    }

    /** Stops saving immediately; the worker drains the current PTP transaction before reusing USB. */
    void cancelDownloads() {
        ++downloadGeneration;
        downloadActive = false;
        cancelDownloadNotification();
    }

    void disconnect() {
        ++generation;
        ++libraryGeneration;
        ++thumbnailGeneration;
        ++downloadGeneration;
        main.removeCallbacks(captureTimeout);
        main.removeCallbacks(focusTimeout);
        main.removeCallbacks(liveTimeout);
        main.removeCallbacks(nextFrame);
        if (camera != null) {
            PtpCamera previous = camera;
            previous.setListener(null);
            previous.shutdown();
            main.postDelayed(previous::shutdownHard, 2000);
            camera = null;
        }
        selected = null;
        frame = null;
        liveRequested = false;
        framePending = false;
        liveTransition = false;
        capturePending = false;
        focusPending = false;
        bulb = false;
        receivedHandles.clear();
        thumbnailRequests.clear();
        livePublishedHandles.clear();
        setLiveFeed(false);
        libraryScanning = false;
        clearMediaCache();
        storageLabels = Collections.emptyMap();
        capturedHandle = -1;
        status = Status.DISCONNECTED;
        message = "连接相机，开始创作";
        downloadActive = false;
        synchronized (videoCacheLock) {
            if (cachedVideo != null && !videoPins.containsKey(cachedVideo)) cachedVideo.delete();
            cachedVideo = null;
            cachedVideoKey = null;
        }
        cancelDownloadNotification();
        notifyState();
    }

    void close() {
        closed = true;
        disconnect();
        observer = null;
        context.unregisterReceiver(permissionReceiver);
        context.unregisterReceiver(deviceReceiver);
        io.shutdown();
    }

    private LinkedHashMap<Integer, String> readStorages(List<String> warnings) throws Exception {
        PtpCamera active = requireCamera();
        int session = generation;
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> error = new AtomicReference<>();
        LinkedHashMap<Integer, String> storages = new LinkedHashMap<>();
        active.retrieveStorages(new Camera.StorageInfoListener() {
            @Override public void onStorageFound(int handle, String label) { storages.put(handle, label); }
            @Override public void onAllStoragesFound() { latch.countDown(); }
            @Override public void onImageHandlesRetrieved(int[] handles) { }
            @Override public void onStorageError(String message) { error.set(message); }
            @Override public void onStorageError(int id, String message) { warnings.add(message); }
        });
        await(latch, "读取相机存储信息超时");
        if (error.get() != null) throw new IOException("读取存储卡失败：" + error.get());
        if (session != generation || active != camera) throw new IOException("相机连接已变更，请重新读取存储卡");
        return storages;
    }

    private int[] readHandles(int storageId) throws Exception {
        PtpCamera active = requireCamera();
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<int[]> handles = new AtomicReference<>(new int[0]);
        AtomicReference<String> error = new AtomicReference<>();
        active.retrieveImageHandles(new Camera.StorageInfoListener() {
            @Override public void onStorageFound(int handle, String label) { }
            @Override public void onAllStoragesFound() { }
            @Override public void onImageHandlesRetrieved(int[] values) {
                handles.set(values == null ? new int[0] : values);
                latch.countDown();
            }
            @Override public void onStorageError(String message) { error.set(message); }
        }, storageId, 0);
        await(latch, "读取照片列表超时");
        if (error.get() != null) throw new IOException("读取存储卡媒体失败：" + error.get());
        return handles.get();
    }

    private StorageIndex readStorageIndex() throws Exception {
        int session = generation;
        List<String> warnings = new ArrayList<>();
        Map<Integer, String> discovered = readStorages(warnings);
        Map<Integer, String> readable = new LinkedHashMap<>();
        List<HandleRef> refs = new ArrayList<>();
        for (Map.Entry<Integer, String> entry : discovered.entrySet()) {
            if (session != generation) throw new IOException("相机连接已变更，请重新读取存储卡");
            int[] values;
            try {
                values = readHandles(entry.getKey());
            } catch (IOException error) {
                warnings.add(entry.getValue() + "：" + error.getMessage());
                continue;
            }
            readable.put(entry.getKey(), entry.getValue());
            Arrays.sort(values);
            for (int i = values.length - 1; i >= 0; i--) refs.add(new HandleRef(values[i], entry.getKey(), entry.getValue()));
        }
        if (session != generation) throw new IOException("相机连接已变更，请重新读取存储卡");
        storageLabels = Collections.unmodifiableMap(readable);
        return new StorageIndex(storageLabels, refs, warnings);
    }

    static List<HandleRef> liveCandidates(List<HandleRef> refs, Map<Integer, CameraMediaEntry> known, int limit) {
        Map<Integer, ArrayDeque<HandleRef>> byCard = new LinkedHashMap<>();
        for (HandleRef ref : refs) {
            CameraMediaEntry cached = known.get(ref.handle);
            if (cached == null || !cached.hasKnownStorage()) {
                ArrayDeque<HandleRef> card = byCard.computeIfAbsent(ref.storageId, ignored -> new ArrayDeque<>());
                if (card.size() < limit) card.addLast(ref);
            }
        }
        List<HandleRef> candidates = new ArrayList<>();
        while (!byCard.isEmpty() && candidates.size() < limit) {
            Iterator<ArrayDeque<HandleRef>> cards = byCard.values().iterator();
            while (cards.hasNext() && candidates.size() < limit) {
                ArrayDeque<HandleRef> card = cards.next();
                candidates.add(card.removeFirst());
                if (card.isEmpty()) cards.remove();
            }
        }
        return candidates;
    }

    private CameraMediaEntry readMediaInfo(HandleRef handleRef) throws Exception {
        PtpCamera active = requireCamera();
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<ObjectInfo> objectInfo = new AtomicReference<>();
        active.retrieveObjectInfo((objectHandle, info) -> {
            objectInfo.set(info);
            latch.countDown();
        }, handleRef.handle);
        await(latch, "读取照片信息超时");
        ObjectInfo info = objectInfo.get();
        if (info == null) return null;
        return createMediaEntry(handleRef.handle, handleRef.storageId, handleRef.storageLabel, info, storageLabels);
    }

    static CameraMediaEntry createMediaEntry(int handle, int fallbackStorageId, String fallbackLabel,
                                            ObjectInfo info, Map<Integer, String> labels) {
        int storageId = CameraMediaEntry.isKnownStorageId(info.storageId) ? info.storageId : fallbackStorageId;
        String label = labels.get(storageId);
        if (label == null || label.isEmpty())
            label = storageId == fallbackStorageId ? fallbackLabel : "存储卡 0x" + Integer.toHexString(storageId);
        String filename = info.filename == null ? ("IMG_" + handle) : info.filename;
        String extension = extension(filename);
        boolean raw = isRawFormat(info.objectFormat, extension);
        int width = info.imagePixWidth > 0 ? info.imagePixWidth : info.thumbPixWidth;
        int height = info.imagePixHeight > 0 ? info.imagePixHeight : info.thumbPixHeight;
        return new CameraMediaEntry(handle, storageId, info.objectFormat, label,
                filename, info.captureDate, info.modificationDate, Integer.toUnsignedLong(info.objectCompressedSize), width, height,
                raw, extension, null);
    }

    private ThumbnailData retrieveThumbnailSync(int handle) throws Exception {
        PtpCamera active = requireCamera();
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<ThumbnailData> thumbnail = new AtomicReference<>();
        active.retrieveThumbnail(handle, (bitmap, metadata) -> {
            thumbnail.set(new ThumbnailData(bitmap, metadata));
            latch.countDown();
        });
        await(latch, "读取缩略图超时");
        return thumbnail.get();
    }

    private DownloadedObject retrieveObjectSync(int handle, Camera.TransferProgressListener progressListener) throws Exception {
        PtpCamera active = requireCamera();
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<DownloadedObject> ref = new AtomicReference<>();
        active.retrieveObject((objectHandle, objectInfo, data) -> {
            if (objectHandle == 0 || objectInfo == null || data == null) ref.set(null);
            else ref.set(new DownloadedObject(objectHandle, objectInfo, data));
            latch.countDown();
        }, handle, progressListener);
        await(latch, "读取原图超时");
        DownloadedObject result = ref.get();
        if (result == null) throw new IllegalStateException("相机未返回原始文件");
        return result;
    }

    private void await(CountDownLatch latch, String message) throws Exception {
        if (!latch.await(CAMERA_WAIT_SECONDS, TimeUnit.SECONDS)) throw new IllegalStateException(message);
    }

    private Bitmap decodePreviewBitmap(CameraMediaEntry entry, byte[] data, Size target) {
        try {
            ImageDecoder.Source source = ImageDecoder.createSource(ByteBuffer.wrap(data));
            return ImageDecoder.decodeBitmap(source, (decoder, info, src) -> {
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                int targetWidth = Math.max(1600, target.getWidth() * 2);
                int targetHeight = Math.max(1600, target.getHeight() * 2);
                int sample = Math.max(1, Math.min(
                        Math.max(info.getSize().getWidth() / Math.max(1, targetWidth), 1),
                        Math.max(info.getSize().getHeight() / Math.max(1, targetHeight), 1)));
                decoder.setTargetSampleSize(sample);
            });
        } catch (Exception ignored) {
            if (entry.thumbnail != null) return entry.thumbnail;
            try {
                return BitmapFactory.decodeByteArray(data, 0, data.length);
            } catch (Exception decodeError) {
                return null;
            }
        }
    }

    private boolean validLibraryToken(int token) {
        return token == libraryGeneration && connected() && camera != null;
    }

    private PtpCamera requireCamera() {
        if (!connected() || camera == null) throw new IllegalStateException("相机未连接");
        return camera;
    }

    Bitmap cachedThumbnail(int handle) {
        synchronized (thumbnailCache) {
            Bitmap bitmap = thumbnailCache.get(handle);
            return bitmap != null && !bitmap.isRecycled() ? bitmap : null;
        }
    }

    private void cacheThumbnail(int handle, Bitmap bitmap) {
        if (bitmap == null || bitmap.isRecycled()) return;
        synchronized (thumbnailCache) {
            thumbnailCache.put(handle, bitmap);
            while (thumbnailCache.size() > THUMBNAIL_CACHE_MAX) {
                Map.Entry<Integer, Bitmap> oldest = thumbnailCache.entrySet().iterator().next();
                thumbnailCache.remove(oldest.getKey());
                synchronized (mediaCache) {
                    CameraMediaEntry owner = mediaByHandle.get(oldest.getKey());
                    if (owner != null && owner.thumbnail == oldest.getValue()) owner.thumbnail = null;
                }
            }
        }
    }

    private Bitmap prepareThumbnail(Bitmap source) {
        if (source == null) return null;
        int maxSide = Math.max(source.getWidth(), source.getHeight());
        if (maxSide <= THUMBNAIL_MAX_SIDE) return source;
        float scale = (float) THUMBNAIL_MAX_SIDE / maxSide;
        int width = Math.max(1, Math.round(source.getWidth() * scale));
        int height = Math.max(1, Math.round(source.getHeight() * scale));
        return Bitmap.createScaledBitmap(source, width, height, true);
    }

    private static boolean isImageObject(CameraMediaEntry item) {
        if (item == null) return false;
        if (item.raw) return true;
        if (item.objectFormat >= 0x3800 && item.objectFormat <= 0x3810) return true;
        return Set.of("jpg", "jpeg", "png", "tif", "tiff", "bmp").contains(item.extension);
    }

    private static boolean isRawFormat(int objectFormat, String extension) {
        if (objectFormat == PtpConstants.ObjectFormat.EosCRW || objectFormat == PtpConstants.ObjectFormat.EosCRW3) return true;
        return Set.of("cr2", "cr3", "crw", "nef", "nrw", "arw", "dng", "orf", "raf", "rw2", "pef", "srw")
                .contains(extension == null ? "" : extension.toLowerCase(Locale.ROOT));
    }

    static String formatPtpDate(String value) {
        LocalDateTime time = CameraMediaEntry.parseDateTime(value);
        if (time == null) return value == null ? "" : value;
        return String.format(Locale.getDefault(), "%04d-%02d-%02d %02d:%02d:%02d",
                time.getYear(), time.getMonthValue(), time.getDayOfMonth(),
                time.getHour(), time.getMinute(), time.getSecond());
    }

    private static String displayName(CameraMediaEntry entry) {
        return entry == null ? "未知文件" : entry.displayName();
    }

    private static String extension(String filename) {
        if (filename == null) return "";
        int dot = filename.lastIndexOf('.');
        return dot >= 0 && dot < filename.length() - 1 ? filename.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    private static String sanitizeFilename(String preferred, int handle, String extension) {
        String base = preferred == null || preferred.isBlank() ? ("IMG_" + handle) : preferred.trim();
        String cleaned = base.replaceAll("[\\\\/:*?\"<>|]", "_");
        if (cleaned.indexOf('.') < 0 && extension != null && !extension.isEmpty()) cleaned += "." + extension;
        return cleaned;
    }

    private static String mimeTypeFor(CameraMediaEntry entry) {
        String ext = entry.extension == null ? "" : entry.extension;
        return switch (ext) {
            case "mp4", "m4v" -> "video/mp4";
            case "mov" -> "video/quicktime";
            case "avi" -> "video/x-msvideo";
            case "mpeg", "mpg" -> "video/mpeg";
            case "asf" -> "video/x-ms-asf";
            case "wmv" -> "video/x-ms-wmv";
            case "3gp" -> "video/3gpp";
            case "mkv" -> "video/x-matroska";
            case "mts", "m2ts" -> "video/mp2t";
            case "jpg", "jpeg" -> "image/jpeg";
            case "png" -> "image/png";
            case "tif", "tiff" -> "image/tiff";
            case "bmp" -> "image/bmp";
            case "dng" -> "image/x-adobe-dng";
            case "cr2" -> "image/x-canon-cr2";
            case "cr3" -> "image/x-canon-cr3";
            case "nef", "nrw" -> "image/x-nikon-nef";
            case "arw" -> "image/x-sony-arw";
            case "orf" -> "image/x-olympus-orf";
            case "raf" -> "image/x-fuji-raf";
            case "rw2" -> "image/x-panasonic-rw2";
            default -> entry.video ? switch (entry.objectFormat) {
                case PtpConstants.ObjectFormat.EosMOV -> "video/quicktime";
                case PtpConstants.ObjectFormat.AVI -> "video/x-msvideo";
                case PtpConstants.ObjectFormat.MPEG -> "video/mpeg";
                case PtpConstants.ObjectFormat.ASF -> "video/x-ms-asf";
                default -> "application/octet-stream";
            } : "application/octet-stream";
        };
    }

    private static long speed(long[] state, long transferredBytes) {
        long now = System.nanoTime();
        long elapsedNanos = Math.max(1L, now - state[0]);
        long deltaBytes = Math.max(0L, transferredBytes - state[1]);
        state[0] = now;
        state[1] = transferredBytes;
        return (long) (deltaBytes * 1_000_000_000d / elapsedNanos);
    }

    private static String percent(long progress, long total) {
        if (total <= 0) return CameraMediaEntry.humanBytes(progress);
        int pct = (int) Math.min(100, Math.round(progress * 100f / total));
        return pct + "%";
    }

    private void fail(String message) {
        disconnect();
        status = Status.ERROR;
        this.message = message;
        notifyState();
    }

    private void notifyState() { if (observer != null) observer.onStateChanged(); }
    private void post(Runnable runnable) { main.post(runnable); }

    /** Serialises camera work on one thread while letting urgent tasks jump the queue. */
    private void submitIo(int priority, Runnable task) {
        io.execute(new PriorityTask(priority, ioSequence.getAndIncrement(), task));
    }

    private static final class PriorityTask implements Runnable, Comparable<PriorityTask> {
        private final int priority;
        private final long sequence;
        private final Runnable body;

        PriorityTask(int priority, long sequence, Runnable body) {
            this.priority = priority;
            this.sequence = sequence;
            this.body = body;
        }

        @Override public void run() { body.run(); }

        @Override public int compareTo(PriorityTask other) {
            int byPriority = Integer.compare(priority, other.priority);
            return byPriority != 0 ? byPriority : Long.compare(sequence, other.sequence);
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26 && notifications.getNotificationChannel(DOWNLOAD_CHANNEL_ID) == null) {
            NotificationChannel channel = new NotificationChannel(DOWNLOAD_CHANNEL_ID, "相机下载", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("显示相机照片下载进度");
            notifications.createNotificationChannel(channel);
        }
    }

    private void updateDownloadNotification(String title, String text) {
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        Intent launch = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
        PendingIntent pendingIntent = launch == null ? null : PendingIntent.getActivity(
                context, 0, launch, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(context, DOWNLOAD_CHANNEL_ID)
                : new Notification.Builder(context);
        builder.setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setContentText(text)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setProgress(0, 0, true);
        if (pendingIntent != null) builder.setContentIntent(pendingIntent);
        try {
            notifications.notify(DOWNLOAD_NOTIFICATION_ID, builder.build());
        } catch (SecurityException ignored) {
            // Permission can be revoked during transfer; downloads and in-app progress continue.
        }
    }

    private void cancelDownloadNotification() {
        notifications.cancel(DOWNLOAD_NOTIFICATION_ID);
    }

    static UsbInterface findInterface(UsbDevice device) {
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface intf = device.getInterface(i);
            if (intf.getInterfaceClass() == UsbConstants.USB_CLASS_STILL_IMAGE
                    && endpoint(intf, UsbConstants.USB_DIR_IN) != null && endpoint(intf, UsbConstants.USB_DIR_OUT) != null) return intf;
        }
        return null;
    }

    private static UsbEndpoint endpoint(UsbInterface intf, int direction) {
        for (int i = 0; i < intf.getEndpointCount(); i++) {
            UsbEndpoint endpoint = intf.getEndpoint(i);
            if (endpoint.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK && endpoint.getDirection() == direction) return endpoint;
        }
        return null;
    }

    private static boolean sameDevice(UsbDevice a, UsbDevice b) {
        return a != null && b != null && a.getDeviceName().equals(b.getDeviceName());
    }

    private boolean shouldAutoConnect(UsbDevice device) {
        if (closed || device == null || !isCompatibleCamera(device)) return false;
        if (connected() || status == Status.CONNECTING || status == Status.PERMISSION) return false;
        return selected == null || sameDevice(device, selected);
    }

    private static boolean isCompatibleCamera(UsbDevice device) {
        return device != null
                && (device.getVendorId() == PtpConstants.CanonVendorId || device.getVendorId() == PtpConstants.NikonVendorId)
                && findInterface(device) != null;
    }

    @SuppressWarnings("deprecation")
    static UsbDevice deviceExtra(Intent intent) {
        return Build.VERSION.SDK_INT >= 33 ? intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class)
                : intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
    }

    @Override public void onCameraStarted(Camera camera) { status = Status.CONNECTED; message = "相机已就绪"; notifyState(); }
    @Override public void onCameraStopped(Camera camera) { disconnect(); }
    @Override public void onNoCameraFound() { fail("未找到兼容的 Canon / Nikon PTP 相机"); }
    @Override public void onError(String message) { fail(message); }
    @Override public void onPropertyChanged(int property, int value) { notifyState(); }
    @Override public void onPropertyStateChanged(int property, boolean enabled) { notifyState(); }
    @Override public void onPropertyDescChanged(int property, int[] values) { notifyState(); }

    @Override public void onLiveViewStarted() {
        liveTransition = false;
        main.removeCallbacks(liveTimeout);
        if (!foreground || !liveRequested) {
            liveRequested = false;
            if (camera != null) camera.setLiveView(false);
        } else main.post(nextFrame);
        notifyState();
    }

    @Override public void onLiveViewData(LiveViewData data) {
        framePending = false;
        if (data != null && data.bitmap != null && liveRequested) {
            frame = data.bitmap;
            if (observer != null) observer.onFrame(frame);
        }
        if (liveRequested && foreground) main.postDelayed(nextFrame, data == null ? 160 : 80);
    }

    @Override public void onLiveViewStopped() {
        framePending = false;
        liveTransition = false;
        main.removeCallbacks(liveTimeout);
        main.removeCallbacks(nextFrame);
        if (liveRequested && foreground && camera != null) camera.setLiveView(true);
        notifyState();
    }

    @Override public void onCapturedPictureReceived(int handle, String filename, Bitmap thumbnail, Bitmap bitmap) {
        capturePending = false;
        main.removeCallbacks(captureTimeout);
        lastPhoto = bitmap != null ? bitmap : thumbnail;
        lastFilename = filename == null ? "LSMORE-preview.jpg" : filename;
        capturedHandle = handle;
        shotCount++;
        message = lastPhoto == null ? "照片已拍摄，无法解码预览" : "照片已就绪 · " + lastFilename;
        notifyState();
        // Cameras that never emit an ObjectAdded event still get into the live feed this way.
        if (handle > 0) {
            final int published = handle;
            main.postDelayed(() -> {
                synchronized (livePublishedHandles) {
                    if (livePublishedHandles.contains(published)) return;
                }
                publishNewObject(published);
            }, 1200);
        }
    }

    @Override public void onBulbStarted() {
        bulb = true;
        main.removeCallbacks(captureTimeout);
        message = "B 门曝光中，点击快门结束";
        notifyState();
    }

    @Override public void onBulbExposureTime(int seconds) { message = "B 门曝光 · " + seconds + " 秒"; notifyState(); }
    @Override public void onBulbStopped() { bulb = false; capturePending = false; notifyState(); }
    @Override public void onFocusStarted() { focusPending = true; notifyState(); }

    @Override public void onFocusEnded(boolean focused) {
        focusPending = false;
        main.removeCallbacks(focusTimeout);
        message = focused ? "对焦完成" : "未能合焦，请检查镜头 AF 开关";
        notifyState();
    }

    @Override public void onFocusPointsChanged() { notifyState(); }

    @Override public void onObjectAdded(int handle, int format) {
        if (camera == null) return;
        boolean jpeg = format == PtpConstants.ObjectFormat.EXIF_JPEG || format == PtpConstants.ObjectFormat.JFIF;
        if (jpeg && receivedHandles.add(handle)) {
            if (receivedHandles.size() > 256) { receivedHandles.clear(); receivedHandles.add(handle); }
            camera.retrievePicture(handle);
        }
        // Live feed: JPEG and RAW objects both land in the gallery as soon as the camera reports them.
        if (isLiveImageFormat(format)) publishNewObject(handle);
    }

    private static boolean isLiveImageFormat(int format) {
        if (format == PtpConstants.ObjectFormat.EXIF_JPEG || format == PtpConstants.ObjectFormat.JFIF) return true;
        if (format >= 0x3800 && format <= 0x3810) return true;
        return format == PtpConstants.ObjectFormat.EosCRW || format == PtpConstants.ObjectFormat.EosCRW3
                || isRawFormat(format, "");
    }

    record HandleRef(int handle, int storageId, String storageLabel) {
        CameraMediaEntry reconcile(CameraMediaEntry cached) {
            if (cached.hasKnownStorage() && cached.storageId != storageId) return null;
            return cached.withStorage(storageId, storageLabel);
        }
    }
    private record StorageIndex(Map<Integer, String> storages, List<HandleRef> handles, List<String> warnings) { }
    private record DownloadedObject(int handle, ObjectInfo objectInfo, byte[] data) { }
    private record ThumbnailData(Bitmap bitmap, byte[] metadata) { }
}
