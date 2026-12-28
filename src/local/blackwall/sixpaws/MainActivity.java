package local.blackwall.sixpaws;

import android.Manifest;
import android.app.Activity;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.MediaStore;
import android.util.Size;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.Surface;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

public final class MainActivity extends Activity {
    private static final int REQUEST_CODE_PERMISSIONS = 1001;
    private static final int MAX_USABLE_ZOOM = 8;

    private CameraManager cameraManager;
    private HandlerThread bgThread;
    private Handler bgHandler;

    private String cameraId;
    private boolean zoomRatioSupported = false;
    private boolean lensSwitchSupported = false;
    private float minZoomRatio = 1f;
    private float[] lensPresets = {1f, 1f, 1f};
    private String[] lensPresetLabels = {"1x", "1x", "1x"};
    private int currentLensPresetIndex = 1;
    private CameraCharacteristics characteristics;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private CaptureRequest.Builder previewBuilder;
    private ImageReader previewReader;
    private ImageReader stillReader;

    private Rect sensorArraySize;
    private int sensorOrientation;
    private int rotationDegrees;
    private float maxZoom = 1f;
    /** Digital-only zoom multiplier driven by pinch, layered on top of
     * whichever lens preset is active. Never crosses into optical switching
     * on its own; {@link #lensBaseRatio} is what the lens button changes. */
    private float currentZoom = 1f;
    private float lensBaseRatio = 1f;
    private boolean torchOn = false;
    private boolean torchStrengthSupported = false;
    private int torchLevel = 1;
    private int maxTorchLevel = 1;
    private boolean manualFocusSupported = false;
    private float minFocusDistance = 0f;
    private volatile float currentFocusDistance = 0f;
    private volatile int currentFilter = Filters.NORMAL;
    private volatile boolean captureInProgress = false;
    private Uri lastPhotoUri;
    private Uri lastInsertedUri;
    private Size previewSizeCache;
    private Size stillSizeCache;

    private final float[] filterIntensity = {0f, 0.5f, 0.5f};
    // The edge-frequency slider didn't produce a visible difference, so it's
    // pinned at its minimum rather than exposed as a dead control.
    private static final float EDGE_FREQUENCY = 0f;
    private int curveActiveChannel = CurveEditorView.MASTER;

    private PreviewView previewView;
    private TextView statusText;
    private View shutterButton;
    private ImageView thumbnailView;
    private View torchToggle;
    private SeekBar torchSlider;
    private TextView lensButton;
    private TextView zoomLabel;
    private EdgeSliderView focusEdgeSlider;
    private EdgeSliderView intensityEdgeSlider;
    private View curvePanel;
    private CurveEditorView curveEditorView;
    private final List<TextView> curveTabs = new ArrayList<>();

