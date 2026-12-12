package com.remotecam.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbDevice;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.util.Size;
import android.view.*;
import android.widget.*;

import com.remoteyourcam.usb.ptp.Camera;

import java.io.OutputStream;
import java.io.File;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/** Adaptive Android shooting workspace with USB-only remote library/download workflow. */
public final class MainActivity extends Activity implements CameraController.Observer {
    private static final int EXPORT_PREVIEW = 42;
    private static final int PICK_DOWNLOAD_FOLDER = 43;
    private static final int DOWNLOAD_NOTIFICATIONS = 44;

    private CameraController controller;
    private PreviewView preview;
    private TextView connectionState, deviceName, message, metadata, review;
    private Button connect, live, shutter, focus, libraryButton;
    private final Map<Integer, Button> properties = new LinkedHashMap<>();
    private boolean reviewing;
    private boolean grid;
    private boolean resumed;
    private boolean lightTheme;
    private Bitmap exportBitmap;
    private final ExecutorService exports = Executors.newSingleThreadExecutor();

    private FrameLayout screenRoot;
    private LinearLayout libraryOverlay;
    private TextView libraryStatus, librarySelection, libraryFolder, libraryPosition;
    private Button libraryRefresh, libraryClose, librarySelectAll, libraryClear, libraryDownloadSelected,
            libraryChooseFolder, libraryScrollTop, libraryScrollBottom, libraryStorageButton, libraryFilterButton;
    private final MediaLibraryStorage libraryStorage = new MediaLibraryStorage();
    private MediaLibraryFilter libraryFilter = MediaLibraryFilter.DEFAULT;
    private Map<LocalDate, Integer> libraryDates = Collections.emptyMap();
    private Integer restoredLibraryStorageId;
    private int libraryUndated;
    private boolean reconcileFilterDates;
    private AtomicBoolean ratingBatchCancellation;
    private String libraryRatingError;
    private boolean libraryLoading;
    private String libraryLoadError;
    private int libraryLoadToken;
    private GridView libraryGrid;
    private MediaLibraryAdapter libraryAdapter;
    private TextView newPhotoChip, libraryLiveIndicator;
    private int newPhotoCount;
    /** All-card snapshot; libraryItems is the filtered view of this snapshot. */
    private final List<CameraMediaEntry> libraryEntries = new ArrayList<>();
    private final List<CameraAlbumItem> libraryItems = new ArrayList<>();
    private final Set<String> selectedAlbumIds = new LinkedHashSet<>();
    private final Set<Integer> pendingThumbnailHandles = new HashSet<>();
    private final Set<Integer> failedThumbnailHandles = new HashSet<>();
    private int libraryMergeToken;
    private Uri downloadFolderUri;
    private ArrayList<String> pendingDownloadAlbumIds;
    private String pendingDownloadTitle;

    private FrameLayout viewerOverlay;
    private PreviewView viewerPreview;
    private TextView viewerTitle, viewerInfo;
    private Button viewerClose, viewerJpeg, viewerRaw, viewerDownload, viewerPrev, viewerNext;
    private CameraAlbumItem viewerItem;
    private int viewerLargeHandle = -1;
    private VideoView viewerVideo;
    private MediaController viewerVideoControls;
    private Button viewerPlay;
    private ProgressBar viewerVideoProgress;
    private int viewerRequestToken;
    private AtomicBoolean viewerVideoCancelled;
    private File viewerVideoFile;
    private boolean viewerVideoPrepared;

    private final List<DownloadTask> downloadTasks = new ArrayList<>();
    private DownloadTask activeDownloadTask;
    private int downloadTaskSeq;
    private LinearLayout downloadOverlay, downloadList, downloadStrip;
    private TextView downloadStripText;
    private Button downloadQueueButton;
    private ProgressBar downloadStripProgress;

    @Override protected void onCreate(Bundle state) {
        lightTheme = AppTheme.isLight(this);
        AppTheme.apply(this, lightTheme);
        super.onCreate(state);
        Object retained = getLastNonConfigurationInstance();
        controller = retained instanceof CameraController ? (CameraController) retained : new CameraController(this);
        controller.setNewMediaListener(this::onLiveMediaAdded);
        if (state != null) {
            long[] savedDates = state.getLongArray("libraryFilterDates");
            if (savedDates != null) {
                Set<LocalDate> days = new HashSet<>();
                for (long date : savedDates) days.add(LocalDate.ofEpochDay(date));
                libraryFilter = new MediaLibraryFilter(
                        MediaLibraryFilter.Type.valueOf(state.getString("libraryFilterType", "ALL")),
                        days, state.getBoolean("libraryFilterUnknownDate"),
                        MediaLibraryFilter.Star.valueOf(state.getString("libraryFilterStars", "ALL")),
                        MediaLibraryFilter.Sort.valueOf(state.getString("libraryFilterSort", "NEWEST")));
            }
            if (retained != null && state.containsKey("libraryStorageId"))
                restoredLibraryStorageId = state.getInt("libraryStorageId");
        }
        grid = getPreferences(MODE_PRIVATE).getBoolean("grid", false);
        String storedFolder = getPreferences(MODE_PRIVATE).getString("download_tree_uri", null);
        if (storedFolder != null) downloadFolderUri = Uri.parse(storedFolder);
        buildWorkspace();
        controller.observe(this);
        if (retained == null) handleUsbIntent(getIntent());
        if (state != null && state.getBoolean("libraryOpen") && controller.connected()) openLibrary();
    }

    private void buildWorkspace() {
        LinearLayout workspaceRoot = column();
        int background = color(R.attr.appBackground);
        workspaceRoot.setBackgroundColor(background);
        workspaceRoot.setPadding(dp(14), dp(10), dp(14), dp(10));

        // 顶部细栏：品牌居左，连接状态 + 连接按钮居右上
        LinearLayout topBar = row();
        TextView brand = text("LSMORE", 18, color(R.attr.appText));
        brand.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        brand.setLetterSpacing(0.16f);
        topBar.addView(brand, new LinearLayout.LayoutParams(0, dp(40), 1));
        connectionState = text("● 未连接", 11, color(R.attr.appAccent));
        connectionState.setPadding(dp(8), 0, dp(2), 0);
        topBar.addView(connectionState);
        connect = smallButton("连接相机", v -> chooseDevice());
        LinearLayout.LayoutParams connectParams = new LinearLayout.LayoutParams(-2, dp(38));
        connectParams.setMarginStart(dp(4));
        topBar.addView(connect, connectParams);
        workspaceRoot.addView(topBar);

        // 预览区占满剩余空间；状态信息以悬浮 chip 叠加
        FrameLayout previewFrame = new FrameLayout(this);
        preview = new PreviewView(this);
        preview.setGrid(grid);
        preview.setFocusListener(controller::focusAt);
        preview.setBackground(rounded(color(R.attr.appPreview), 18));
        preview.setClipToOutline(true);
        previewFrame.addView(preview, new FrameLayout.LayoutParams(-1, -1));

        // 设备名与提示信息叠在预览左上角，不再占用独立行
        LinearLayout deviceChip = new LinearLayout(this);
        deviceChip.setOrientation(LinearLayout.VERTICAL);
        deviceChip.setPadding(dp(10), dp(6), dp(10), dp(6));
        deviceChip.setBackground(rounded(color(R.attr.appPreviewChrome), 12));
        deviceName = text("连接你的相机", 12, color(R.attr.appText));
        deviceName.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        message = text("", 11, color(R.attr.appMuted));
        deviceChip.addView(deviceName);
        deviceChip.addView(message);
        FrameLayout.LayoutParams deviceParams = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
        deviceParams.setMargins(dp(10), dp(10), dp(10), 0);
        previewFrame.addView(deviceChip, deviceParams);

        review = overlayChip("尚无新拍摄");
        review.setOnClickListener(v -> {
            if (controller.lastPhoto == null) return;
            reviewing = !reviewing;
            preview.setReview(reviewing);
            onStateChanged();
        });
        FrameLayout.LayoutParams reviewParams = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        reviewParams.setMargins(dp(10), dp(10), dp(10), 0);
        previewFrame.addView(review, reviewParams);

        metadata = overlayChip("USB PTP · 远程控制");
        metadata.setTextSize(10);
        FrameLayout.LayoutParams metadataParams = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
        metadataParams.setMargins(dp(10), 0, dp(10), dp(10));
        previewFrame.addView(metadata, metadataParams);

        boolean landscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        if (landscape) {
            // 横屏：预览居左占满，右侧固定宽度控制栏（符合相机应用横屏习惯）
            LinearLayout mainRow = new LinearLayout(this);
            mainRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams previewParams = new LinearLayout.LayoutParams(0, -1, 1);
            previewParams.topMargin = dp(8);
            mainRow.addView(previewFrame, previewParams);

            LinearLayout rail = column();
            rail.setBackground(rounded(color(R.attr.appPanel), 20));
            rail.setPadding(dp(12), dp(12), dp(12), dp(12));

            LinearLayout chipRow1 = row();
            addPropertyChip(chipRow1, Camera.Property.ShutterSpeed, "快门", true);
            addPropertyChip(chipRow1, Camera.Property.ApertureValue, "光圈", true);
            rail.addView(chipRow1);
            LinearLayout chipRow2 = row();
            addPropertyChip(chipRow2, Camera.Property.IsoSpeed, "ISO", true);
            addPropertyChip(chipRow2, Camera.Property.Whitebalance, "白平衡", true);
            rail.addView(chipRow2, spaced(-1, -2, 8));
            LinearLayout chipRow3 = row();
            addPropertyChip(chipRow3, Camera.Property.ExposureCompensation, "曝光补偿", true);
            addPropertyChip(chipRow3, Camera.Property.ColorTemperature, "色温", true);
            rail.addView(chipRow3, spaced(-1, -2, 8));

            libraryButton = smallButton("媒体库", v -> openLibrary());
            live = smallButton("实时取景", v -> { reviewing = false; preview.setReview(false); controller.toggleLive(); });
            focus = smallButton("对焦", v -> controller.focus());
            Button more = smallButton("更多", v -> showMoreMenu());
            LinearLayout actionRow1 = row();
            actionRow1.addView(libraryButton, new LinearLayout.LayoutParams(0, dp(46), 1));
            actionRow1.addView(live, new LinearLayout.LayoutParams(0, dp(46), 1));
            rail.addView(actionRow1, spaced(-1, -2, 12));
            LinearLayout actionRow2 = row();
            actionRow2.addView(focus, new LinearLayout.LayoutParams(0, dp(46), 1));
            actionRow2.addView(more, new LinearLayout.LayoutParams(0, dp(46), 1));
            rail.addView(actionRow2, spaced(-1, -2, 6));

            shutter = buildShutterButton();
            LinearLayout shutterWrap = new LinearLayout(this);
            shutterWrap.setGravity(Gravity.CENTER);
            shutterWrap.addView(shutter, new LinearLayout.LayoutParams(dp(84), dp(84)));
            rail.addView(shutterWrap, new LinearLayout.LayoutParams(-1, 0, 1));

            LinearLayout.LayoutParams railParams = new LinearLayout.LayoutParams(dp(288), -1);
            railParams.setMarginStart(dp(10));
            railParams.topMargin = dp(8);
            mainRow.addView(rail, railParams);
            workspaceRoot.addView(mainRow, new LinearLayout.LayoutParams(-1, 0, 1));
        } else {
            workspaceRoot.addView(previewFrame, new LinearLayout.LayoutParams(-1, 0, 1));
            buildPortraitDock(workspaceRoot);
        }

        screenRoot = new FrameLayout(this);
        screenRoot.setBackgroundColor(background);
        screenRoot.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        screenRoot.addView(workspaceRoot, new FrameLayout.LayoutParams(-1, -1));
        libraryOverlay = buildLibraryOverlay();
        libraryOverlay.setVisibility(View.GONE);
        screenRoot.addView(libraryOverlay, new FrameLayout.LayoutParams(-1, -1));
        viewerOverlay = buildViewerOverlay();
        screenRoot.addView(viewerOverlay, new FrameLayout.LayoutParams(-1, -1));
        downloadOverlay = buildDownloadOverlay();
        downloadOverlay.setVisibility(View.GONE);
        screenRoot.addView(downloadOverlay, new FrameLayout.LayoutParams(-1, -1));
        setContentView(screenRoot);
        AppTheme.updateWindow(this, lightTheme);
        screenRoot.requestApplyInsets();
    }