    private GestureDetector gestureDetector;
    private ScaleGestureDetector scaleGestureDetector;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
        }
        getWindow().setStatusBarColor(Color.argb(0, 0, 0, 0));
        getWindow().setNavigationBarColor(Color.rgb(12, 16, 21));

        cameraManager = (CameraManager) getSystemService(CAMERA_SERVICE);

        buildUi();
        wireGestures();

        if (!hasCameraPermission()) {
            requestNeededPermissions();
        }
    }

    // ---------------------------------------------------------------- UI --

    private View createCircle(int sizeDp, int fillColor, Integer strokeColor, int strokeWidthDp) {
        float density = getResources().getDisplayMetrics().density;
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.OVAL);
        drawable.setColor(fillColor);
        if (strokeColor != null) {
            drawable.setStroke((int) (strokeWidthDp * density), strokeColor);
        }
        View view = new View(this);
        view.setBackground(drawable);
        int size = (int) (sizeDp * density);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(size, size);
        view.setLayoutParams(lp);
        return view;
    }

    private GradientDrawable pillBackground(float density) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(999f);
        bg.setColor(Color.TRANSPARENT);
        bg.setStroke((int) (1.5f * density), Color.argb(160, 255, 255, 255));
        return bg;
    }

    private void buildUi() {
        float density = getResources().getDisplayMetrics().density;

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(8, 10, 13));
        // root.setPadding(...) below (from window insets) otherwise clips any
        // drawing that strays into that padding, e.g. if the curve panel's
        // computed height runs a few px past the available space above the
        // status/nav bar insets — exactly the kind of small, consistent
        // top-edge crop being seen on every pill.
        root.setClipToPadding(false);
        root.setClipChildren(false);

        previewView = new PreviewView(this);
        root.addView(previewView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        statusText = new TextView(this);
        statusText.setTextColor(Color.WHITE);
        statusText.setTextSize(15);
        statusText.setGravity(Gravity.CENTER);
        statusText.setBackgroundColor(Color.argb(160, 10, 12, 15));
        int statusPadH = (int) (16 * density), statusPadV = (int) (10 * density);
        statusText.setPadding(statusPadH, statusPadV, statusPadH, statusPadV);
        statusText.setVisibility(View.GONE);
        FrameLayout.LayoutParams statusLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        statusLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        statusLp.topMargin = (int) (24 * density);
        root.addView(statusText, statusLp);

        LinearLayout topRightRow = new LinearLayout(this);
        topRightRow.setOrientation(LinearLayout.HORIZONTAL);
        // Default baseline alignment shifts each child's background to align
        // text baselines, which crops the top of pill-shaped backgrounds.
        topRightRow.setBaselineAligned(false);
        topRightRow.setGravity(Gravity.CENTER_VERTICAL);
        FrameLayout.LayoutParams topRightLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        topRightLp.gravity = Gravity.TOP | Gravity.END;
        topRightLp.topMargin = (int) (24 * density);
        topRightLp.rightMargin = (int) (16 * density);
        root.addView(topRightRow, topRightLp);

        zoomLabel = new TextView(this);
        zoomLabel.setText(formatZoomLabel(1f));
        zoomLabel.setTextColor(Color.WHITE);
        zoomLabel.setShadowLayer(4f, 0f, 1f, Color.BLACK);
        zoomLabel.setTextSize(13);
        zoomLabel.setGravity(Gravity.CENTER);
        zoomLabel.setBackground(pillBackground(density));
        int zoomPad = (int) (10 * density);
        zoomLabel.setPadding(zoomPad, (int) (6 * density), zoomPad, (int) (6 * density));
        zoomLabel.setMinWidth((int) (44 * density));
        zoomLabel.setOnClickListener(v -> resetDigitalZoom());
        LinearLayout.LayoutParams zoomLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        zoomLp.rightMargin = (int) (8 * density);
        zoomLabel.setLayoutParams(zoomLp);
        topRightRow.addView(zoomLabel);

        lensButton = new TextView(this);
        lensButton.setTextColor(Color.WHITE);
        lensButton.setShadowLayer(4f, 0f, 1f, Color.BLACK);
        lensButton.setTextSize(13);
        lensButton.setGravity(Gravity.CENTER);
        lensButton.setBackground(pillBackground(density));
        int lensPad = (int) (10 * density);
        lensButton.setPadding(lensPad, (int) (6 * density), lensPad, (int) (6 * density));
        lensButton.setMinWidth((int) (44 * density));
        lensButton.setVisibility(View.GONE);
        lensButton.setOnClickListener(v -> switchLens());
        topRightRow.addView(lensButton);

        LinearLayout outerBottom = new LinearLayout(this);
        outerBottom.setOrientation(LinearLayout.VERTICAL);
        outerBottom.setClipChildren(false);
        outerBottom.setClipToPadding(false);
        FrameLayout.LayoutParams outerLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        outerLp.gravity = Gravity.BOTTOM;
        root.addView(outerBottom, outerLp);

        buildCurvePanel(outerBottom, density);

        LinearLayout bottomChrome = new LinearLayout(this);
        bottomChrome.setOrientation(LinearLayout.VERTICAL);
        outerBottom.addView(bottomChrome, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        int edgeSliderWidth = (int) (72 * density);
        int edgeSliderHeight = (int) (300 * density);

        focusEdgeSlider = new EdgeSliderView(this);
        focusEdgeSlider.setContentDescription(getString(R.string.focus_slider_description));
        focusEdgeSlider.setVisibility(View.GONE);
        focusEdgeSlider.setListener(progress -> applyFocus(progress));
        FrameLayout.LayoutParams focusEdgeLp = new FrameLayout.LayoutParams(edgeSliderWidth, edgeSliderHeight);
        focusEdgeLp.gravity = Gravity.START | Gravity.CENTER_VERTICAL;
        root.addView(focusEdgeSlider, focusEdgeLp);

        intensityEdgeSlider = new EdgeSliderView(this);
        intensityEdgeSlider.setContentDescription(getString(R.string.intensity_slider_description));
        intensityEdgeSlider.setVisibility(View.GONE);
        intensityEdgeSlider.setListener(progress -> {
            if (currentFilter != Filters.NORMAL) {
                filterIntensity[currentFilter] = progress / 100f;
            }
        });
        FrameLayout.LayoutParams intensityEdgeLp = new FrameLayout.LayoutParams(edgeSliderWidth, edgeSliderHeight);
        intensityEdgeLp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        root.addView(intensityEdgeSlider, intensityEdgeLp);

        FrameLayout controlsRow = new FrameLayout(this);
        int controlsPad = (int) (18 * density);
        controlsRow.setPadding(controlsPad, controlsPad, controlsPad, controlsPad);

        thumbnailView = new ImageView(this);
        thumbnailView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        GradientDrawable thumbBg = new GradientDrawable();
        thumbBg.setColor(Color.rgb(20, 27, 34));
        thumbBg.setCornerRadius(10 * density);
        thumbBg.setStroke((int) (1 * density), Color.rgb(90, 100, 110));
        thumbnailView.setBackground(thumbBg);
        thumbnailView.setContentDescription(getString(R.string.thumbnail_description));
        int thumbSize = (int) (52 * density);
        FrameLayout.LayoutParams thumbLp = new FrameLayout.LayoutParams(thumbSize, thumbSize);
        thumbLp.gravity = Gravity.START | Gravity.CENTER_VERTICAL;
        thumbnailView.setLayoutParams(thumbLp);
        thumbnailView.setOnClickListener(v -> openLastPhoto());
        controlsRow.addView(thumbnailView);

        shutterButton = createCircle(76, Color.WHITE, Color.rgb(220, 38, 38), 4);
        shutterButton.setContentDescription(getString(R.string.shutter_description));
        FrameLayout.LayoutParams shutterLp = (FrameLayout.LayoutParams) shutterButton.getLayoutParams();
        shutterLp.gravity = Gravity.CENTER;
        shutterButton.setOnClickListener(v -> capturePhoto());
        controlsRow.addView(shutterButton);

        LinearLayout torchColumn = new LinearLayout(this);
        torchColumn.setOrientation(LinearLayout.VERTICAL);
        torchColumn.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams torchColumnLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        torchColumnLp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        torchColumn.setLayoutParams(torchColumnLp);

        torchSlider = new SeekBar(this);
        torchSlider.setVisibility(View.GONE);
        torchSlider.setProgressTintList(android.content.res.ColorStateList.valueOf(Color.rgb(220, 38, 38)));
        torchSlider.setThumbTintList(android.content.res.ColorStateList.valueOf(Color.rgb(220, 38, 38)));
        LinearLayout.LayoutParams sliderLp = new LinearLayout.LayoutParams(
                (int) (120 * density), LinearLayout.LayoutParams.WRAP_CONTENT);
        torchSlider.setLayoutParams(sliderLp);
        torchSlider.setOnSeekBarChangeListener(new SimpleSeekBarListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    torchLevel = Math.max(1, progress);
                    if (torchOn) {
                        applyTorch();
                    }
                }
            }
        });
        torchColumn.addView(torchSlider);

        torchToggle = createCircle(48, Color.rgb(20, 27, 34), Color.rgb(90, 100, 110), 1);
        torchToggle.setContentDescription(getString(R.string.torch_description));
        LinearLayout.LayoutParams toggleLp = new LinearLayout.LayoutParams(
                (int) (48 * density), (int) (48 * density));
        toggleLp.topMargin = (int) (8 * density);
        torchToggle.setLayoutParams(toggleLp);
        torchToggle.setOnClickListener(v -> {
            torchOn = !torchOn;
            applyTorch();
        });
        torchColumn.addView(torchToggle);

        controlsRow.addView(torchColumn);
        bottomChrome.addView(controlsRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        root.setOnApplyWindowInsetsListener((view, insets) -> {
            view.setPadding(
                    insets.getSystemWindowInsetLeft(),
                    insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(),
                    insets.getSystemWindowInsetBottom());
            return insets;
        });

        setContentView(root);
        root.requestApplyInsets();
    }

    private void buildCurvePanel(LinearLayout parent, float density) {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER_HORIZONTAL);
        panel.setClipChildren(false);
        panel.setClipToPadding(false);
        int panelPad = (int) (12 * density);
        panel.setPadding(panelPad, panelPad, panelPad, panelPad);
        panel.setVisibility(View.GONE);
        curvePanel = panel;

        LinearLayout tabsRow = new LinearLayout(this);
        tabsRow.setOrientation(LinearLayout.HORIZONTAL);
        // Same baseline-alignment fix as topRightRow: without this, each
        // pill's rounded background gets its top edge clipped by a few px.
        tabsRow.setBaselineAligned(false);
        tabsRow.setClipChildren(false);
        tabsRow.setClipToPadding(false);
        tabsRow.setPadding(0, (int) (6 * density), 0, 0);
        tabsRow.setGravity(Gravity.CENTER);
        String[] tabNames = {"RGB", "R", "G", "B"};
        int[] channels = {CurveEditorView.MASTER, CurveEditorView.RED, CurveEditorView.GREEN, CurveEditorView.BLUE};
        for (int i = 0; i < tabNames.length; i++) {
            final int channel = channels[i];
            TextView tab = new TextView(this);
            tab.setText(tabNames[i]);
            tab.setTextColor(Color.WHITE);
            tab.setShadowLayer(4f, 0f, 1f, Color.BLACK);
            tab.setTextSize(13);
            tab.setGravity(Gravity.CENTER);
            tab.setMinHeight((int) (40 * density));
            tab.setBackground(pillBackground(density));
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            tlp.setMargins((int) (4 * density), 0, (int) (4 * density), (int) (8 * density));
            int tabPad = (int) (14 * density);
            tab.setPadding(tabPad, (int) (6 * density), tabPad, (int) (6 * density));
            tab.setLayoutParams(tlp);
            tab.setOnClickListener(v -> {
                curveActiveChannel = channel;
                curveEditorView.setChannel(channel);
                updateCurveTabHighlight();
            });
            tabsRow.addView(tab);
            curveTabs.add(tab);
        }
        TextView resetTab = new TextView(this);
        resetTab.setText(getString(R.string.curve_reset_label));
        resetTab.setTextColor(Color.WHITE);
        resetTab.setShadowLayer(4f, 0f, 1f, Color.BLACK);
        resetTab.setTextSize(13);
        resetTab.setGravity(Gravity.CENTER);
        resetTab.setMinHeight((int) (40 * density));
        resetTab.setBackground(pillBackground(density));
        int resetPad = (int) (14 * density);
        resetTab.setPadding(resetPad, (int) (6 * density), resetPad, (int) (6 * density));
        LinearLayout.LayoutParams resetLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        resetLp.setMargins((int) (4 * density), 0, (int) (4 * density), (int) (8 * density));
        resetTab.setLayoutParams(resetLp);
        resetTab.setOnClickListener(v -> curveEditorView.resetChannel(curveActiveChannel));
        tabsRow.addView(resetTab);

        android.widget.HorizontalScrollView tabsScroll = new android.widget.HorizontalScrollView(this);
        tabsScroll.setHorizontalScrollBarEnabled(false);
        tabsScroll.setClipChildren(false);
        tabsScroll.setClipToPadding(false);
        // fillViewport only sets a *minimum* width equal to the viewport, so
        // the row still centers when it fits, but can still grow wider than
        // the screen (and scroll) if it doesn't.
        tabsScroll.setFillViewport(true);
        tabsScroll.addView(tabsRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        panel.addView(tabsScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        curveEditorView = new CurveEditorView(this);
        // Size the editor from the *actual* available screen height instead
        // of a fixed 260dp: on a short screen (or with large system font
        // scaling pushing up the rest of the chrome), a fixed size can push
        // the tabs row above the panel up past the top of the visible area,
        // which looks exactly like the tabs being "cut off" at the top.
        float screenHeightDp = getResources().getDisplayMetrics().heightPixels / density;
        float reservedDp = 50 /* tabs row */ + 24 /* panel padding */ + 140 /* shutter row + status/nav bars */;
        int editorSize = (int) (Math.max(180f, Math.min(260f, screenHeightDp - reservedDp)) * density);
        LinearLayout.LayoutParams editorLp = new LinearLayout.LayoutParams(editorSize, editorSize);
        curveEditorView.setLayoutParams(editorLp);
        curveEditorView.setBackgroundColor(Color.rgb(16, 20, 25));
        panel.addView(curveEditorView);

        parent.addView(panel, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        updateCurveTabHighlight();
    }

    private void updateCurveTabHighlight() {
        int[] channels = {CurveEditorView.MASTER, CurveEditorView.RED, CurveEditorView.GREEN, CurveEditorView.BLUE};
        float density = getResources().getDisplayMetrics().density;
        for (int i = 0; i < curveTabs.size(); i++) {
            TextView tab = curveTabs.get(i);
            GradientDrawable bg = (GradientDrawable) tab.getBackground();
            if (channels[i] == curveActiveChannel) {
                bg.setColor(CurveEditorView.channelColor(channels[i]));
                bg.setStroke(0, Color.TRANSPARENT);
                tab.setTextColor(Color.rgb(8, 10, 13));
            } else {
                bg.setColor(Color.TRANSPARENT);
                bg.setStroke((int) (1.5f * density), Color.argb(160, 255, 255, 255));
                tab.setTextColor(Color.WHITE);
            }
        }
    }

    private void showCurvePanel() {
        curvePanel.setVisibility(View.VISIBLE);
    }

    private void hideCurvePanel() {
        curvePanel.setVisibility(View.GONE);
    }

    private abstract static class SimpleSeekBarListener implements SeekBar.OnSeekBarChangeListener {
        @Override
        public void onStartTrackingTouch(SeekBar seekBar) {
        }

        @Override
        public void onStopTrackingTouch(SeekBar seekBar) {
        }
    }

    private void wireGestures() {
        gestureDetector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onFling(MotionEvent e1, MotionEvent e2, float velocityX, float velocityY) {
                if (currentFilter == Filters.CURVES
                        && Math.abs(velocityY) > Math.abs(velocityX)
                        && Math.abs(velocityY) > 700) {
                    if (velocityY < 0) {
                        showCurvePanel();
                    } else {
                        hideCurvePanel();
                    }
                    return true;
                }
                if (Math.abs(velocityX) > Math.abs(velocityY) * 1.5f && Math.abs(velocityX) > 600) {
                    int direction = velocityX < 0 ? 1 : -1;
                    selectFilter(((currentFilter + direction) % Filters.NAMES.length
                            + Filters.NAMES.length) % Filters.NAMES.length);
                    return true;
                }
                return false;
            }
        });
        scaleGestureDetector = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                applyZoom(currentZoom * detector.getScaleFactor());
                return true;
            }
        });
        previewView.setOnTouchListener((v, event) -> {
            scaleGestureDetector.onTouchEvent(event);
            if (!scaleGestureDetector.isInProgress()) {
                gestureDetector.onTouchEvent(event);
            }
            return true;
        });
    }

    private void selectFilter(int index) {
        currentFilter = index;

        boolean showIntensity = index != Filters.NORMAL;
        intensityEdgeSlider.setVisibility(showIntensity ? View.VISIBLE : View.GONE);
        if (showIntensity) {
            intensityEdgeSlider.setProgress(Math.round(filterIntensity[index] * 100));
        }

        if (index != Filters.CURVES) {
            hideCurvePanel();
        }
    }

    private void setStatus(String message) {
        if (message == null) {
            statusText.setVisibility(View.GONE);
        } else {
            statusText.setText(message);
            statusText.setVisibility(View.VISIBLE);
        }
    }

    // ----------------------------------------------------------- Lifecycle --

    @Override
    protected void onResume() {
        super.onResume();
        startBackgroundThread();
        if (hasCameraPermission()) {
            tryOpenCamera();
            if (lastPhotoUri == null) {
                loadLastPhotoThumbnail();
            }
        }
    }

    @Override
    protected void onPause() {
        closeCamera();
        stopBackgroundThread();
        // A photo that hadn't arrived yet never will, so let the shutter work again.
        finishCapture();
        super.onPause();
    }

    private void startBackgroundThread() {
        bgThread = new HandlerThread("SixPawsCamera");
        bgThread.start();
        bgHandler = new Handler(bgThread.getLooper());
    }

    private void stopBackgroundThread() {
        if (bgThread == null) {
            return;
        }
        bgThread.quitSafely();
        try {
            bgThread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        bgThread = null;
        bgHandler = null;
    }

    // -------------------------------------------------------- Permissions --

    private boolean hasCameraPermission() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestNeededPermissions() {
        requestPermissions(new String[]{Manifest.permission.CAMERA}, REQUEST_CODE_PERMISSIONS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_CODE_PERMISSIONS) {
            if (hasCameraPermission()) {
                setStatus(null);
                tryOpenCamera();
            } else {
                setStatus(getString(R.string.permission_denied));
            }
        }
    }

    // ------------------------------------------------------------- Camera --

    /** Modern multi-lens phones expose the ultra-wide/main/tele lenses as one
     * logical camera id, not separate ids in getCameraIdList() — the HAL
     * switches the physical sensor internally based on CONTROL_ZOOM_RATIO.
     * So "switching lenses" here means jumping zoom ratio to a preset, not
     * opening a different camera id. */
    private void switchLens() {
        if (!lensSwitchSupported) {
            return;
        }
        currentLensPresetIndex = (currentLensPresetIndex + 1) % lensPresets.length;
        lensBaseRatio = lensPresets[currentLensPresetIndex];
        currentZoom = 1f;
        lensButton.setText(lensPresetLabels[currentLensPresetIndex]);
        zoomLabel.setText(formatZoomLabel(currentZoom));
        pushZoomToCamera();
    }

    /** Resets only the pinch-driven digital multiplier, leaving the lens
     * preset (ultra-wide/main/tele) alone. */
    private void resetDigitalZoom() {
        currentZoom = 1f;
        zoomLabel.setText(formatZoomLabel(currentZoom));
        pushZoomToCamera();
    }

    private float effectiveZoomRatio() {
        return Math.max(minZoomRatio, Math.min(lensBaseRatio * currentZoom, maxZoom));
    }

    private String findBackCameraId() throws CameraAccessException {
        for (String id : cameraManager.getCameraIdList()) {
            CameraCharacteristics c = cameraManager.getCameraCharacteristics(id);
            Integer facing = c.get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                return id;
            }
        }
        return null;
    }

    private void tryOpenCamera() {
        if (cameraDevice != null || cameraManager == null) {
            return;
        }
        try {
            cameraId = findBackCameraId();
            if (cameraId == null) {
                setStatus("No back camera available.");
                return;
            }
            characteristics = cameraManager.getCameraCharacteristics(cameraId);
            prepareCharacteristics();
            previewReader = ImageReader.newInstance(
                    previewSizeCache.getWidth(), previewSizeCache.getHeight(),
                    android.graphics.ImageFormat.YUV_420_888, 2);
            previewReader.setOnImageAvailableListener(this::onPreviewFrame, bgHandler);
            stillReader = ImageReader.newInstance(
                    stillSizeCache.getWidth(), stillSizeCache.getHeight(),
                    android.graphics.ImageFormat.YUV_420_888, 2);
            stillReader.setOnImageAvailableListener(this::onStillFrame, bgHandler);

            if (!hasCameraPermission()) {
                setStatus(getString(R.string.permission_denied));
                return;
            }
            cameraManager.openCamera(cameraId, cameraStateCallback, bgHandler);
        } catch (CameraAccessException | SecurityException e) {
            setStatus("Couldn't open the camera.");
        }
    }

    private void prepareCharacteristics() {
        sensorArraySize = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        Integer orientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
        sensorOrientation = orientation != null ? orientation : 90;
        rotationDegrees = computeRotationDegrees();

        android.util.Range<Float> zoomRange = Build.VERSION.SDK_INT >= 30
                ? characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) : null;
        zoomRatioSupported = zoomRange != null;
        lensSwitchSupported = false;
        if (zoomRatioSupported) {
            minZoomRatio = zoomRange.getLower();
            maxZoom = zoomRange.getUpper();
            // Below ~0.95x the HAL is switching to a genuinely wider physical
            // lens rather than just digitally un-cropping, so that's the
            // signal a distinct ultra-wide lens actually exists to offer.
            lensSwitchSupported = minZoomRatio < 0.95f;
            if (lensSwitchSupported) {
                float tele = maxZoom >= 1.8f ? Math.min(maxZoom, 3f) : Math.max(maxZoom, 1f);
                lensPresets = new float[]{minZoomRatio, 1f, tele};
                lensPresetLabels = new String[]{
                        formatZoomLabel(minZoomRatio), formatZoomLabel(1f), formatZoomLabel(tele)};
            }
        } else {
            minZoomRatio = 1f;
            Float rawMaxZoom = characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            maxZoom = Math.min(MAX_USABLE_ZOOM, rawMaxZoom != null ? rawMaxZoom : 1f);
        }
        currentZoom = Math.max(1f, Math.min(currentZoom, MAX_USABLE_ZOOM));

        Float rawMinFocus = characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        manualFocusSupported = rawMinFocus != null && rawMinFocus > 0f;
        minFocusDistance = manualFocusSupported ? rawMinFocus : 0f;
        currentFocusDistance = manualFocusSupported
                ? Math.max(0f, Math.min(currentFocusDistance, minFocusDistance)) : 0f;

        torchStrengthSupported = false;
        maxTorchLevel = 1;
        if (Build.VERSION.SDK_INT >= 33) {
            Boolean flashAvailable = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
            Integer maxLevel = characteristics.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL);
            if (Boolean.TRUE.equals(flashAvailable) && maxLevel != null && maxLevel > 1) {
                torchStrengthSupported = true;
                maxTorchLevel = maxLevel;
                Integer defaultLevel = characteristics.get(CameraCharacteristics.FLASH_TORCH_STRENGTH_DEFAULT_LEVEL);
                torchLevel = defaultLevel != null ? defaultLevel : 1;
            }
        }

        StreamConfigurationMap map = characteristics.get(
                CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] yuvSizes = map != null ? map.getOutputSizes(android.graphics.ImageFormat.YUV_420_888) : null;
        if (yuvSizes == null || yuvSizes.length == 0) {
            stillSizeCache = new Size(1920, 1080);
            previewSizeCache = new Size(960, 720);
            return;
        }
        Size largest = yuvSizes[0];
        for (Size s : yuvSizes) {
            if ((long) s.getWidth() * s.getHeight() > (long) largest.getWidth() * largest.getHeight()) {
                largest = s;
            }
        }
        // Cap the still-capture size well below the sensor's native resolution:
        // the per-pixel YUV->RGB conversion and filter run in plain Java, and a
        // full 50MP+ sensor frame takes seconds to walk. ~2048px long edge keeps
        // a capture feeling instant while staying plenty sharp for a print photo.
        stillSizeCache = chooseSizeUnderLongEdge(yuvSizes, largest, 2048);
        previewSizeCache = chooseSizeUnderLongEdge(yuvSizes, largest, 960);
    }

    private static Size chooseSizeUnderLongEdge(Size[] sizes, Size referenceAspect, int maxLongEdge) {
        float targetRatio = referenceAspect.getWidth() / (float) referenceAspect.getHeight();
        Size best = null;
        for (Size s : sizes) {
            boolean sameAspect = Math.abs((s.getWidth() / (float) s.getHeight()) - targetRatio) < 0.05f;
            if (!sameAspect || Math.max(s.getWidth(), s.getHeight()) > maxLongEdge) {
                continue;
            }
            if (best == null || (long) s.getWidth() * s.getHeight() > (long) best.getWidth() * best.getHeight()) {
                best = s;
            }
        }
        if (best == null) {
            for (Size s : sizes) {
                boolean sameAspect = Math.abs((s.getWidth() / (float) s.getHeight()) - targetRatio) < 0.05f;
                if (sameAspect && (best == null
                        || (long) s.getWidth() * s.getHeight() < (long) best.getWidth() * best.getHeight())) {
                    best = s;
                }
            }
        }
        return best != null ? best : sizes[0];
    }

    private static String formatZoomLabel(float v) {
        float rounded = Math.round(v * 10f) / 10f;
        if (rounded == Math.round(rounded)) {
            return Math.round(rounded) + "x";
        }
        return rounded + "x";
    }

    private int computeRotationDegrees() {
        int displayRotation = getWindowManager().getDefaultDisplay().getRotation();
        int displayDegrees;
        switch (displayRotation) {
            case Surface.ROTATION_90:
                displayDegrees = 90;
                break;
            case Surface.ROTATION_180:
                displayDegrees = 180;
                break;
            case Surface.ROTATION_270:
                displayDegrees = 270;
                break;
            default:
                displayDegrees = 0;
        }
        return (sensorOrientation - displayDegrees + 360) % 360;
    }

    private final CameraDevice.StateCallback cameraStateCallback = new CameraDevice.StateCallback() {
        @Override
        public void onOpened(CameraDevice device) {
            cameraDevice = device;
            createSession();
        }

        @Override
        public void onDisconnected(CameraDevice device) {
            device.close();
            cameraDevice = null;
        }

        @Override
        public void onError(CameraDevice device, int error) {
            device.close();
            cameraDevice = null;
            runOnUiThread(() -> setStatus("Camera error (" + error + ")."));
        }
    };

    private void createSession() {
        try {
            List<Surface> surfaces = new ArrayList<>();
            surfaces.add(previewReader.getSurface());
            surfaces.add(stillReader.getSurface());
            cameraDevice.createCaptureSession(surfaces, new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession session) {
                    captureSession = session;
                    startRepeatingPreview();
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession session) {
                    runOnUiThread(() -> setStatus("Camera configuration failed."));
                }
            }, bgHandler);
        } catch (CameraAccessException e) {
            setStatus("Couldn't start the camera session.");
        }
    }

    private void startRepeatingPreview() {
        try {
            previewBuilder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            previewBuilder.addTarget(previewReader.getSurface());
            if (manualFocusSupported) {
                previewBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
                previewBuilder.set(CaptureRequest.LENS_FOCUS_DISTANCE, currentFocusDistance);
            } else {
                previewBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            }
            if (zoomRatioSupported) {
                previewBuilder.set(CaptureRequest.CONTROL_ZOOM_RATIO, effectiveZoomRatio());
            } else {
                previewBuilder.set(CaptureRequest.SCALER_CROP_REGION, computeCropRect(currentZoom));
            }
            previewBuilder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF);
            captureSession.setRepeatingRequest(previewBuilder.build(), null, bgHandler);
            runOnUiThread(() -> {
                torchSlider.setMax(Math.max(1, maxTorchLevel - 1));
                torchSlider.setProgress(Math.max(0, torchLevel - 1));
                torchSlider.setVisibility(torchStrengthSupported ? View.INVISIBLE : View.GONE);

                focusEdgeSlider.setVisibility(manualFocusSupported ? View.VISIBLE : View.GONE);
                if (manualFocusSupported) {
                    int progress = minFocusDistance > 0
                            ? Math.round(currentFocusDistance / minFocusDistance * 100) : 0;
                    focusEdgeSlider.setProgress(progress);
                }

                lensButton.setVisibility(lensSwitchSupported ? View.VISIBLE : View.GONE);
                if (lensSwitchSupported) {
                    lensButton.setText(lensPresetLabels[currentLensPresetIndex]);
                }
                zoomLabel.setText(formatZoomLabel(currentZoom));
            });
        } catch (CameraAccessException e) {
            setStatus("Couldn't start the live preview.");
        }
    }

    private void closeCamera() {
        if (captureSession != null) {
            captureSession.close();
            captureSession = null;
        }
        if (cameraDevice != null) {
            cameraDevice.close();
            cameraDevice = null;
        }
        if (previewReader != null) {
            previewReader.close();
            previewReader = null;
        }
        if (stillReader != null) {
            stillReader.close();
            stillReader = null;
        }
    }

    private Rect computeCropRect(float zoom) {
        int cropW = (int) (sensorArraySize.width() / zoom);
        int cropH = (int) (sensorArraySize.height() / zoom);
        int left = sensorArraySize.left + (sensorArraySize.width() - cropW) / 2;
        int top = sensorArraySize.top + (sensorArraySize.height() - cropH) / 2;
        return new Rect(left, top, left + cropW, top + cropH);
    }

    /** Pinch gesture handler: pure digital zoom-in only, layered on top of
     * whichever lens preset is active. Never adjusts lensBaseRatio, so it can
     * never trigger an optical lens switch on its own. */
    private void applyZoom(float newDigitalZoom) {
        currentZoom = Math.max(1f, Math.min(newDigitalZoom, MAX_USABLE_ZOOM));
        zoomLabel.setText(formatZoomLabel(currentZoom));
        pushZoomToCamera();
    }

    private void pushZoomToCamera() {
        if (previewBuilder == null || captureSession == null) {
            return;
        }
        try {
            if (zoomRatioSupported) {
                previewBuilder.set(CaptureRequest.CONTROL_ZOOM_RATIO, effectiveZoomRatio());
            } else {
                previewBuilder.set(CaptureRequest.SCALER_CROP_REGION, computeCropRect(currentZoom));
            }
            captureSession.setRepeatingRequest(previewBuilder.build(), null, bgHandler);
        } catch (CameraAccessException e) {
            setStatus("Couldn't change zoom.");
        }
    }

    private void applyFocus(int progress) {
        if (!manualFocusSupported) {
            return;
        }
        currentFocusDistance = (progress / 100f) * minFocusDistance;
        if (previewBuilder == null || captureSession == null) {
            return;
        }
        try {
            previewBuilder.set(CaptureRequest.LENS_FOCUS_DISTANCE, currentFocusDistance);
            captureSession.setRepeatingRequest(previewBuilder.build(), null, bgHandler);
        } catch (CameraAccessException e) {
            setStatus("Couldn't change focus.");
        }
    }

    private void applyTorch() {
        if (previewBuilder == null || captureSession == null) {
            runOnUiThread(this::updateTorchUi);
            return;
        }
        try {
            previewBuilder.set(CaptureRequest.FLASH_MODE,
                    torchOn ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
            if (Build.VERSION.SDK_INT >= 33 && torchStrengthSupported) {
                previewBuilder.set(CaptureRequest.FLASH_STRENGTH_LEVEL, torchOn ? torchLevel : 1);
            }
            captureSession.setRepeatingRequest(previewBuilder.build(), null, bgHandler);
        } catch (CameraAccessException e) {
            setStatus("Flashlight unavailable.");
        }
        runOnUiThread(this::updateTorchUi);
    }

    private void updateTorchUi() {
        GradientDrawable bg = (GradientDrawable) torchToggle.getBackground();
        bg.setColor(torchOn ? Color.rgb(240, 138, 75) : Color.rgb(20, 27, 34));
        if (torchStrengthSupported) {
            // Always INVISIBLE rather than GONE so the toggle button below it
            // never shifts position when the slider appears or disappears.
            torchSlider.setVisibility(torchOn ? View.VISIBLE : View.INVISIBLE);
        }
    }

    // ------------------------------------------------------------- Frames --

    private void onPreviewFrame(ImageReader reader) {
        Image image = reader.acquireLatestImage();
        if (image == null) {
            return;
        }
        try {
            int[] filtered = runFilter(image);
            Bitmap bitmap = Bitmap.createBitmap(filtered, image.getWidth(), image.getHeight(), Bitmap.Config.ARGB_8888);
            Bitmap rotated = rotateBitmap(bitmap, rotationDegrees);
            runOnUiThread(() -> {
                if (previewView != null) {
                    previewView.setFrame(rotated);
                }
            });
        } finally {
            image.close();
        }
    }

    private void onStillFrame(ImageReader reader) {
        Image image = reader.acquireLatestImage();
        if (image == null) {
            runOnUiThread(this::finishCapture);
            return;
        }
        Bitmap finalBitmap;
        try {
            int[] filtered = runFilter(image);
            Bitmap bitmap = Bitmap.createBitmap(filtered, image.getWidth(), image.getHeight(), Bitmap.Config.ARGB_8888);
            finalBitmap = rotateBitmap(bitmap, rotationDegrees);
        } finally {
            image.close();
        }
        savePhoto(finalBitmap);
    }

    private int[] runFilter(Image image) {
        int filterId = currentFilter;
        int[] pixels = yuvToArgb(image);
        int[] identityLut = IDENTITY_LUT;
        int[] masterLut = identityLut, rLut = identityLut, gLut = identityLut, bLut = identityLut;
        if (filterId == Filters.CURVES && curveEditorView != null) {
            masterLut = curveEditorView.getLut(CurveEditorView.MASTER);
            rLut = curveEditorView.getLut(CurveEditorView.RED);
            gLut = curveEditorView.getLut(CurveEditorView.GREEN);
            bLut = curveEditorView.getLut(CurveEditorView.BLUE);
        }
        return Filters.apply(filterId, pixels, image.getWidth(), image.getHeight(),
                filterIntensity[filterId], EDGE_FREQUENCY, masterLut, rLut, gLut, bLut);
    }

    private static final int[] IDENTITY_LUT = buildIdentityLut();

    private static int[] buildIdentityLut() {
        int[] lut = new int[256];
        for (int i = 0; i < 256; i++) {
            lut[i] = i;
        }
        return lut;
    }

    private static Bitmap rotateBitmap(Bitmap src, int degrees) {
        if (degrees == 0) {
            return src;
        }
        Matrix matrix = new Matrix();
        matrix.postRotate(degrees);
        return Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), matrix, true);
    }

    private static int[] yuvToArgb(Image image) {
        int width = image.getWidth();
        int height = image.getHeight();
        Image.Plane[] planes = image.getPlanes();
        ByteBuffer yBuffer = planes[0].getBuffer();
        ByteBuffer uBuffer = planes[1].getBuffer();
        ByteBuffer vBuffer = planes[2].getBuffer();
        int yRowStride = planes[0].getRowStride();
        int yPixelStride = planes[0].getPixelStride();
        int uvRowStride = planes[1].getRowStride();
        int uvPixelStride = planes[1].getPixelStride();

        int[] out = new int[width * height];
        for (int row = 0; row < height; row++) {
            int yRowStart = row * yRowStride;
            int uvRowStart = (row / 2) * uvRowStride;
            for (int col = 0; col < width; col++) {
                int yIndex = yRowStart + col * yPixelStride;
                int uvIndex = uvRowStart + (col / 2) * uvPixelStride;
                int yVal = yBuffer.get(yIndex) & 0xFF;
                int uVal = (uBuffer.get(uvIndex) & 0xFF) - 128;
                int vVal = (vBuffer.get(uvIndex) & 0xFF) - 128;
                int r = clamp255((int) (yVal + 1.370705f * vVal));
                int g = clamp255((int) (yVal - 0.337633f * uVal - 0.698001f * vVal));
                int b = clamp255((int) (yVal + 1.732446f * uVal));
                out[row * width + col] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        }
        return out;
    }

    private static int clamp255(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    // ------------------------------------------------------------ Capture --

    private void capturePhoto() {
        if (captureInProgress || cameraDevice == null || captureSession == null) {
            return;
        }
        captureInProgress = true;
        shutterButton.setEnabled(false);
        try {
            CaptureRequest.Builder stillBuilder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            stillBuilder.addTarget(stillReader.getSurface());
            if (manualFocusSupported) {
                stillBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
                stillBuilder.set(CaptureRequest.LENS_FOCUS_DISTANCE, currentFocusDistance);
            } else {
                stillBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            }
            if (zoomRatioSupported) {
                stillBuilder.set(CaptureRequest.CONTROL_ZOOM_RATIO, effectiveZoomRatio());
            } else {
                stillBuilder.set(CaptureRequest.SCALER_CROP_REGION, computeCropRect(currentZoom));
            }
            stillBuilder.set(CaptureRequest.FLASH_MODE,
                    torchOn ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
            if (Build.VERSION.SDK_INT >= 33 && torchStrengthSupported && torchOn) {
                stillBuilder.set(CaptureRequest.FLASH_STRENGTH_LEVEL, torchLevel);
            }
            captureSession.capture(stillBuilder.build(), new CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureFailed(CameraCaptureSession session, CaptureRequest request,
                                            CaptureFailure failure) {
                    runOnUiThread(() -> {
                        finishCapture();
                        setStatus("Couldn't capture a photo.");
                    });
                }
            }, bgHandler);
        } catch (CameraAccessException e) {
            runOnUiThread(() -> {
                finishCapture();
                setStatus("Couldn't capture a photo.");
            });
        }
    }

    private void finishCapture() {
        captureInProgress = false;
        shutterButton.setEnabled(true);
    }

    private void savePhoto(Bitmap bitmap) {
        String name = "sixpaws_" + System.currentTimeMillis();
        boolean saved = saveViaMediaStore(bitmap, name);
        final boolean finalSaved = saved;
        final Uri finalUri = lastInsertedUri;
        runOnUiThread(() -> {
            finishCapture();
            if (finalSaved) {
                lastPhotoUri = finalUri;
                thumbnailView.setImageBitmap(
                        Bitmap.createScaledBitmap(bitmap, thumbnailView.getWidth() > 0 ? thumbnailView.getWidth() : 128,
                                thumbnailView.getHeight() > 0 ? thumbnailView.getHeight() : 128, true));
                flashThumbnailBorder();
            } else {
                setStatus(getString(R.string.save_failed));
            }
        });
    }

    private void flashThumbnailBorder() {
        float density = getResources().getDisplayMetrics().density;
        GradientDrawable bg = (GradientDrawable) thumbnailView.getBackground();
        bg.setStroke((int) (3 * density), Color.rgb(220, 38, 38));
        thumbnailView.postDelayed(() -> bg.setStroke((int) (1 * density), Color.rgb(90, 100, 110)), 350);
    }

    private boolean saveViaMediaStore(Bitmap bitmap, String name) {
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, name + ".jpg");
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/sixpaws");
        values.put(MediaStore.Images.Media.IS_PENDING, 1);
        Uri uri = null;
        try {
            uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                return false;
            }
            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                if (out == null || !bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)) {
                    // The catch below removes the unfinished entry.
                    throw new IOException("Couldn't write the photo");
                }
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Images.Media.IS_PENDING, 0);
            getContentResolver().update(uri, done, null, null);
            lastInsertedUri = uri;
            return true;
        } catch (IOException | SecurityException e) {
            if (uri != null) {
                getContentResolver().delete(uri, null, null);
            }
            return false;
        }
    }

    private void openLastPhoto() {
        if (lastPhotoUri == null) {
            return;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(lastPhotoUri, "image/jpeg");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(intent);
        } catch (android.content.ActivityNotFoundException | SecurityException e) {
            // No viewer available on this device; the album still has the photo.
        }
    }

    /** Looks up the most recent SixPaws photo directly from MediaStore so the
     * thumbnail and tap-to-open still work after the app restarts, instead of
     * depending on an in-memory Uri from the current session only. */
    private void loadLastPhotoThumbnail() {
        bgHandler.post(() -> {
            Uri uri = null;
            Bitmap thumb = null;
            String[] projection = {MediaStore.Images.Media._ID, MediaStore.Images.Media.RELATIVE_PATH};
            String selection = MediaStore.Images.Media.RELATIVE_PATH + " LIKE ?";
            String[] selectionArgs = {Environment.DIRECTORY_PICTURES + "/sixpaws%"};
            String sortOrder = MediaStore.Images.Media.DATE_ADDED + " DESC";
            try (Cursor cursor = getContentResolver().query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, projection, selection, selectionArgs, sortOrder)) {
                if (cursor != null && cursor.moveToFirst()) {
                    long id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID));
                    uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
                    try (InputStream in = getContentResolver().openInputStream(uri)) {
                        if (in != null) {
                            thumb = BitmapFactory.decodeStream(in);
                        }
                    }
                }
            } catch (IOException | SecurityException ignored) {
                // Leave uri/thumb null; the thumbnail simply stays empty.
            }
            Uri finalUri = uri;
            Bitmap finalThumb = thumb;
            if (finalUri != null && finalThumb != null) {
                runOnUiThread(() -> {
                    lastPhotoUri = finalUri;
                    thumbnailView.setImageBitmap(Bitmap.createScaledBitmap(finalThumb,
                            thumbnailView.getWidth() > 0 ? thumbnailView.getWidth() : 128,
                            thumbnailView.getHeight() > 0 ? thumbnailView.getHeight() : 128, true));
                });
            }
        });
    }
}