    /** 竖屏底部控制坞：曝光 chips 横滑 + 媒体库/实时取景/圆形快门/对焦/更多。 */
    private void buildPortraitDock(LinearLayout workspaceRoot) {
        LinearLayout dock = column();
        dock.setBackground(rounded(color(R.attr.appPanel), 20));
        dock.setPadding(dp(14), dp(10), dp(14), dp(10));

        HorizontalScrollView chipScroll = new HorizontalScrollView(this);
        chipScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chipRow = row();
        chipRow.setGravity(Gravity.START);
        addPropertyChip(chipRow, Camera.Property.ShutterSpeed, "快门");
        addPropertyChip(chipRow, Camera.Property.ApertureValue, "光圈");
        addPropertyChip(chipRow, Camera.Property.IsoSpeed, "ISO");
        addPropertyChip(chipRow, Camera.Property.Whitebalance, "白平衡");
        addPropertyChip(chipRow, Camera.Property.ExposureCompensation, "曝光补偿");
        addPropertyChip(chipRow, Camera.Property.ColorTemperature, "色温");
        chipScroll.addView(chipRow);
        dock.addView(chipScroll, spaced(-1, -2, 10));

        LinearLayout controlRow = row();
        controlRow.setGravity(Gravity.CENTER_VERTICAL);
        libraryButton = smallButton("媒体库", v -> openLibrary());
        live = smallButton("实时取景", v -> { reviewing = false; preview.setReview(false); controller.toggleLive(); });
        focus = smallButton("对焦", v -> controller.focus());
        Button more = smallButton("更多", v -> showMoreMenu());
        controlRow.addView(libraryButton, new LinearLayout.LayoutParams(0, dp(52), 1));
        controlRow.addView(live, new LinearLayout.LayoutParams(0, dp(52), 1));

        shutter = buildShutterButton();
        LinearLayout.LayoutParams shutterParams = new LinearLayout.LayoutParams(dp(76), dp(76));
        shutterParams.setMargins(dp(10), 0, dp(10), 0);
        controlRow.addView(shutter, shutterParams);

        controlRow.addView(focus, new LinearLayout.LayoutParams(0, dp(52), 1));
        controlRow.addView(more, new LinearLayout.LayoutParams(0, dp(52), 1));
        dock.addView(controlRow, spaced(-1, -2, 10));

        workspaceRoot.addView(dock, spaced(-1, -2, 10));
    }

    /** 圆形快门按钮，竖屏/横屏共用。 */
    private Button buildShutterButton() {
        Button button = new Button(this);
        button.setText("拍摄");
        button.setTextSize(14);
        button.setAllCaps(false);
        button.setTextColor(color(R.attr.appOnAccent));
        GradientDrawable background = new GradientDrawable();
        background.setShape(GradientDrawable.OVAL);
        background.setColor(color(R.attr.appAccent));
        background.setStroke(dp(3), 0x66FFFFFF);
        button.setBackground(background);
        button.setContentDescription("拍摄");
        button.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CONFIRM);
            controller.capture();
        });
        return button;
    }

    /** 小号二级按钮：用于顶部栏与底部控制坞。 */
    private Button smallButton(String value, View.OnClickListener listener) {
        Button button = button(value, false, listener);
        button.setTextSize(12);
        button.setMinHeight(dp(40));
        button.setMinimumHeight(dp(40));
        return button;
    }

    /** 半透明悬浮 chip：叠加在预览区上的信息标签。 */
    private TextView overlayChip(String value) {
        TextView chip = text(value, 11, color(R.attr.appText));
        chip.setPadding(dp(10), dp(6), dp(10), dp(6));
        chip.setBackground(rounded(color(R.attr.appPreviewChrome), 12));
        chip.setGravity(Gravity.CENTER);
        return chip;
    }

    /** 曝光参数 chip：单行"标签 值"，点击弹出选择。 */
    private void addPropertyChip(LinearLayout parent, int property, String label) {
        addPropertyChip(parent, property, label, false);
    }

    private void addPropertyChip(LinearLayout parent, int property, String label, boolean expand) {
        Button chip = new Button(this);
        chip.setAllCaps(false);
        chip.setTextSize(12);
        chip.setTextColor(buttonTextColors(false));
        chip.setText(label + "  —");
        chip.setTag(label);
        chip.setMinHeight(dp(40));
        chip.setMinimumHeight(dp(40));
        chip.setPadding(dp(14), 0, dp(14), 0);
        chip.setBackground(rounded(color(R.attr.appControl), 14));
        chip.setOnClickListener(v -> selectProperty(property, label));
        properties.put(property, chip);
        LinearLayout.LayoutParams params = expand
                ? new LinearLayout.LayoutParams(0, dp(40), 1)
                : new LinearLayout.LayoutParams(-2, dp(40));
        params.setMarginEnd(dp(8));
        parent.addView(chip, params);
    }

    private void showMoreMenu() {
        Camera camera = controller.camera();
        boolean lensSupported = controller.connected() && controller.live()
                && camera != null && camera.isDriveLensSupported();
        List<String> items = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        items.add(getString(lightTheme ? R.string.switch_to_dark_theme : R.string.switch_to_light_theme));
        actions.add(this::switchTheme);
        items.add(grid ? "网格线 开 → 关" : "网格线 关 → 开");
        actions.add(() -> {
            grid = !grid;
            getPreferences(MODE_PRIVATE).edit().putBoolean("grid", grid).apply();
            preview.setGrid(grid);
        });
        if (lensSupported) {
            items.add("焦点 −（向近微调）");
            actions.add(() -> driveLens(Camera.DriveLens.Near));
            items.add("焦点 +（向远微调）");
            actions.add(() -> driveLens(Camera.DriveLens.Far));
        }
        items.add("导出 JPEG 预览");
        actions.add(this::exportPreview);
        items.add("连接指南");
        actions.add(this::showGuide);
        new AlertDialog.Builder(this)
                .setItems(items.toArray(new String[0]), (dialog, which) -> actions.get(which).run())
                .show();
    }

    private void switchTheme() {
        lightTheme = !lightTheme;
        AppTheme.save(this, lightTheme);
        AppTheme.apply(this, lightTheme);

        // Replace the views, not the activity: USB and download callbacks stay attached.
        CharSequence libraryMessage = libraryStatus.getText();
        properties.clear();
        buildWorkspace();
        libraryStatus.setText(libraryMessage);
        libraryAdapter.replace(libraryItems);
        updateLibrarySelectionUi();
        updateNewPhotoBadge();
        refreshDownloadUi();
        onStateChanged();
    }

    private LinearLayout buildLibraryOverlay() {
        LinearLayout overlay = column();
        overlay.setBackgroundColor(color(R.attr.appBackground));
        boolean landscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        overlay.setPadding(dp(16), landscape ? dp(10) : dp(16), dp(16), landscape ? dp(10) : dp(16));

        LinearLayout header = row();
        TextView title = text("相机媒体库", landscape ? 18 : 20, color(R.attr.appText));
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        libraryLiveIndicator = text("● 直播中", 11, color(R.attr.appAccent));
        libraryLiveIndicator.setPadding(dp(8), 0, dp(6), 0);
        libraryLiveIndicator.setVisibility(View.GONE);
        header.addView(libraryLiveIndicator);
        libraryRefresh = button("刷新", false, v -> refreshLibrary());
        libraryRefresh.setOnLongClickListener(v -> {
            new AlertDialog.Builder(this).setTitle("重新扫描相机")
                    .setMessage("将忽略缓存，重新读取全部照片元数据（较慢）。一般无需使用。")
                    .setPositiveButton("重新扫描", (dialog, which) -> rescanLibrary())
                    .setNegativeButton("取消", null).show();
            return true;
        });
        libraryClose = button("关闭", false, v -> closeLibrary());
        header.addView(libraryRefresh);
        header.addView(libraryClose);
        overlay.addView(header);

        libraryStorageButton = button("存储卡：全部存储卡", false, v -> chooseLibraryStorage());
        libraryStorageButton.setSingleLine(true);
        libraryStorageButton.setEllipsize(android.text.TextUtils.TruncateAt.END);
        libraryStorageButton.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        LinearLayout scopeRow = row();
        scopeRow.addView(libraryStorageButton, new LinearLayout.LayoutParams(0, dp(48), 1));
        libraryFilterButton = button("筛选 / 排序", false, v -> showLibraryFilters());
        scopeRow.addView(libraryFilterButton, new LinearLayout.LayoutParams(-2, dp(48)));
        overlay.addView(scopeRow, spaced(-1, dp(48), 4));
        updateLibraryStorageButton();
        updateLibraryFilterButton();

        libraryStatus = text("从相机读取媒体列表…", 12, color(R.attr.appMuted));
        librarySelection = text("点击预览照片或视频 · 长按下载", 12, color(R.attr.appMuted));
        librarySelectAll = button("全选", false, v -> {
            selectedAlbumIds.clear();
            for (CameraAlbumItem item : libraryItems) selectedAlbumIds.add(item.id);
            updateLibrarySelectionUi();
        });
        libraryClear = button("清空选择", false, v -> {
            selectedAlbumIds.clear();
            updateLibrarySelectionUi();
        });

        if (landscape) {
            // 横屏：状态/选择信息与全选按钮合并为一行，省下两行高度给网格
            LinearLayout statusRow = row();
            statusRow.addView(libraryStatus, new LinearLayout.LayoutParams(0, -2, 1));
            statusRow.addView(librarySelection);
            statusRow.addView(librarySelectAll);
            statusRow.addView(libraryClear);
            overlay.addView(statusRow, spaced(-1, -2, 6));
        } else {
            overlay.addView(libraryStatus, spaced(-1, -2, 10));
            overlay.addView(librarySelection, spaced(-1, -2, 4));
            LinearLayout selectRow = row();
            selectRow.addView(librarySelectAll, new LinearLayout.LayoutParams(0, dp(44), 1));
            selectRow.addView(libraryClear, new LinearLayout.LayoutParams(0, dp(44), 1));
            overlay.addView(selectRow, spaced(-1, -2, 6));
        }

        libraryGrid = new GridView(this);
        int columns = Math.max(3, getResources().getConfiguration().screenWidthDp / 130);
        libraryGrid.setNumColumns(columns);
        libraryGrid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        libraryGrid.setHorizontalSpacing(dp(6));
        libraryGrid.setVerticalSpacing(dp(6));
        libraryGrid.setClipToPadding(false);
        libraryGrid.setSelector(new ColorDrawable(color(R.attr.appSelection)));
        libraryAdapter = new MediaLibraryAdapter(this);
        libraryAdapter.setThumbnailRequester(this::requestThumbnailForItem);
        libraryGrid.setAdapter(libraryAdapter);
        libraryGrid.setOnItemClickListener((parent, view, position, id) -> showViewer(libraryAdapter.itemAt(position)));
        libraryGrid.setOnItemLongClickListener((parent, view, position, id) -> {
            showItemActions(libraryAdapter.itemAt(position));
            return true;
        });
        libraryGrid.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(AbsListView view, int scrollState) { }
            @Override public void onScroll(AbsListView view, int firstVisibleItem, int visibleItemCount, int totalItemCount) {
                if (view != libraryGrid || overlay.getVisibility() != View.VISIBLE) return;
                prefetchVisibleThumbnails(firstVisibleItem, visibleItemCount);
                updateLibraryNavigation();
                if (firstVisibleItem <= 1) clearNewPhotoBadge();
            }
        });
        // 横屏 / 竖屏都按实际网格宽度计算列数与正方形单元格尺寸（EXACTLY 宽高，不再依赖自测量）
        libraryGrid.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            int gridWidth = libraryGrid.getWidth() - libraryGrid.getPaddingLeft() - libraryGrid.getPaddingRight();
            if (gridWidth <= 0) return;
            int cols = Math.max(3, gridWidth / dp(130));
            int cell = (gridWidth - dp(6) * (cols - 1)) / cols;
            if (libraryGrid.getNumColumns() != cols) libraryGrid.setNumColumns(cols);
            libraryAdapter.setCellSize(cell);
            updateLibraryNavigation();
        });
        FrameLayout gridFrame = new FrameLayout(this);
        gridFrame.addView(libraryGrid, new FrameLayout.LayoutParams(-1, -1));
        newPhotoChip = new TextView(this);
        newPhotoChip.setText("");
        newPhotoChip.setTextColor(color(R.attr.appOnAccent));
        newPhotoChip.setTextSize(12);
        newPhotoChip.setTypeface(Typeface.DEFAULT_BOLD);
        newPhotoChip.setPadding(dp(14), dp(8), dp(14), dp(8));
        newPhotoChip.setBackground(rounded(color(R.attr.appAccent), 20));
        newPhotoChip.setVisibility(View.GONE);
        newPhotoChip.setOnClickListener(v -> scrollLibraryToEdge(false));
        FrameLayout.LayoutParams chipParams = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        chipParams.topMargin = dp(8);
        gridFrame.addView(newPhotoChip, chipParams);
        LinearLayout.LayoutParams gridParams = new LinearLayout.LayoutParams(-1, 0, 1);
        gridParams.topMargin = dp(landscape ? 6 : 10);
        overlay.addView(gridFrame, gridParams);

        LinearLayout navigation = row();
        libraryScrollTop = button("回到顶部", false, v -> scrollLibraryToEdge(false));
        libraryScrollTop.setContentDescription("回到媒体列表顶部");
        libraryScrollBottom = button("直达底部", false, v -> scrollLibraryToEdge(true));
        libraryScrollBottom.setContentDescription("跳到当前已加载媒体列表底部");
        libraryPosition = text("", 11, color(R.attr.appMuted));
        libraryPosition.setGravity(Gravity.CENTER);
        navigation.addView(libraryScrollTop, new LinearLayout.LayoutParams(-2, dp(48)));
        navigation.addView(libraryPosition, new LinearLayout.LayoutParams(0, -2, 1));
        navigation.addView(libraryScrollBottom, new LinearLayout.LayoutParams(-2, dp(48)));
        overlay.addView(navigation, spaced(-1, dp(48), 4));
        updateLibraryNavigation();

        libraryFolder = text(downloadFolderUri == null ? "下载目录：未选择" : "下载目录：" + folderLabel(downloadFolderUri), 11, color(R.attr.appMuted));

        downloadStrip = column();
        downloadStrip.setBackground(rounded(color(R.attr.appPanel), 14));
        downloadStrip.setPadding(dp(10), dp(8), dp(10), dp(10));
        downloadStrip.setVisibility(View.GONE);
        downloadStrip.setOnClickListener(v -> openDownloads());
        downloadStripText = text("", 12, color(R.attr.appText));
        downloadStrip.addView(downloadStripText);
        downloadStripProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        downloadStripProgress.setMax(100);
        LinearLayout.LayoutParams stripProgressParams = new LinearLayout.LayoutParams(-1, dp(6));
        stripProgressParams.topMargin = dp(6);
        downloadStrip.addView(downloadStripProgress, stripProgressParams);

        libraryChooseFolder = button("选择下载目录", false, v -> pickDownloadFolder(null));
        downloadQueueButton = button("下载队列", false, v -> openDownloads());
        libraryDownloadSelected = button("批量下载所选", true, v -> requestDownload(selectedEntries(), selectedTitle()));

        if (landscape) {
            // 横屏：目录说明与三个操作合并为一行
            LinearLayout bottomRow = row();
            bottomRow.addView(libraryFolder, new LinearLayout.LayoutParams(0, -2, 1));
            bottomRow.addView(libraryChooseFolder);
            bottomRow.addView(downloadQueueButton);
            bottomRow.addView(libraryDownloadSelected);
            overlay.addView(downloadStrip, spaced(-1, -2, 6));
            overlay.addView(bottomRow, spaced(-1, -2, 6));
        } else {
            overlay.addView(libraryFolder, spaced(-1, -2, 10));
            overlay.addView(downloadStrip, spaced(-1, -2, 8));
            LinearLayout actions = row();
            actions.addView(libraryChooseFolder, new LinearLayout.LayoutParams(0, dp(48), 1));
            actions.addView(downloadQueueButton, new LinearLayout.LayoutParams(0, dp(48), 1));
            overlay.addView(actions, spaced(-1, -2, 6));
            overlay.addView(libraryDownloadSelected, spaced(-1, dp(48), 8));
        }
        return overlay;
    }

    /** Full-screen download queue with per-task progress. */
    private LinearLayout buildDownloadOverlay() {
        LinearLayout overlay = column();
        overlay.setBackgroundColor(color(R.attr.appBackground));
        overlay.setPadding(dp(16), dp(16), dp(16), dp(16));

        LinearLayout header = row();
        TextView title = text("下载任务", 20, color(R.attr.appText));
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        Button close = button("关闭", false, v -> downloadOverlay.setVisibility(View.GONE));
        header.addView(close);
        overlay.addView(header);

        downloadList = column();
        LinearLayout.LayoutParams listParams = new LinearLayout.LayoutParams(-1, 0, 1);
        listParams.topMargin = dp(12);
        overlay.addView(scroll(downloadList), listParams);

        LinearLayout footer = row();
        Button cancelCurrent = button("取消当前下载", false, v -> cancelCurrentDownload());
        Button clearFinished = button("清空已完成", false, v -> {
            downloadTasks.removeIf(DownloadTask::finished);
            refreshDownloadUi();
        });
        footer.addView(cancelCurrent, new LinearLayout.LayoutParams(0, dp(48), 1));
        footer.addView(clearFinished, new LinearLayout.LayoutParams(0, dp(48), 1));
        overlay.addView(footer, spaced(-1, -2, 8));
        return overlay;
    }

    private void openDownloads() {
        downloadOverlay.setVisibility(View.VISIBLE);
        refreshDownloadUi();
    }

    private void cancelCurrentDownload() {
        if (activeDownloadTask != null) {
            activeDownloadTask.state = DownloadTask.State.CANCELLED;
            for (DownloadTask task : downloadTasks) {
                if (task.state == DownloadTask.State.QUEUED) task.state = DownloadTask.State.CANCELLED;
            }
        }
        controller.cancelDownloads();
        activeDownloadTask = null;
        refreshDownloadUi();
        Toast.makeText(this, "已取消当前下载", Toast.LENGTH_SHORT).show();
    }

    /** Rebuilds the queue panel and the compact progress strip. */
    private void refreshDownloadUi() {
        if (downloadList == null) return;
        int queued = 0;
        int running = 0;
        int finished = 0;
        for (DownloadTask task : downloadTasks) {
            if (task.state == DownloadTask.State.QUEUED) queued++;
            else if (task.state == DownloadTask.State.RUNNING) running++;
            else if (task.finished()) finished++;
        }
        if (downloadOverlay.getVisibility() == View.VISIBLE) renderDownloadList();
        updateDownloadStrip(queued);
        if (downloadQueueButton != null) {
            boolean active = queued + running > 0;
            downloadQueueButton.setText(active ? "下载队列 (" + (queued + running) + ")" : "下载队列");
        }
        if (finished > 0 && queued + running == 0 && libraryStatus != null && activeDownloadTask == null) {
            libraryStatus.setText("下载队列已完成，共 " + finished + " 个任务");
        }
    }

    private void renderDownloadList() {
        downloadList.removeAllViews();
        for (DownloadTask task : downloadTasks) {
            LinearLayout card = column();
            card.setBackground(rounded(color(R.attr.appPanel), 14));
            card.setPadding(dp(12), dp(10), dp(12), dp(12));
            TextView name = text(task.title, 14, color(R.attr.appText));
            name.setTypeface(Typeface.DEFAULT_BOLD);
            card.addView(name);
            TextView status = text(task.statusText(), 11,
                    color(task.state == DownloadTask.State.FAILED ? R.attr.appWarning : R.attr.appMuted));
            card.addView(status, spaced(-1, -2, 4));
            ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            bar.setMax(100);
            bar.setProgress(task.percent());
            LinearLayout.LayoutParams barParams = new LinearLayout.LayoutParams(-1, dp(6));
            barParams.topMargin = dp(6);
            card.addView(bar, barParams);
            if (!task.errors.isEmpty()) {
                TextView errors = text(String.join("\n", task.errors), 10, color(R.attr.appWarning));
                card.addView(errors, spaced(-1, -2, 6));
            }
            LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(-1, -2);
            cardParams.bottomMargin = dp(10);
            downloadList.addView(card, cardParams);
        }
        if (downloadTasks.isEmpty()) {
            downloadList.addView(text("暂无下载任务。长按媒体下载原文件，或从媒体库批量下载。", 12, color(R.attr.appMuted)), spaced(-1, -2, 8));
        }
    }

    /** Compact always-visible progress bar on top of the gallery. */
    private void updateDownloadStrip(int queued) {
        downloadStrip.setVisibility(downloadTasks.isEmpty() ? View.GONE : View.VISIBLE);
        if (downloadTasks.isEmpty()) return;
        DownloadTask current = activeDownloadTask != null ? activeDownloadTask : downloadTasks.get(downloadTasks.size() - 1);
        downloadStripText.setText(current.title + " · " + current.statusText()
                + (queued > 0 ? " · 还有 " + queued + " 个任务排队" : ""));
        downloadStripProgress.setProgress(current.percent());
    }

    /** Full-screen viewer: pinch zoom, auto loads the JPEG original, switches to RAW embedded preview. */
    private FrameLayout buildViewerOverlay() {
        FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(color(R.attr.appPreview));

        viewerPreview = new PreviewView(this);
        viewerPreview.setReview(true);
        viewerPreview.setPlaceholder("正在读取照片", "上下滑动切换 · 双指缩放 · 双击复位");
        viewerPreview.setSwipeListener(next -> navigateViewer(next ? 1 : -1));
        overlay.addView(viewerPreview, new FrameLayout.LayoutParams(-1, -1));

        viewerVideo = new VideoView(this);
        FrameLayout.LayoutParams videoParams = new FrameLayout.LayoutParams(-1, -1);
        videoParams.topMargin = dp(72);
        videoParams.bottomMargin = dp(220);
        overlay.addView(viewerVideo, videoParams);
        viewerVideo.setVisibility(View.GONE);
        viewerVideoControls = new MediaController(this);
        viewerVideoControls.setAnchorView(viewerVideo);
        viewerVideo.setMediaController(viewerVideoControls);

        LinearLayout top = row();
        top.setPadding(dp(16), dp(12), dp(8), dp(12));
        top.setBackgroundColor(color(R.attr.appPreviewChrome));
        viewerTitle = text("", 16, color(R.attr.appText));
        viewerTitle.setTypeface(Typeface.DEFAULT_BOLD);
        top.addView(viewerTitle, new LinearLayout.LayoutParams(0, -2, 1));
        viewerClose = button("关闭", false, v -> closeViewer());
        top.addView(viewerClose);
        overlay.addView(top, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        LinearLayout bottom = column();
        bottom.setPadding(dp(16), dp(12), dp(16), dp(16));
        bottom.setBackgroundColor(color(R.attr.appPreviewChrome));
        viewerInfo = text("", 12, color(R.attr.appMuted));
        bottom.addView(viewerInfo);
        viewerVideoProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        viewerVideoProgress.setMax(100);
        viewerVideoProgress.setVisibility(View.GONE);
        bottom.addView(viewerVideoProgress, spaced(-1, dp(6), 4));

        LinearLayout navigation = row();
        viewerPrev = button("← 上一项", false, v -> navigateViewer(-1));
        viewerNext = button("下一项 →", false, v -> navigateViewer(1));
        navigation.addView(viewerPrev, new LinearLayout.LayoutParams(0, dp(44), 1));
        navigation.addView(viewerNext, new LinearLayout.LayoutParams(0, dp(44), 1));
        bottom.addView(navigation, spaced(-1, -2, 8));

        LinearLayout actions = row();
        viewerJpeg = button("JPEG 原图", false, v -> {
            if (viewerItem != null && viewerItem.jpegAsset() != null) viewerLoadLarge(viewerItem.jpegAsset());
        });
        viewerRaw = button("RAW 预览", false, v -> {
            if (viewerItem != null && viewerItem.rawAsset() != null) viewerLoadLarge(viewerItem.rawAsset());
        });
        viewerDownload = button("下载原图", true, v -> {
            if (viewerItem != null) requestDownload(viewerItem.assets, viewerItem.title());
        });
        viewerPlay = button("播放", false, v -> playViewerVideo());
        viewerPlay.setVisibility(View.GONE);
        actions.addView(viewerPlay, new LinearLayout.LayoutParams(0, dp(48), 1));
        actions.addView(viewerJpeg, new LinearLayout.LayoutParams(0, dp(48), 1));
        actions.addView(viewerRaw, new LinearLayout.LayoutParams(0, dp(48), 1));
        actions.addView(viewerDownload, new LinearLayout.LayoutParams(0, dp(48), 1));
        bottom.addView(actions, spaced(-1, -2, 10));
        overlay.addView(bottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        overlay.setVisibility(View.GONE);
        return overlay;
    }

    private void showViewer(CameraAlbumItem item) {
        if (item == null) return;
        stopViewerVideo();
        viewerItem = item;
        viewerLargeHandle = -1;
        viewerOverlay.setVisibility(View.VISIBLE);
        viewerPreview.setBitmap(item.coverBitmap());
        viewerPreview.setVisibility(View.VISIBLE);
        viewerPreview.setPlaceholder(item.isVideo() ? "视频预览" : "正在读取照片",
                item.isVideo() ? "点击播放，先读取到手机缓存" : "上下滑动切换 · 双指缩放 · 双击复位");
        updateViewerChrome();
        if (item.cover() != null && item.coverBitmap() == null) requestThumbnailForItem(item);
        CameraMediaEntry jpeg = item.jpegAsset();
        if (jpeg != null) viewerLoadLarge(jpeg);
    }

    /** Scrolls the viewer to the previous / next photo in the grid. */
    private void navigateViewer(int delta) {
        if (viewerItem == null || libraryItems.isEmpty()) return;
        int current = -1;
        for (int i = 0; i < libraryItems.size(); i++) {
            if (libraryItems.get(i).id.equals(viewerItem.id)) { current = i; break; }
        }
        int target = (current < 0 ? 0 : current) + delta;
        if (target < 0 || target >= libraryItems.size()) {
            Toast.makeText(this, current < 0 ? "当前不在媒体列表中" : (delta > 0 ? "已经是最后一项" : "已经是第一项"), Toast.LENGTH_SHORT).show();
            return;
        }
        CameraAlbumItem next = libraryItems.get(target);
        showViewer(next);
        viewerPreview.setAlpha(0.35f);
        viewerPreview.animate().alpha(1f).setDuration(160).start();
    }

    private void updateViewerChrome() {
        CameraAlbumItem item = viewerItem;
        if (item == null) return;
        int index = -1;
        for (int i = 0; i < libraryItems.size(); i++) {
            if (libraryItems.get(i).id.equals(item.id)) { index = i; break; }
        }
        viewerTitle.setText(index >= 0 ? item.title() + "  (" + (index + 1) + "/" + libraryItems.size() + ")" : item.title());
        viewerInfo.setText(item.subtitle() + " · " + item.badge() + ratingSuffix(item.photoRating())
                + (item.isVideo() ? " · 点击播放后缓存视频" : " · 上下滑动切换"));
        updateViewerButtons();
    }

    private static String ratingSuffix(int rating) {
        return switch (rating) {
            case PhotoRating.REJECTED -> " · 已拒绝";
            case 0 -> " · 未评级";
            case 1, 2, 3, 4, 5 -> " · " + rating + " 星";
            default -> "";
        };
    }

    private void closeViewer() {
        stopViewerVideo();
        viewerOverlay.setVisibility(View.GONE);
        viewerItem = null;
    }

    private void updateViewerButtons() {
        if (viewerJpeg == null) return;
        boolean hasItem = viewerItem != null;
        viewerJpeg.setVisibility(hasItem && viewerItem.hasJpeg() ? View.VISIBLE : View.GONE);
        viewerRaw.setVisibility(hasItem && viewerItem.hasRaw() ? View.VISIBLE : View.GONE);
        viewerPlay.setVisibility(hasItem && viewerItem.isVideo() ? View.VISIBLE : View.GONE);
        viewerPlay.setEnabled(hasItem && (viewerVideoFile != null || controller.connected())
                && viewerVideoCancelled == null && (viewerVideoFile == null || viewerVideoPrepared));
        viewerDownload.setText(hasItem && viewerItem.isVideo() ? "下载视频" : "下载原图");
        viewerDownload.setEnabled(hasItem && controller.connected());
        if (viewerPrev != null) viewerPrev.setEnabled(hasItem && libraryItems.size() > 1);
        if (viewerNext != null) viewerNext.setEnabled(hasItem && libraryItems.size() > 1);
    }

    private void viewerLoadLarge(CameraMediaEntry entry) {
        final int token = ++viewerRequestToken;
        Size target = new Size(getResources().getDisplayMetrics().widthPixels,
                getResources().getDisplayMetrics().heightPixels);
        controller.loadLargePreview(entry, target, new CameraController.MediaPreviewCallback() {
            @Override public void onStarted(CameraMediaEntry current) {
                if (!isCurrentPreview(token, current)) return;
                viewerInfo.setText("正在读取 " + current.displayName() + " …");
            }

            @Override public void onLoaded(CameraMediaEntry current, Bitmap bitmap, String note) {
                if (!isCurrentPreview(token, current)) return;
                viewerLargeHandle = current.handle;
                viewerPreview.setBitmap(bitmap);
                viewerInfo.setText(note + " · " + current.displayName() + ratingSuffix(current.displayedRating()));
                updatePreviewRatingUi();
            }

            @Override public void onError(CameraMediaEntry current, String error) {
                if (!isCurrentPreview(token, current)) return;
                viewerInfo.setText(error);
                updatePreviewRatingUi();
                Toast.makeText(getApplicationContext(), error, Toast.LENGTH_LONG).show();
            }
        });
    }

    private boolean isCurrentPreview(int token, CameraMediaEntry entry) {
        return token == viewerRequestToken && viewerItem != null
                && viewerOverlay.getVisibility() == View.VISIBLE
                && viewerItem.assets.stream().anyMatch(asset -> asset.handle == entry.handle
                        && asset.storageId == entry.storageId);
    }

    private void stopViewerVideo() {
        ++viewerRequestToken;
        if (viewerVideoCancelled != null) viewerVideoCancelled.set(true);
        viewerVideoCancelled = null;
        viewerVideoPrepared = false;
        if (viewerVideoControls != null) viewerVideoControls.hide();
        if (viewerVideo != null) {
            viewerVideo.setOnPreparedListener(null);
            viewerVideo.setOnCompletionListener(null);
            viewerVideo.setOnErrorListener(null);
            viewerVideo.stopPlayback();
            viewerVideo.setVisibility(View.GONE);
        }
        if (viewerVideoFile != null) controller.releaseVideo(viewerVideoFile);
        viewerVideoFile = null;
        if (viewerVideoProgress != null) viewerVideoProgress.setVisibility(View.GONE);
        if (viewerPlay != null) viewerPlay.setText("播放");
    }

    private void playViewerVideo() {
        if (viewerItem == null || !viewerItem.isVideo()) return;
        if (viewerVideoFile != null) {
            if (!viewerVideoPrepared) return;
            if (viewerVideo.isPlaying()) {
                viewerVideo.pause();
                viewerPlay.setText("继续播放");
            } else {
                viewerVideo.start();
                viewerPlay.setText("暂停");
                viewerVideoControls.show();
            }
            return;
        }
        if (viewerVideoCancelled != null) return;
        CameraMediaEntry entry = viewerItem.cover();
        final int token = ++viewerRequestToken;
        AtomicBoolean cancelled = new AtomicBoolean();
        viewerVideoCancelled = cancelled;
        viewerPlay.setEnabled(false);
        viewerVideoProgress.setProgress(0);
        viewerVideoProgress.setIndeterminate(true);
        viewerVideoProgress.setVisibility(View.VISIBLE);
        viewerInfo.setText("正在读取视频到手机缓存…");
        controller.loadVideoPreview(entry, cancelled, new CameraController.VideoPreviewCallback() {
            @Override public void onProgress(CameraMediaEntry current, long bytes, long total) {
                if (!isCurrentPreview(token, current)) return;
                viewerVideoProgress.setIndeterminate(total <= 0);
                if (total > 0) viewerVideoProgress.setProgress((int) Math.min(100, bytes * 100d / total));
                viewerInfo.setText("正在缓存 " + current.displayName() + " · "
                        + CameraMediaEntry.humanBytes(bytes) + " / " + CameraMediaEntry.humanBytes(total));
            }

            @Override public void onLoaded(CameraMediaEntry current, File file, long durationMillis) {
                if (!isCurrentPreview(token, current)) {
                    controller.releaseVideo(file);
                    return;
                }
                viewerVideoCancelled = null;
                viewerVideoFile = file;
                viewerVideoPrepared = false;
                viewerVideoProgress.setVisibility(View.GONE);
                viewerPreview.setBitmap(current.thumbnail);
                libraryAdapter.notifyDataSetChanged();
                viewerVideo.setVisibility(View.VISIBLE);
                viewerVideo.setOnPreparedListener(player -> {
                    if (!isCurrentPreview(token, current)) return;
                    viewerVideoPrepared = true;
                    viewerPlay.setEnabled(true);
                    viewerPreview.setVisibility(View.GONE);
                    long duration = durationMillis > 0 ? durationMillis : viewerVideo.getDuration();
                    viewerInfo.setText("已缓存 · " + current.displayName()
                            + (duration > 0 ? " · " + formatVideoDuration(duration) : ""));
                    if (resumed) {
                        viewerVideo.start();
                        viewerPlay.setText("暂停");
                    } else viewerPlay.setText("播放");
                    if (resumed) viewerVideoControls.show();
                });
                viewerVideo.setOnCompletionListener(player -> {
                    if (isCurrentPreview(token, current)) viewerPlay.setText("重播");
                });
                viewerVideo.setOnErrorListener((player, what, extra) -> {
                    if (!isCurrentPreview(token, current)) return true;
                    stopViewerVideo();
                    viewerPreview.setVisibility(View.VISIBLE);
                    viewerInfo.setText("系统不支持该视频编码或文件已损坏，仍可下载原视频");
                    updateViewerButtons();
                    return true; // Avoid the platform's generic blocking error dialog.
                });
                viewerVideo.setVideoPath(file.getAbsolutePath());
            }

            @Override public void onError(CameraMediaEntry current, String error) {
                if (!isCurrentPreview(token, current)) return;
                viewerVideoCancelled = null;
                viewerVideoProgress.setVisibility(View.GONE);
                viewerInfo.setText(error);
                updateViewerButtons();
            }
        });
    }

    private static String formatVideoDuration(long millis) {
        long seconds = millis / 1000;
        return seconds >= 3600
                ? String.format(Locale.getDefault(), "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
                : String.format(Locale.getDefault(), "%d:%02d", seconds / 60, seconds % 60);
    }

    private void showItemActions(CameraAlbumItem item) {
        if (item == null) return;
        boolean selected = selectedAlbumIds.contains(item.id);
        String[] options = {
                (item.isVideo() ? "下载视频（" : "下载原图（") + item.assets.size() + " 个文件 · " + CameraMediaEntry.humanBytes(item.totalBytes()) + "）",
                selected ? "取消选择该组" : "选择该组（用于批量下载）",
                item.isVideo() ? "预览视频" : "查看大图"
        };
        new AlertDialog.Builder(this).setTitle(item.title())
                .setItems(options, (dialog, which) -> {
                    if (which == 0) requestDownload(item.assets, item.title());
                    else if (which == 1) {
                        if (selected) selectedAlbumIds.remove(item.id);
                        else selectedAlbumIds.add(item.id);
                        updateLibrarySelectionUi();
                    } else showViewer(item);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    @Override public void onStateChanged() {
        if (connectionState == null) return;
        Camera camera = controller.camera();
        boolean connected = controller.connected();
        if (!connected) {
            if (libraryLoading || !libraryEntries.isEmpty() || !libraryStorage.needsInitialDiscovery()) {
                ++libraryLoadToken;
                libraryLoading = false;
                libraryStorage.reset();
                libraryFilter = MediaLibraryFilter.DEFAULT;
                reconcileFilterDates = false;
                libraryRatingError = null;
                libraryEntries.clear();
                resetLibraryView();
                libraryStatus.setText("相机连接已断开，请重新连接后读取存储卡");
                updateLibraryStorageButton();
            }
            if (viewerVideoCancelled != null || viewerVideoFile != null) {
                stopViewerVideo();
                viewerPreview.setVisibility(View.VISIBLE);
                viewerInfo.setText("相机连接已断开");
            }
            boolean failedDownloads = false;
            for (DownloadTask task : downloadTasks) {
                if (task.state == DownloadTask.State.RUNNING || task.state == DownloadTask.State.QUEUED) {
                    task.state = DownloadTask.State.FAILED;
                    task.errors.add("相机连接已断开");
                    failedDownloads = true;
                }
            }
            if (failedDownloads) {
                activeDownloadTask = null;
                refreshDownloadUi();
            }
        }
        String state = switch (controller.status) {
            case DISCONNECTED -> "未连接";
            case PERMISSION -> "等待 USB 授权";
            case CONNECTING -> "连接中";
            case CONNECTED -> "USB 已连接";
            case ERROR -> "连接异常";
        };
        connectionState.setText("● " + state);
        connectionState.setTextColor(color(controller.status == CameraController.Status.ERROR ? R.attr.appError : R.attr.appAccent));
        deviceName.setText(connected ? camera.getDeviceName() : "连接你的相机");
        message.setText(controller.message);
        connect.setText(connected ? "断开" : "连接相机");
        connect.setEnabled(controller.status != CameraController.Status.PERMISSION && controller.status != CameraController.Status.CONNECTING);
        live.setEnabled(connected && camera.isLiveViewSupported() && !controller.liveTransition && !controller.bulb);
        live.setText(controller.liveTransition ? "切换中…" : controller.live() ? "停止取景" : "实时取景");
        focus.setEnabled(connected && camera.isAutoFocusSupported() && !controller.focusPending && !controller.capturePending);
        focus.setText(controller.focusPending ? "对焦中…" : "对焦");
        shutter.setEnabled(connected && !controller.liveTransition && (!controller.capturePending || controller.bulb));
        shutter.setText(controller.bulb ? "结束" : controller.capturePending ? "…" : "拍摄");
        shutter.setAlpha(shutter.isEnabled() ? 1f : 0.45f);
        review.setEnabled(controller.lastPhoto != null);
        review.setAlpha(review.isEnabled() ? 1f : 0.5f);
        review.setText(reviewing ? "回看中 · 点击返回"
                : controller.lastPhoto == null ? "尚无新拍摄"
                : "已接收 " + controller.shotCount + " 张 · 点击回看");
        libraryButton.setEnabled(connected);
        preview.setReview(reviewing);
        preview.setBitmap(reviewing ? controller.lastPhoto : controller.live() ? controller.frame : null);
        preview.setPlaceholder(connected ? "相机已就绪" : "你的下一张作品，从这里开始",
                connected ? "开启实时取景，或打开媒体库浏览相机存储卡" : "USB 连接 · Canon / Nikon");
        metadata.setText(connected ? "模式 " + propertyText(camera, Camera.Property.ShootingMode)
                + "  ·  " + (controller.live() ? "LIVE VIEW" : "USB PTP") : "USB PTP · 远程控制");
        for (Map.Entry<Integer, Button> entry : properties.entrySet()) {
            int property = entry.getKey();
            Button button = entry.getValue();
            button.setText(button.getTag() + "  " + (connected ? propertyText(camera, property) : "—"));
            button.setEnabled(connected && !controller.bulb && camera.isSettingPropertyPossible(property)
                    && camera.getPropertyDesc(property).length > 0);
        }
        if (resumed && controller.live()) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        updateLibraryButtons();
    }

    @Override public void onFrame(Bitmap bitmap) { if (!reviewing) preview.setBitmap(bitmap); }

    private String propertyText(Camera camera, int property) {
        int value = camera.getProperty(property);
        if (value == Integer.MAX_VALUE) return "—";
        String formatted = camera.propertyToString(property, value);
        return formatted == null || formatted.isEmpty() || formatted.equals("?") ? "0x" + Integer.toHexString(value) : formatted;
    }

    private void chooseDevice() {
        if (controller.connected()) { controller.disconnect(); return; }
        List<UsbDevice> devices = controller.devices();
        if (devices.isEmpty()) { showGuide(); return; }
        String[] labels = new String[devices.size()];
        for (int i = 0; i < devices.size(); i++) {
            UsbDevice d = devices.get(i);
            String name = d.getProductName();
            labels[i] = (name == null ? "Canon / Nikon 相机" : name) + "\nUSB " + d.getDeviceName();
        }
        new AlertDialog.Builder(this).setTitle("选择 USB 相机").setItems(labels,
                (dialog, which) -> controller.connect(devices.get(which))).setNegativeButton("取消", null).show();
    }

    private void selectProperty(int property, String title) {
        Camera camera = controller.camera();
        if (!controller.connected() || !camera.isSettingPropertyPossible(property)) return;
        int[] values = camera.getPropertyDesc(property).clone();
        String[] labels = new String[values.length];
        int checked = -1;
        for (int i = 0; i < values.length; i++) {
            labels[i] = camera.propertyToString(property, values[i]);
            if (labels[i] == null || labels[i].isEmpty() || labels[i].equals("?")) labels[i] = "0x" + Integer.toHexString(values[i]);
            if (values[i] == camera.getProperty(property)) checked = i;
        }
        new AlertDialog.Builder(this).setTitle(title).setSingleChoiceItems(labels, checked, (dialog, which) -> {
            if (controller.connected() && controller.camera() == camera && camera.isSettingPropertyPossible(property))
                camera.setProperty(property, values[which]);
            dialog.dismiss();
        }).setNegativeButton("取消", null).show();
    }

    private void driveLens(int direction) {
        Camera camera = controller.camera();
        if (controller.connected() && camera.isDriveLensSupported() && controller.live()) camera.driveLens(direction, Camera.DriveLens.Soft);
    }

    private void showGuide() {
        new AlertDialog.Builder(this).setTitle("让相机连接到手机")
                .setMessage("1. 使用支持数据传输的 USB 线和 OTG 转接头。\n\n2. 开启相机，将 USB 模式设置为 PTP / 电脑遥控，关闭相机 Wi‑Fi。\n\n3. 点击「连接相机」，选择设备并允许 USB 访问。\n\n4. 打开「媒体库」，照片和视频以网格方式边加载边显示，JPEG+RAW 自动配对为一组。\n\n5. 点击照片查看大图（支持双指缩放），或点击视频预览后按「播放」缓存并播放视频。系统不支持的编码仍可下载原文件。\n\n6. 长按媒体可下载，或多选照片和视频批量下载。\n\n批量下载支持在后台继续进行；视频播放前需完整读取到手机缓存，请预留存储空间。")
                .setPositiveButton("知道了", null).show();
    }

    private void openLibrary() {
        if (!controller.connected()) {
            Toast.makeText(this, "请先连接相机", Toast.LENGTH_SHORT).show();
            return;
        }
        libraryOverlay.setVisibility(View.VISIBLE);
        clearNewPhotoBadge();
        if (libraryLoading) {
            updateLibraryButtons();
        } else if (libraryStorage.needsInitialDiscovery() || libraryLoadError != null) {
            refreshLibrary();          // 完成后才会开启直播轮询，避免与首次扫描重复发布
        } else {
            updateLibraryButtons();
            prefetchVisibleThumbnails(libraryGrid.getFirstVisiblePosition(), libraryGrid.getChildCount());
            controller.setLiveFeed(true);
            if (libraryFilter.usesRating()) applyLibrarySnapshot(libraryEntries, true);
        }
    }

    private void closeLibrary() {
        cancelRatingBatch();
        libraryOverlay.setVisibility(View.GONE);
        controller.setLiveFeed(false);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("libraryOpen", libraryOverlay.getVisibility() == View.VISIBLE);
        Integer storageId = libraryStorage.selectedId() != null ? libraryStorage.selectedId() : restoredLibraryStorageId;
        if (storageId != null) state.putInt("libraryStorageId", storageId);
        state.putString("libraryFilterType", libraryFilter.type().name());
        state.putLongArray("libraryFilterDates", libraryFilter.days().stream().mapToLong(LocalDate::toEpochDay).toArray());
        state.putBoolean("libraryFilterUnknownDate", libraryFilter.unknownDay());
        state.putString("libraryFilterStars", libraryFilter.stars().name());
        state.putString("libraryFilterSort", libraryFilter.sort().name());
    }

    private void chooseLibraryStorage() {
        List<Integer> ids = new ArrayList<>();
        ids.add(null);
        ids.addAll(libraryStorage.available().keySet());
        String[] labels = new String[ids.size()];
        for (int i = 0; i < ids.size(); i++) labels[i] = libraryStorage.label(ids.get(i));
        new AlertDialog.Builder(this).setTitle("浏览相机存储卡")
                .setSingleChoiceItems(labels, ids.indexOf(libraryStorage.selectedId()), (dialog, which) -> {
                    Integer id = ids.get(which);
                    if (!controller.connected() || (id != null && !libraryStorage.available().containsKey(id))) {
                        Toast.makeText(this, "存储卡已不可用，请刷新列表", Toast.LENGTH_SHORT).show();
                    } else switchLibraryStorage(id);
                    dialog.dismiss();
                })
                .setNeutralButton("刷新存储卡", (dialog, which) -> refreshLibrary())
                .setNegativeButton("取消", null).show();
    }

    private void switchLibraryStorage(Integer id) {
        if (!libraryStorage.select(id)) return;
        reconcileFilterDates = true;
        resetLibraryView();
        updateLibraryStorageButton();
        applyLibrarySnapshot(new ArrayList<>(libraryEntries), !libraryLoading);
    }

    private void updateLibraryStorageButton() {
        if (libraryStorageButton == null) return;
        String label = libraryStorage.label(libraryStorage.selectedId());
        libraryStorageButton.setText("存储卡：" + label + " ▾");
        libraryStorageButton.setContentDescription("当前浏览：" + label + "，点击切换或刷新存储卡");
        libraryStorageButton.setEnabled(controller.connected());
    }

    private void showLibraryFilters() {
        new MediaLibraryFilterDialog(this, libraryFilter, libraryDates, libraryUndated,
                controller.canReadPhotoRatings(), libraryLoading, filter -> {
            if (!controller.connected() || filter.equals(libraryFilter)) return;
            libraryFilter = filter;
            resetLibraryView();
            updateLibraryFilterButton();
            applyLibrarySnapshot(libraryEntries, !libraryLoading);
        }).show();
    }

    private void updateLibraryFilterButton() {
        if (libraryFilterButton == null) return;
        int count = libraryFilter.conditions();
        String label = count == 0 ? "筛选 / 排序" : "筛选 · " + count;
        libraryFilterButton.setText(label);
        libraryFilterButton.setContentDescription(count == 0 ? label : "筛选与排序，已启用 " + count + " 项条件");
        libraryFilterButton.setEnabled(controller.connected());
    }

    private void cancelRatingBatch() {
        if (ratingBatchCancellation == null) return;
        ratingBatchCancellation.set(true);
        ratingBatchCancellation = null;
    }

    private void requestRatingBatch(List<CameraMediaEntry> batch) {
        if (ratingBatchCancellation != null || libraryLoading || libraryRatingError != null
                || !resumed || libraryOverlay.getVisibility() != View.VISIBLE || batch.isEmpty()
                || !controller.canReadPhotoRatings()) return;
        AtomicBoolean cancellation = new AtomicBoolean();
        ratingBatchCancellation = cancellation;
        controller.loadPhotoRatings(batch, !libraryFilter.usesRating(), cancellation::get, error -> {
            if (ratingBatchCancellation != cancellation) return;
            ratingBatchCancellation = null;
            libraryRatingError = error;
            if (libraryFilter.usesRating()) applyLibrarySnapshot(libraryEntries, !libraryLoading);
            else {
                libraryAdapter.notifyDataSetChanged();
                requestVisibleRating();
            }
        });
    }

    private void requestVisibleRating() {
        if (libraryFilter.usesRating() || ratingBatchCancellation != null || libraryLoading
                || libraryRatingError != null || !resumed || libraryOverlay.getVisibility() != View.VISIBLE
                || !controller.canReadPhotoRatings()) return;
        int first = Math.max(0, libraryGrid.getFirstVisiblePosition());
        int end = Math.min(libraryItems.size(), first + libraryGrid.getChildCount());
        for (int position = first; position < end; position++) {
            CameraAlbumItem item = libraryItems.get(position);
            CameraMediaEntry cover = item.cover();
            if (cover == null || (cover.thumbnail == null && !failedThumbnailHandles.contains(cover.handle))
                    || item.photoRating() != PhotoRating.UNKNOWN) continue;
            for (CameraMediaEntry asset : item.assets) {
                if (!asset.needsOriginalRating()) continue;
                requestRatingBatch(List.of(asset));
                return;
            }
        }
    }

    private final Runnable reapplyRatingFilter = () -> {
        if (resumed && libraryOverlay.getVisibility() == View.VISIBLE && libraryFilter.usesRating())
            applyLibrarySnapshot(libraryEntries, !libraryLoading);
    };

    private void updatePreviewRatingUi() {
        libraryAdapter.notifyDataSetChanged();
        if (libraryFilter.usesRating()) {
            libraryGrid.removeCallbacks(reapplyRatingFilter);
            libraryGrid.postDelayed(reapplyRatingFilter, 120);
        }
    }

    private void resetLibraryView() {
        ++libraryMergeToken;
        cancelRatingBatch();
        libraryDates = Collections.emptyMap();
        libraryUndated = 0;
        libraryGrid.smoothScrollBy(0, 0);
        libraryItems.clear();
        selectedAlbumIds.clear();
        pendingThumbnailHandles.clear();
        failedThumbnailHandles.clear();
        clearNewPhotoBadge();
        if (viewerItem != null) closeViewer();
        libraryAdapter.replace(Collections.emptyList());
        libraryGrid.setSelection(0);
        updateLibrarySelectionUi();
    }

    private void scrollLibraryToEdge(boolean bottom) {
        int count = libraryAdapter.getCount();
        if (count == 0) return;
        // Stop an active fling before jumping, without binding every intervening thumbnail.
        libraryGrid.smoothScrollBy(0, 0);
        libraryGrid.setSelection(bottom ? count - 1 : 0);
        if (!bottom) clearNewPhotoBadge();
    }

    private void updateLibraryNavigation() {
        if (libraryScrollTop == null || libraryScrollBottom == null || libraryPosition == null) return;
        int count = libraryAdapter.getCount();
        boolean hasVisibleItems = count > 0 && libraryGrid.getChildCount() > 0;
        boolean canScrollUp = hasVisibleItems && libraryGrid.canScrollVertically(-1);
        boolean canScrollDown = hasVisibleItems && libraryGrid.canScrollVertically(1);
        libraryScrollTop.setEnabled(canScrollUp);
        libraryScrollTop.setAlpha(canScrollUp ? 1f : 0.4f);
        libraryScrollBottom.setEnabled(canScrollDown);
        libraryScrollBottom.setAlpha(canScrollDown ? 1f : 0.4f);
        int first = hasVisibleItems ? Math.min(count, libraryGrid.getFirstVisiblePosition() + 1) : 0;
        int last = hasVisibleItems ? Math.min(count, libraryGrid.getLastVisiblePosition() + 1) : 0;
        String position = first + "–" + last + " / " + count;
        if (count == 0) position = "暂无媒体";
        else if (!hasVisibleItems) position = "共 " + count + " 项";
        if (!position.contentEquals(libraryPosition.getText())) {
            libraryPosition.setText(position);
            libraryPosition.setContentDescription(hasVisibleItems
                    ? "当前显示第 " + first + " 至 " + last + " 项，共 " + count + " 项"
                    : position);
        }
    }

    private void refreshLibrary() {
        loadLibrary(false);
    }

    /** 长按「刷新」可用：忽略缓存重扫全部元数据。 */
    private void rescanLibrary() {
        loadLibrary(true);
    }

    private void loadLibrary(boolean forceFull) {
        if (!controller.connected()) {
            libraryStatus.setText("请先连接相机");
            return;
        }
        final int loadToken = ++libraryLoadToken;
        ++libraryMergeToken;
        libraryLoading = true;
        libraryLoadError = null;
        libraryRatingError = null;
        cancelRatingBatch();
        controller.setLiveFeed(false);
        // 已有缓存时走增量同步：保留当前列表，只读取相机里新增的对象。
        boolean incremental = !forceFull && controller.hasMediaCache() && !libraryEntries.isEmpty();
        if (!incremental) {
            libraryStatus.setText(forceFull ? "正在重新扫描相机媒体…" : "正在从相机读取媒体元数据…");
            libraryEntries.clear();
            resetLibraryView();
        } else {
            libraryStatus.setText("正在同步相机新文件…");
        }

        controller.loadMediaLibrary(new CameraController.MediaLibraryCallback() {
            @Override public void onStarted() {
                if (loadToken != libraryLoadToken) return;
                libraryRefresh.setEnabled(false);
                libraryStatus.setText(incremental ? "正在同步相机新文件…" : "正在从相机读取媒体元数据…");
            }

            @Override public void onStorages(Map<Integer, String> storages, List<String> warnings) {
                if (loadToken != libraryLoadToken) return;
                boolean removedSelection = libraryStorage.update(storages);
                if (restoredLibraryStorageId != null) {
                    if (storages.containsKey(restoredLibraryStorageId)) libraryStorage.select(restoredLibraryStorageId);
                    else removedSelection = true;
                    restoredLibraryStorageId = null;
                    reconcileFilterDates = true;
                }
                boolean removedEntries = libraryEntries.removeIf(entry -> !storages.containsKey(entry.storageId));
                if (removedSelection) {
                    reconcileFilterDates = true;
                    resetLibraryView();
                }
                if (removedSelection || !warnings.isEmpty()) {
                    String notice = removedSelection ? "原存储卡已不可用，已切换到全部存储卡"
                            : storages.isEmpty() ? "无法读取任何存储卡" : "部分存储卡无法读取";
                    if (!warnings.isEmpty()) notice += "\n" + String.join("；", warnings);
                    if (storages.isEmpty() && !warnings.isEmpty()) {
                        libraryLoadError = notice;
                        libraryStatus.setText(notice);
                    }
                    Toast.makeText(MainActivity.this, notice, Toast.LENGTH_LONG).show();
                }
                updateLibraryStorageButton();
                if (removedSelection || removedEntries)
                    applyLibrarySnapshot(new ArrayList<>(libraryEntries), false);
            }

            @Override public void onProgress(int loaded, int total) {
                if (loadToken != libraryLoadToken) return;
                libraryStatus.setText(total <= 0 ? "相机中没有可识别的图片"
                        : incremental ? "同步新照片 " + loaded + " / " + total
                        : "已读取元数据 " + loaded + " / " + total + " · 网格实时填充中");
            }

            @Override public void onBatch(List<CameraMediaEntry> entries) {
                if (loadToken != libraryLoadToken) return;
                applyLibrarySnapshot(entries, false);
            }

            @Override public void onLoaded(List<CameraMediaEntry> entries) {
                if (loadToken != libraryLoadToken) return;
                libraryLoading = false;
                libraryRefresh.setEnabled(true);
                applyLibrarySnapshot(entries, true);
                updateLibraryButtons();
                if (libraryOverlay.getVisibility() == View.VISIBLE) controller.setLiveFeed(true);
            }

            @Override public void onError(String error) {
                if (loadToken != libraryLoadToken) return;
                libraryLoading = false;
                libraryLoadError = error;
                libraryRefresh.setEnabled(true);
                libraryStatus.setText(error);
                Toast.makeText(getApplicationContext(), error, Toast.LENGTH_LONG).show();
                updateLibraryButtons();
                if (libraryOverlay.getVisibility() == View.VISIBLE) controller.setLiveFeed(true);
            }
        }, forceFull);
        updateLibraryButtons();
    }

    /** Merge JPEG+RAW pairs off the UI thread, then swap the grid contents atomically. */
    private void applyLibrarySnapshot(List<CameraMediaEntry> entries, boolean finalBatch) {
        applyLibrarySnapshot(entries, finalBatch, -1);
    }

    /** @param focusHandle when >= 0 this is a live-feed insert: warm its thumbnail and scroll nicely. */
    private void applyLibrarySnapshot(List<CameraMediaEntry> entries, boolean finalBatch, int focusHandle) {
        final int token = ++libraryMergeToken;
        final List<CameraMediaEntry> allEntries = new ArrayList<>(entries);
        libraryEntries.clear();
        libraryEntries.addAll(allEntries);
        final List<CameraMediaEntry> snapshot = libraryStorage.filter(allEntries);
        final MediaLibraryFilter selected = libraryFilter;
        final boolean pruneDates = finalBatch && reconcileFilterDates;
        exports.execute(() -> {
            final List<CameraAlbumItem> merged = CameraAlbumItem.mergePairs(snapshot);
            Map<LocalDate, Integer> dates = new HashMap<>();
            int undated = 0;
            for (CameraAlbumItem item : merged) {
                if (item.day == null) undated++;
                else dates.merge(item.day, 1, Integer::sum);
            }
            final int missingDates = undated;
            MediaLibraryFilter filter = pruneDates ? selected.availableDates(dates.keySet(), missingDates > 0) : selected;
            List<CameraAlbumItem> visible = filter.apply(merged);
            List<CameraMediaEntry> ratings = filter.nextRatingBatch(merged, 4);
            runOnUiThread(() -> {
                if (token != libraryMergeToken) return;
                libraryDates = dates;
                libraryUndated = missingDates;
                if (pruneDates) {
                    reconcileFilterDates = false;
                    if (!filter.equals(selected)) {
                        libraryFilter = filter;
                        Toast.makeText(this, "已移除当前存储范围内不可用的日期条件", Toast.LENGTH_SHORT).show();
                    }
                }
                libraryItems.clear();
                libraryItems.addAll(visible);
                selectedAlbumIds.retainAll(visible.stream().map(item -> item.id).collect(Collectors.toSet()));
                libraryAdapter.replace(libraryItems);
                requestRatingBatch(ratings);
                if (libraryLoadError == null && activeDownloadTask == null) {
                    if (filter.conditions() > 0) {
                        String status = "显示 " + visible.size() + " / " + merged.size() + " 项";
                        if (libraryLoading) status += " · 正在读取媒体";
                        if (filter.usesRating()) {
                            if (libraryRatingError != null) status += " · " + libraryRatingError;
                            else if (!controller.canReadPhotoRatings()) status += " · 相机不支持分段读取星标";
                            else if (ratingBatchCancellation != null || !ratings.isEmpty()) status += " · 正在读取照片星标";
                        }
                        if (visible.isEmpty()) status += " · 暂无符合条件的媒体";
                        libraryStatus.setText(status);
                    } else if (focusHandle >= 0) {
                        libraryStatus.setText("新照片已加入 · 共 " + visible.size() + " 组 / " + snapshot.size() + " 个文件");
                    } else libraryStatus.setText(libraryItems.isEmpty()
                            ? (finalBatch
                            ? (libraryStorage.available().isEmpty() ? "未检测到可用存储卡，请插卡后刷新"
                            : "当前存储卡中没有可浏览的照片或视频") : "正在从相机读取媒体元数据…")
                            : finalBatch
                            ? "共 " + libraryItems.size() + " 项 / " + snapshot.size() + " 个文件 · 点击预览，长按下载"
                            : "已加载 " + libraryItems.size() + " 组，持续读取中…");
                }
                prefetchVisibleThumbnails(libraryGrid.getFirstVisiblePosition(), libraryGrid.getChildCount());
                if (focusHandle >= 0) {
                    for (CameraAlbumItem item : visible) {
                        if (item.assets.stream().noneMatch(asset -> asset.handle == focusHandle)) continue;
                        requestThumbnailForItem(item);
                        if (libraryOverlay.getVisibility() == View.VISIBLE && !libraryGrid.canScrollVertically(-1)) {
                            libraryGrid.setSelection(0);
                            clearNewPhotoBadge();
                        } else {
                            newPhotoCount++;
                            updateNewPhotoBadge();
                        }
                        break;
                    }
                }
                updateLibrarySelectionUi();
                if (viewerOverlay != null && viewerOverlay.getVisibility() == View.VISIBLE) updateViewerChrome();
            });
        });
    }

    private void requestThumbnailForItem(CameraAlbumItem item) {
        if (item == null) return;
        CameraMediaEntry cover = item.cover();
        if (cover == null || cover.thumbnail != null) return;
        if (failedThumbnailHandles.contains(cover.handle)) return;
        if (!pendingThumbnailHandles.add(cover.handle)) return;
        int previousRating = cover.displayedRating();
        controller.loadThumbnail(cover, new CameraController.ThumbnailCallback() {
            @Override public void onLoaded(CameraMediaEntry entry, Bitmap bitmap) {
                pendingThumbnailHandles.remove(entry.handle);
                if (bitmap == null) { failedThumbnailHandles.add(entry.handle); return; }
                if (previousRating != entry.displayedRating()) updatePreviewRatingUi();
                else libraryAdapter.notifyDataSetChanged();
                requestVisibleRating();
                if (viewerOverlay.getVisibility() == View.VISIBLE && viewerItem != null && viewerItem.cover() != null
                        && viewerItem.cover().handle == entry.handle && viewerLargeHandle != entry.handle) {
                    viewerPreview.setBitmap(bitmap);
                }
            }

            @Override public void onError(CameraMediaEntry entry, String message) {
                pendingThumbnailHandles.remove(entry.handle);
                // Remember failures so the grid stops re-requesting files the camera cannot serve.
                if (entry.thumbnail == null) failedThumbnailHandles.add(entry.handle);
                if (previousRating != entry.displayedRating()) updatePreviewRatingUi();
                requestVisibleRating();
            }
        });
    }

    /** 图片直播：相机一拍完，新照片立刻插到网格最前面。 */
    private void onLiveMediaAdded(CameraMediaEntry entry) {
        if (entry == null) return;
        for (int i = 0; i < libraryEntries.size(); i++) {
            CameraMediaEntry existing = libraryEntries.get(i);
            if (existing.handle != entry.handle) continue;
            if (!existing.hasKnownStorage() && entry.hasKnownStorage()) {
                libraryEntries.set(i, entry);
                applyLibrarySnapshot(libraryEntries, !libraryLoading);
            }
            return;
        }
        controller.applyCapturedThumbnail(entry);          // 用拍摄回调带回的位图做即时缩略图
        libraryEntries.add(entry);
        if (!libraryStorage.includes(entry)) return;
        applyLibrarySnapshot(libraryEntries, !libraryLoading, entry.handle);
    }

    private void updateNewPhotoBadge() {
        boolean show = newPhotoCount > 0 && libraryOverlay.getVisibility() == View.VISIBLE;
        if (newPhotoChip != null) {
            newPhotoChip.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) newPhotoChip.setText(newPhotoCount + " 张新照片 · 点击查看");
        }
        if (libraryButton != null) {
            libraryButton.setText(newPhotoCount > 0 ? "媒体库 ● " + newPhotoCount : "媒体库");
        }
    }

    private void clearNewPhotoBadge() {
        if (newPhotoCount == 0) return;
        newPhotoCount = 0;
        updateNewPhotoBadge();
    }

    private void prefetchVisibleThumbnails(int firstVisibleItem, int visibleItemCount) {
        int end = Math.min(libraryAdapter.getCount(), firstVisibleItem + Math.max(visibleItemCount, 0) + 12);
        for (int position = Math.max(0, firstVisibleItem); position < end; position++)
            requestThumbnailForItem(libraryAdapter.itemAt(position));
        requestVisibleRating();
    }

    private void updateLibrarySelectionUi() {
        libraryAdapter.setSelectedIds(selectedAlbumIds);
        int groups = selectedAlbumIds.size();
        int files = selectedEntries().size();
        librarySelection.setText(groups == 0 ? "未选择媒体"
                : "已选择 " + groups + " 项 / " + files + " 个文件");
        updateLibraryButtons();
    }

    private void updateLibraryButtons() {
        boolean visible = libraryOverlay != null && libraryOverlay.getVisibility() == View.VISIBLE;
        boolean connected = controller != null && controller.connected();
        boolean hasEntries = !libraryItems.isEmpty();
        if (libraryRefresh != null) libraryRefresh.setEnabled(connected && !libraryLoading);
        updateLibraryStorageButton();
        updateLibraryFilterButton();
        if (librarySelectAll != null) librarySelectAll.setEnabled(hasEntries);
        if (libraryClear != null) libraryClear.setEnabled(!selectedAlbumIds.isEmpty());
        if (libraryDownloadSelected != null) libraryDownloadSelected.setEnabled(connected && !selectedAlbumIds.isEmpty());
        if (libraryChooseFolder != null) libraryChooseFolder.setEnabled(visible);
        if (libraryLiveIndicator != null) libraryLiveIndicator.setVisibility(connected ? View.VISIBLE : View.GONE);
        if (libraryFolder != null) libraryFolder.setText(downloadFolderUri == null ? "下载目录：未选择" : "下载目录：" + folderLabel(downloadFolderUri));
        updateLibraryNavigation();
        updateViewerButtons();
    }

    private List<CameraMediaEntry> selectedEntries() {
        if (selectedAlbumIds.isEmpty()) return Collections.emptyList();
        List<CameraMediaEntry> entries = new ArrayList<>();
        for (CameraAlbumItem item : libraryItems) if (selectedAlbumIds.contains(item.id)) entries.addAll(item.assets);
        return entries;
    }

    private String selectedTitle() {
        int groups = selectedAlbumIds.size();
        return groups == 0 ? "已选媒体" : "已选 " + groups + " 项";
    }

    /** Enqueues a download job, shows a visible "joined queue" confirmation and starts draining. */
    private void requestDownload(List<CameraMediaEntry> entries, String title) {
        if (entries == null || entries.isEmpty()) {
            Toast.makeText(this, "请先选择要下载的媒体", Toast.LENGTH_SHORT).show();
            return;
        }
        if (downloadFolderUri == null) {
            ArrayList<String> ids = new ArrayList<>();
            for (CameraAlbumItem item : libraryItems) {
                for (CameraMediaEntry entry : entries) {
                    if (item.assets.contains(entry)) { ids.add(item.id); break; }
                }
            }
            pendingDownloadTitle = title;
            pickDownloadFolder(ids);
            return;
        }
        String jobTitle = title == null || title.isEmpty() ? (entries.size() + " 个文件") : title;
        long totalBytes = 0;
        for (CameraMediaEntry entry : entries) totalBytes += Math.max(0, entry.sizeBytes);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED
                && !getPreferences(MODE_PRIVATE).getBoolean("download_notification_requested", false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("download_notification_requested", true).apply();
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, DOWNLOAD_NOTIFICATIONS);
        }
        DownloadTask task = new DownloadTask("task-" + (++downloadTaskSeq), jobTitle, new ArrayList<>(entries));
        task.totalBytes = totalBytes;
        task.fileTotal = entries.size();
        downloadTasks.add(task);
        int queuedAhead = 0;
        for (DownloadTask other : downloadTasks) if (other.state == DownloadTask.State.QUEUED) queuedAhead++;
        refreshDownloadUi();
        Toast.makeText(getApplicationContext(), "已加入下载队列：" + jobTitle
                + (queuedAhead > 1 ? "（前面还有 " + (queuedAhead - 1) + " 个任务）" : ""), Toast.LENGTH_LONG).show();
        if (libraryStatus != null) libraryStatus.setText("已加入下载队列：" + jobTitle + " · " + CameraMediaEntry.humanBytes(totalBytes));
        // The in-gallery progress strip is hidden behind the viewer, so surface the queue instead.
        if (libraryOverlay.getVisibility() != View.VISIBLE) openDownloads();
        startNextDownload();
    }

    private void startNextDownload() {
        if (activeDownloadTask != null) return;
        DownloadTask task = null;
        for (DownloadTask candidate : downloadTasks) {
            if (candidate.state == DownloadTask.State.QUEUED) { task = candidate; break; }
        }
        if (task == null) { refreshDownloadUi(); return; }
        final DownloadTask job = task;
        activeDownloadTask = job;
        job.state = DownloadTask.State.RUNNING;
        refreshDownloadUi();
        controller.downloadMedia(downloadFolderUri, job.entries, new CameraController.DownloadCallback() {
            @Override public void onStarted(int totalFiles, long totalBytes) {
                if (activeDownloadTask != job) return;
                job.fileTotal = totalFiles;
                job.totalBytes = Math.max(totalBytes, job.totalBytes);
                job.stage = "开始传输";
                refreshDownloadUi();
            }

            @Override public void onFileStarted(int index, int totalFiles, String filename, long fileBytes, long totalBytes) {
                if (activeDownloadTask != job) return;
                job.fileIndex = index;
                job.fileTotal = totalFiles;
                job.currentFile = filename;
                job.stage = "读取中";
                refreshDownloadUi();
            }

            @Override public void onFileProgress(int index, int totalFiles, String filename, long fileProgressBytes, long fileBytes,
                                                 long completedBytes, long totalBytes, long bytesPerSecond, String stage) {
                if (activeDownloadTask != job) return;
                job.fileIndex = index;
                job.fileTotal = totalFiles;
                job.currentFile = filename;
                job.fileBytes = fileBytes;
                job.fileProgressBytes = fileProgressBytes;
                job.completedBytes = completedBytes;
                job.totalBytes = Math.max(totalBytes, job.totalBytes);
                job.bytesPerSecond = bytesPerSecond;
                job.stage = stage;
                refreshDownloadUi();
            }

            @Override public void onCompleted(int successCount, int totalFiles, long totalBytes, List<String> errors) {
                if (activeDownloadTask != job) return;
                job.errors.clear();
                if (errors != null) job.errors.addAll(errors);
                if (job.state != DownloadTask.State.CANCELLED) {
                    job.state = errors == null || errors.isEmpty() ? DownloadTask.State.DONE : DownloadTask.State.FAILED;
                }
                job.completedBytes = totalBytes;
                activeDownloadTask = null;
                refreshDownloadUi();
                Toast.makeText(getApplicationContext(),
                        job.state == DownloadTask.State.DONE ? "下载完成：" + job.title
                                : job.state == DownloadTask.State.CANCELLED ? "已取消：" + job.title
                                : "下载结束：" + job.title + "，失败 " + job.errors.size() + " 个文件",
                        Toast.LENGTH_LONG).show();
                startNextDownload();
            }

            @Override public void onError(String message) {
                if (activeDownloadTask != job) return;
                if (job.state != DownloadTask.State.CANCELLED) job.state = DownloadTask.State.FAILED;
                if (message != null && !message.isEmpty()) job.errors.add(message);
                activeDownloadTask = null;
                refreshDownloadUi();
                Toast.makeText(getApplicationContext(), message, Toast.LENGTH_LONG).show();
                startNextDownload();
            }
        });
    }

    private void pickDownloadFolder(ArrayList<String> albumIdsAfterPick) {
        pendingDownloadAlbumIds = albumIdsAfterPick;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(intent, PICK_DOWNLOAD_FOLDER);
    }

    private void exportPreview() {
        if (controller.lastPhoto == null) { Toast.makeText(this, "请先拍摄一张 JPEG 照片", Toast.LENGTH_SHORT).show(); return; }
        exportBitmap = controller.lastPhoto;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("image/jpeg").putExtra(Intent.EXTRA_TITLE, "LSMORE-" + System.currentTimeMillis() + "-preview.jpg");
        startActivityForResult(intent, EXPORT_PREVIEW);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == EXPORT_PREVIEW) {
            Bitmap bitmap = exportBitmap;
            exportBitmap = null;
            if (resultCode != RESULT_OK || data == null || data.getData() == null || bitmap == null) return;
            Uri uri = data.getData();
            android.content.ContentResolver resolver = getApplicationContext().getContentResolver();
            exports.execute(() -> {
                String result;
                try (OutputStream stream = resolver.openOutputStream(uri, "w")) {
                    if (stream == null || !bitmap.compress(Bitmap.CompressFormat.JPEG, 95, stream)) throw new IllegalStateException("写入失败");
                    result = "JPEG 预览已导出";
                } catch (Exception e) { result = "导出失败：" + e.getMessage(); }
                String notification = result;
                runOnUiThread(() -> Toast.makeText(getApplicationContext(), notification, Toast.LENGTH_LONG).show());
            });
            return;
        }
        if (requestCode == PICK_DOWNLOAD_FOLDER) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                pendingDownloadAlbumIds = null;
                return;
            }
            downloadFolderUri = data.getData();
            boolean readGranted = (data.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0;
            boolean writeGranted = (data.getFlags() & Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0;
            try {
                if (readGranted && writeGranted) getContentResolver().takePersistableUriPermission(downloadFolderUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                else if (writeGranted) getContentResolver().takePersistableUriPermission(downloadFolderUri,
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                else if (readGranted) getContentResolver().takePersistableUriPermission(downloadFolderUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (RuntimeException ignored) { }
            getPreferences(MODE_PRIVATE).edit().putString("download_tree_uri", downloadFolderUri.toString()).apply();
            updateLibraryButtons();
            if (pendingDownloadAlbumIds != null && !pendingDownloadAlbumIds.isEmpty()) {
                Set<String> ids = new LinkedHashSet<>(pendingDownloadAlbumIds);
                pendingDownloadAlbumIds = null;
                List<CameraMediaEntry> entries = new ArrayList<>();
                for (CameraAlbumItem item : libraryItems) if (ids.contains(item.id)) entries.addAll(item.assets);
                String title = pendingDownloadTitle != null ? pendingDownloadTitle : selectedTitle();
                pendingDownloadTitle = null;
                requestDownload(entries, title);
            }
        }
    }

    private String folderLabel(Uri treeUri) {
        try {
            String id = DocumentsContract.getTreeDocumentId(treeUri);
            int slash = id.lastIndexOf(':');
            return slash >= 0 && slash < id.length() - 1 ? id.substring(slash + 1) : id;
        } catch (RuntimeException e) {
            return treeUri.toString();
        }
    }

    private void handleUsbIntent(Intent intent) {
        UsbDevice device = CameraController.deviceExtra(intent);
        if (device != null && CameraController.findInterface(device) != null
                && controller.devices().stream().anyMatch(d -> d.getDeviceName().equals(device.getDeviceName()))) controller.connect(device);
    }

    @Override protected void onNewIntent(Intent intent) { super.onNewIntent(intent); setIntent(intent); handleUsbIntent(intent); }

    @Override public void onBackPressed() {
        if (downloadOverlay != null && downloadOverlay.getVisibility() == View.VISIBLE) { downloadOverlay.setVisibility(View.GONE); return; }
        if (viewerOverlay != null && viewerOverlay.getVisibility() == View.VISIBLE) { closeViewer(); return; }
        if (libraryOverlay != null && libraryOverlay.getVisibility() == View.VISIBLE) { closeLibrary(); return; }
        super.onBackPressed();
    }
    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        controller.setForeground(true);
        controller.observe(this);
        if (libraryOverlay != null && libraryOverlay.getVisibility() == View.VISIBLE) {
            controller.setLiveFeed(true);
            if (libraryFilter.usesRating()) applyLibrarySnapshot(libraryEntries, !libraryLoading);
        }
    }

    @Override protected void onPause() {
        resumed = false;
        cancelRatingBatch();
        if (viewerVideo != null && viewerVideo.isPlaying()) {
            viewerVideo.pause();
            viewerPlay.setText("继续播放");
        }
        if (viewerVideoControls != null) viewerVideoControls.hide();
        controller.setLiveFeed(false);
        if (!isChangingConfigurations()) controller.setForeground(false);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        super.onPause();
    }

    @Override protected void onStop() {
        super.onStop();
    }

    @Override public Object onRetainNonConfigurationInstance() { controller.observe(null); return controller; }

    @Override protected void onDestroy() {
        cancelRatingBatch();
        ++libraryLoadToken;
        ++libraryMergeToken;
        stopViewerVideo();
        if (!isChangingConfigurations() && !controller.hasBackgroundWork()) controller.close();
        exports.shutdown();
        super.onDestroy();
    }

    private LinearLayout column() { LinearLayout layout = new LinearLayout(this); layout.setOrientation(LinearLayout.VERTICAL); return layout; }
    private LinearLayout row() { LinearLayout layout = new LinearLayout(this); layout.setOrientation(LinearLayout.HORIZONTAL); layout.setGravity(Gravity.CENTER_VERTICAL); return layout; }
    private ScrollView scroll(View child) { ScrollView scroll = new ScrollView(this); scroll.setFillViewport(true); scroll.setClipToPadding(false); scroll.addView(child); return scroll; }
    private TextView text(String value, int size, int color) {
        TextView view = new TextView(this); view.setText(value); view.setTextSize(size); view.setTextColor(color); view.setGravity(Gravity.CENTER_VERTICAL); return view;
    }
    private Button button(String value, boolean primary, View.OnClickListener listener) {
        Button button = new Button(this); button.setText(value); button.setTextSize(13); button.setAllCaps(false);
        button.setTextColor(buttonTextColors(primary)); button.setMinHeight(dp(48)); button.setMinimumHeight(dp(48));
        ColorStateList colors = new ColorStateList(
                new int[][]{new int[]{-android.R.attr.state_enabled}, new int[]{}},
                new int[]{color(primary ? R.attr.appPrimaryDisabled : R.attr.appControlDisabled),
                        color(primary ? R.attr.appAccent : R.attr.appControl)});
        button.setBackgroundTintList(colors); button.setOnClickListener(listener);
        return button;
    }
    private ColorStateList buttonTextColors(boolean primary) {
        return new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled}, new int[]{}},
                new int[]{color(R.attr.appDisabledText), color(primary ? R.attr.appOnAccent : R.attr.appText)});
    }
    private int color(int attr) { return AppTheme.color(this, attr); }
    private GradientDrawable rounded(int color, int radius) { GradientDrawable drawable = new GradientDrawable(); drawable.setColor(color); drawable.setCornerRadius(dp(radius)); return drawable; }
    private LinearLayout.LayoutParams spaced(int width, int height, int top) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(width, height); params.topMargin = dp(top); return params;
    }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
