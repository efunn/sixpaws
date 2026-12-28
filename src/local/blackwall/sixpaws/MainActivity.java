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
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.OutputConfiguration;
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
import android.util.Log;
import android.util.Size;
import android.util.SizeF;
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
import java.util.Collections;
import java.util.List;

public final class MainActivity extends Activity {
    private static final int REQUEST_CODE_PERMISSIONS = 1001;
    private static final String TAG = "SixPaws";
    private static final int MAX_USABLE_ZOOM = 8;
    private static final int LENS_BUTTON_DP = 40;
    private static final int LENS_TOP_DP = 4;
    private static final int LENS_LEFT_DP = 4;
    private static final int ZOOM_LABEL_DP = 36;
    /** How much of the focus slider goes to far distances. 1 spreads it evenly
     * in diopters (1 / meters); higher gives finer control near infinity. */
    private static final float FOCUS_CURVE = 2f;

    /** One of the phone's back lenses. */
    private static final class Lens {
        /** The camera to lock onto, or null to let the phone pick from the zoom. */
        final String physicalId;
        /** Magnification compared with the main lens. */
        final float ratio;
        final float maxDigitalZoom;
        /** Closest focus in diopters (1 / meters), 0 if focus can't be set. */
        final float minFocusDistance;
        /** How wide it sees, in degrees along the sensor's long side. */
        final float viewAngle;

        /** mainReach is the main lens's {@link #reach}, or 0 if unknown. */
        Lens(String physicalId, float ratio, float maxDigitalZoom, float minFocusDistance, float mainReach) {
            this.physicalId = physicalId;
            this.ratio = ratio;
            this.maxDigitalZoom = maxDigitalZoom;
            this.minFocusDistance = minFocusDistance;
            this.viewAngle = mainReach > 0f
                    ? (float) Math.toDegrees(2 * Math.atan(1 / (2 * mainReach * ratio))) : 70f;
        }
    }

    private CameraManager cameraManager;
    private HandlerThread bgThread;
    private Handler bgHandler;

    private String cameraId;
    private boolean zoomRatioSupported = false;
    private float minZoomRatio = 1f;
    private List<Lens> lenses = new ArrayList<>();
    private volatile Lens lens = new Lens(null, 1f, 1f, 0f, 0f);
    /** Set if the phone refuses to lock onto a lens. */
    private boolean lensLockRefused = false;
    private volatile boolean lensSwitching = false;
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
    /** Digital-only zoom multiplier driven by pinch, on top of the chosen lens.
     * Only the lens button changes the lens. */
    private float currentZoom = 1f;
    private boolean torchOn = false;
    private boolean torchStrengthSupported = false;
    private int torchLevel = 1;
    private int maxTorchLevel = 1;
    private boolean manualFocusSupported = false;
    private volatile float currentFocusDistance = 0f;
    private volatile int currentFilter = Filters.NORMAL;
    private volatile boolean captureInProgress = false;
    private boolean fullSurface = false;
    /** Width / height to crop the photo being taken to, or 0 to keep all of it. */
    private volatile float stillCropAspect = 0f;
    private Uri lastPhotoUri;
    private Uri lastInsertedUri;
    private Size previewSizeCache;
    private Size stillSizeCache;

    private final float[] filterIntensity = {0f, 0.5f};
    // The edge-frequency slider didn't produce a visible difference, so it's
    // pinned at its minimum rather than exposed as a dead control.
    private static final float EDGE_FREQUENCY = 0f;
    private int curveActiveChannel = CurveEditorView.MASTER;

    private PreviewView previewView;
    private TextView statusText;
    private View shutterButton;
    private ImageView thumbnailView;
    private ImageView torchToggle;
    private ImageView fullSurfaceToggle;
    private SeekBar torchSlider;
    /** One button per lens, telephoto at the top. */
    private LinearLayout lensColumn;
    private List<Lens> lensColumnShows;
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

    /** A button that can always be tapped but only shows its icon while on. */
    private ImageView createHiddenToggle(int icon, int description) {
        ImageView toggle = new ImageView(this);
        toggle.setImageResource(icon);
        toggle.setScaleType(ImageView.ScaleType.CENTER);
        toggle.setContentDescription(getString(description));
        return toggle;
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

        lensColumn = new LinearLayout(this);
        lensColumn.setOrientation(LinearLayout.VERTICAL);
        FrameLayout.LayoutParams lensLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        lensLp.gravity = Gravity.TOP | Gravity.LEFT;
        lensLp.topMargin = (int) (LENS_TOP_DP * density);
        lensLp.leftMargin = (int) (LENS_LEFT_DP * density);
        root.addView(lensColumn, lensLp);

        // Sits to the right of the selected lens; updateLensUi moves it.
        zoomLabel = new TextView(this);
        zoomLabel.setTextColor(Color.WHITE);
        zoomLabel.setShadowLayer(4f, 0f, 1f, Color.BLACK);
        zoomLabel.setTextSize(13);
        zoomLabel.setGravity(Gravity.CENTER);
        zoomLabel.setBackground(pillBackground(density));
        int zoomPad = (int) (10 * density);
        zoomLabel.setPadding(zoomPad, 0, zoomPad, 0);
        zoomLabel.setMinWidth((int) (44 * density));
        zoomLabel.setVisibility(View.GONE);
        zoomLabel.setOnClickListener(v -> resetDigitalZoom());
        FrameLayout.LayoutParams zoomLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, (int) (ZOOM_LABEL_DP * density));
        zoomLp.gravity = Gravity.TOP | Gravity.LEFT;
        zoomLp.topMargin = (int) ((LENS_TOP_DP + (LENS_BUTTON_DP - ZOOM_LABEL_DP) / 2f) * density);
        zoomLp.leftMargin = (int) ((LENS_LEFT_DP + LENS_BUTTON_DP + 4) * density);
        root.addView(zoomLabel, zoomLp);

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

        focusEdgeSlider = new EdgeSliderView(this, true, false);
        focusEdgeSlider.setContentDescription(getString(R.string.focus_slider_description));
        focusEdgeSlider.setVisibility(View.GONE);
        focusEdgeSlider.setListener(this::applyFocus);
        FrameLayout.LayoutParams focusEdgeLp = new FrameLayout.LayoutParams(edgeSliderWidth, edgeSliderHeight);
        focusEdgeLp.gravity = Gravity.LEFT | Gravity.CENTER_VERTICAL;
        root.addView(focusEdgeSlider, focusEdgeLp);

        intensityEdgeSlider = new EdgeSliderView(this, false, true);
        intensityEdgeSlider.setContentDescription(getString(R.string.intensity_slider_description));
        intensityEdgeSlider.setVisibility(View.GONE);
        intensityEdgeSlider.setListener(value -> filterIntensity[currentFilter] = value);
        FrameLayout.LayoutParams intensityEdgeLp = new FrameLayout.LayoutParams(edgeSliderWidth, edgeSliderHeight);
        intensityEdgeLp.gravity = Gravity.RIGHT | Gravity.CENTER_VERTICAL;
        root.addView(intensityEdgeSlider, intensityEdgeLp);

        FrameLayout controlsRow = new FrameLayout(this);
        int controlsPad = (int) (18 * density);
        controlsRow.setPadding(controlsPad, controlsPad, controlsPad, controlsPad);

        thumbnailView = new ImageView(this);
        thumbnailView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        GradientDrawable thumbBg = new GradientDrawable();
        thumbBg.setColor(Color.rgb(20, 27, 34));
        thumbBg.setCornerRadius(10 * density);
        thumbnailView.setBackground(thumbBg);
        thumbnailView.setClipToOutline(true);
        // White inside black, so it shows up against any picture or background.
        GradientDrawable thumbOuter = new GradientDrawable();
        thumbOuter.setCornerRadius(10 * density);
        thumbOuter.setStroke((int) (1.5f * density), Color.BLACK);
        GradientDrawable thumbInner = new GradientDrawable();
        thumbInner.setCornerRadius(8.5f * density);
        thumbInner.setStroke((int) (2 * density), Color.WHITE);
        LayerDrawable thumbFrame = new LayerDrawable(new Drawable[]{thumbOuter, thumbInner});
        int thumbInset = (int) (1.5f * density);
        thumbFrame.setLayerInset(1, thumbInset, thumbInset, thumbInset, thumbInset);
        thumbnailView.setForeground(thumbFrame);
        thumbnailView.setContentDescription(getString(R.string.thumbnail_description));
        int thumbSize = (int) (52 * density);
        FrameLayout.LayoutParams thumbLp = new FrameLayout.LayoutParams(thumbSize, thumbSize);
        thumbLp.gravity = Gravity.START | Gravity.CENTER_VERTICAL;
        thumbnailView.setLayoutParams(thumbLp);
        thumbnailView.setOnClickListener(v -> openLastPhoto());
        controlsRow.addView(thumbnailView);

        shutterButton = createCircle(76, Color.TRANSPARENT, Color.WHITE, 4);
        shutterButton.setContentDescription(getString(R.string.shutter_description));
        FrameLayout.LayoutParams shutterLp = (FrameLayout.LayoutParams) shutterButton.getLayoutParams();
        shutterLp.gravity = Gravity.CENTER;
        shutterButton.setOnClickListener(v -> capturePhoto());
        controlsRow.addView(shutterButton);

        // Halfway between the thumbnail and the shutter.
        fullSurfaceToggle = createHiddenToggle(R.drawable.button_full_surface, R.string.full_surface_description);
        FrameLayout.LayoutParams fullSurfaceLp = new FrameLayout.LayoutParams(
                (int) (48 * density), (int) (48 * density));
        fullSurfaceLp.gravity = Gravity.START | Gravity.CENTER_VERTICAL;
        fullSurfaceToggle.setLayoutParams(fullSurfaceLp);
        fullSurfaceToggle.setOnClickListener(v -> {
            fullSurface = !fullSurface;
            fullSurfaceToggle.setActivated(fullSurface);
            previewView.setShowWholeFrame(fullSurface);
        });
        controlsRow.addView(fullSurfaceToggle);
        controlsRow.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) ->
                fullSurfaceToggle.setTranslationX((thumbnailView.getRight() + shutterButton.getLeft()) / 2f
                        - (fullSurfaceToggle.getLeft() + fullSurfaceToggle.getRight()) / 2f));

        LinearLayout torchColumn = new LinearLayout(this);
        torchColumn.setOrientation(LinearLayout.VERTICAL);
        torchColumn.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams torchColumnLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        torchColumnLp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        torchColumn.setLayoutParams(torchColumnLp);

        torchSlider = new SeekBar(this);
        torchSlider.setVisibility(View.GONE);
        torchSlider.setProgressTintList(null);
        torchSlider.setThumbTintList(null);
        torchSlider.setProgressDrawable(getDrawable(R.drawable.torch_track));
        torchSlider.setThumb(getDrawable(R.drawable.torch_thumb));
        torchSlider.setSplitTrack(false);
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

        torchToggle = createHiddenToggle(R.drawable.button_flashlight, R.string.torch_description);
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
        // Without this, baseline alignment shifts the tabs and each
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
                if (Math.abs(velocityY) > Math.abs(velocityX)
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

        // Only Edges has a strength; the curves are their own control.
        boolean showIntensity = index == Filters.EDGES;
        intensityEdgeSlider.setVisibility(showIntensity ? View.VISIBLE : View.GONE);
        if (showIntensity) {
            intensityEdgeSlider.setValue(filterIntensity[index]);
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

    /** Phones with several back lenses show them as one camera and pick the
     * lens themselves from the zoom, light and focus. Locking onto one means
     * asking for pictures from that physical camera, which needs a new session. */
    private void selectLens(Lens target) {
        if (target == lens || lensSwitching || captureInProgress
                || cameraDevice == null || captureSession == null) {
            return;
        }
        currentZoom = 1f;
        useLens(target);
        updateLensUi();
        if (lens.physicalId == null) {
            updateFocusSlider();
            pushZoomToCamera();
        } else {
            lensSwitching = true;
            captureSession = null;
            createSession();
        }
    }

    private void updateLensUi() {
        float density = getResources().getDisplayMetrics().density;
        if (lensColumnShows != lenses) {
            lensColumnShows = lenses;
            lensColumn.removeAllViews();
            for (int i = lenses.size() - 1; i >= 0; i--) {
                Lens l = lenses.get(i);
                LensIconView button = new LensIconView(this, l.viewAngle);
                button.setContentDescription(getString(R.string.lens_description, formatZoomLabel(l.ratio)));
                button.setOnClickListener(v -> selectLens(l));
                int size = (int) (LENS_BUTTON_DP * density);
                lensColumn.addView(button, new LinearLayout.LayoutParams(size, size));
            }
        }
        lensColumn.setVisibility(lenses.size() > 1 ? View.VISIBLE : View.GONE);
        int selectedRow = lenses.size() - 1 - lenses.indexOf(lens);
        for (int row = 0; row < lensColumn.getChildCount(); row++) {
            lensColumn.getChildAt(row).setSelected(row == selectedRow);
        }
        zoomLabel.setTranslationY(selectedRow * (int) (LENS_BUTTON_DP * density));
        updateZoomLabel();
    }

    /** Shown only while there's digital zoom to reset. */
    private void updateZoomLabel() {
        zoomLabel.setText(formatZoomLabel(currentZoom));
        zoomLabel.setVisibility(Math.round(currentZoom * 10f) > 10 ? View.VISIBLE : View.GONE);
    }

    private void useLens(Lens newLens) {
        lens = newLens;
        manualFocusSupported = newLens.minFocusDistance > 0f;
        currentFocusDistance = Math.min(currentFocusDistance, newLens.minFocusDistance);
        currentZoom = Math.max(1f, Math.min(currentZoom, newLens.maxDigitalZoom));
    }

    /** The phone's back lenses, widest first. */
    private List<Lens> findLenses() throws CameraAccessException {
        List<Lens> found = new ArrayList<>();
        float mainReach = reach(characteristics);
        if (Build.VERSION.SDK_INT >= 30 && zoomRatioSupported && !lensLockRefused && mainReach > 0f) {
            List<CaptureRequest.Key<?>> keys = characteristics.getAvailablePhysicalCameraRequestKeys();
            if (keys != null && keys.contains(CaptureRequest.CONTROL_ZOOM_RATIO)
                    && keys.contains(CaptureRequest.LENS_FOCUS_DISTANCE)) {
                // Some lenses are listed twice, once cropped to the middle of the
                // sensor. Same focal length means same lens; keep the wider one.
                java.util.Map<Float, Lens> byFocalLength = new java.util.HashMap<>();
                for (String id : characteristics.getPhysicalCameraIds()) {
                    CameraCharacteristics c = cameraManager.getCameraCharacteristics(id);
                    float reach = reach(c);
                    android.util.Range<Float> zoom = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
                    if (reach <= 0f || zoom == null) {
                        continue;
                    }
                    float focalLength = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)[0];
                    Lens candidate = new Lens(id, reach / mainReach,
                            Math.min(MAX_USABLE_ZOOM, zoom.getUpper()), closestFocus(c), mainReach);
                    Lens existing = byFocalLength.get(focalLength);
                    if (existing == null || candidate.ratio < existing.ratio) {
                        byFocalLength.put(focalLength, candidate);
                    }
                }
                found.addAll(byFocalLength.values());
                found.sort((a, b) -> Float.compare(a.ratio, b.ratio));
            }
        }
        if (found.isEmpty()) {
            float closest = closestFocus(characteristics);
            float digital = Math.min(MAX_USABLE_ZOOM, maxZoom);
            if (zoomRatioSupported && minZoomRatio < 0.95f) {
                found.add(new Lens(null, minZoomRatio, digital, closest, mainReach));
            }
            found.add(new Lens(null, 1f, digital, closest, mainReach));
        }
        for (Lens l : found) {
            Log.i(TAG, "Lens " + l.physicalId + ": " + l.ratio + "x, closest focus " + l.minFocusDistance);
        }
        return found;
    }

    /** Focal length over sensor width: how magnified a lens's picture is. */
    private static float reach(CameraCharacteristics c) {
        float[] focalLengths = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        SizeF sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (focalLengths == null || focalLengths.length == 0 || sensor == null) {
            return 0f;
        }
        return focalLengths[0] / sensor.getWidth();
    }

    private static float closestFocus(CameraCharacteristics c) {
        Float closest = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        return closest != null ? closest : 0f;
    }

    /** Lens, zoom, focus and flashlight, the same for preview and photos. */
    private CaptureRequest.Builder newRequest(int template, Surface target) throws CameraAccessException {
        CaptureRequest.Builder builder = lens.physicalId != null && Build.VERSION.SDK_INT >= 28
                ? cameraDevice.createCaptureRequest(template, Collections.singleton(lens.physicalId))
                : cameraDevice.createCaptureRequest(template);
        builder.addTarget(target);
        builder.set(CaptureRequest.CONTROL_AF_MODE, manualFocusSupported
                ? CaptureRequest.CONTROL_AF_MODE_OFF : CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        setFocus(builder);
        setZoom(builder);
        setTorch(builder);
        return builder;
    }

    private void setFocus(CaptureRequest.Builder builder) {
        if (!manualFocusSupported) {
            return;
        }
        builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, currentFocusDistance);
        if (lens.physicalId != null && Build.VERSION.SDK_INT >= 28) {
            builder.setPhysicalCameraKey(CaptureRequest.LENS_FOCUS_DISTANCE, currentFocusDistance, lens.physicalId);
        }
    }

    private void setZoom(CaptureRequest.Builder builder) {
        if (!zoomRatioSupported) {
            builder.set(CaptureRequest.SCALER_CROP_REGION, computeCropRect(currentZoom));
            return;
        }
        if (lens.physicalId == null) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, effectiveZoomRatio());
        } else {
            // On a locked lens, zoom is only a digital crop and 1 is its full
            // view. Leave the lens's own magnification out of the shared
            // setting too: with it in, the telephoto looked zoomed in at 1.
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, currentZoom);
            builder.setPhysicalCameraKey(CaptureRequest.CONTROL_ZOOM_RATIO, currentZoom, lens.physicalId);
        }
    }

    private void setTorch(CaptureRequest.Builder builder) {
        builder.set(CaptureRequest.FLASH_MODE,
                torchOn ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
        if (Build.VERSION.SDK_INT >= 35 && torchStrengthSupported) {
            builder.set(CaptureRequest.FLASH_STRENGTH_LEVEL, torchOn ? torchLevel : 1);
        }
    }

    /** Resets only the pinch-driven digital multiplier, leaving the lens
     * preset (ultra-wide/main/tele) alone. */
    private void resetDigitalZoom() {
        currentZoom = 1f;
        updateZoomLabel();
        pushZoomToCamera();
    }

    private float effectiveZoomRatio() {
        return Math.max(minZoomRatio, Math.min(lens.ratio * currentZoom, maxZoom));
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

    private void prepareCharacteristics() throws CameraAccessException {
        sensorArraySize = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        Integer orientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
        sensorOrientation = orientation != null ? orientation : 90;
        rotationDegrees = computeRotationDegrees();

        android.util.Range<Float> zoomRange = Build.VERSION.SDK_INT >= 30
                ? characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) : null;
        zoomRatioSupported = zoomRange != null;
        if (zoomRatioSupported) {
            minZoomRatio = zoomRange.getLower();
            maxZoom = zoomRange.getUpper();
        } else {
            minZoomRatio = 1f;
            Float rawMaxZoom = characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            maxZoom = Math.min(MAX_USABLE_ZOOM, rawMaxZoom != null ? rawMaxZoom : 1f);
        }
        // Keep the chosen lens when coming back to the app; otherwise start on the main one.
        lenses = findLenses();
        Lens start = lenses.get(0);
        for (Lens l : lenses) {
            if (Math.abs(l.ratio - lens.ratio) < Math.abs(start.ratio - lens.ratio)) {
                start = l;
            }
        }
        useLens(start);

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
        CameraDevice device = cameraDevice;
        if (device == null) {
            return;
        }
        CameraCaptureSession.StateCallback callback = new CameraCaptureSession.StateCallback() {
            @Override
            public void onConfigured(CameraCaptureSession session) {
                lensSwitching = false;
                if (cameraDevice != device) {
                    return; // The app was left while this was starting.
                }
                captureSession = session;
                startRepeatingPreview();
            }

            @Override
            public void onConfigureFailed(CameraCaptureSession session) {
                runOnUiThread(() -> sessionFailed(device));
            }
        };
        try {
            Surface preview = previewReader.getSurface();
            Surface still = stillReader.getSurface();
            if (lens.physicalId != null && Build.VERSION.SDK_INT >= 28) {
                List<OutputConfiguration> outputs = new ArrayList<>();
                for (Surface surface : new Surface[]{preview, still}) {
                    OutputConfiguration output = new OutputConfiguration(surface);
                    output.setPhysicalCameraId(lens.physicalId);
                    outputs.add(output);
                }
                device.createCaptureSessionByOutputConfigurations(outputs, callback, bgHandler);
            } else {
                device.createCaptureSession(java.util.Arrays.asList(preview, still), callback, bgHandler);
            }
        } catch (CameraAccessException | IllegalArgumentException | IllegalStateException e) {
            Log.e(TAG, "Couldn't start lens " + lens.physicalId, e);
            runOnUiThread(() -> sessionFailed(device));
        }
    }

    /** If the phone won't lock onto a lens, say so and carry on without locking. */
    private void sessionFailed(CameraDevice device) {
        lensSwitching = false;
        if (cameraDevice != device) {
            return;
        }
        if (lens.physicalId == null) {
            setStatus("Couldn't start the camera.");
            return;
        }
        Log.e(TAG, "Phone refused to lock onto lens " + lens.physicalId);
        lensLockRefused = true;
        lens = new Lens(null, 1f, 1f, 0f, 0f);
        closeCamera();
        tryOpenCamera();
        setStatus("This phone won't lock onto a lens.");
    }

    private void startRepeatingPreview() {
        try {
            previewBuilder = newRequest(CameraDevice.TEMPLATE_PREVIEW, previewReader.getSurface());
            captureSession.setRepeatingRequest(previewBuilder.build(), null, bgHandler);
            runOnUiThread(() -> {
                torchSlider.setMax(Math.max(1, maxTorchLevel - 1));
                torchSlider.setProgress(Math.max(0, torchLevel - 1));
                torchSlider.setVisibility(torchStrengthSupported ? View.INVISIBLE : View.GONE);
                updateTorchUi();
                updateFocusSlider();
                updateLensUi();
            });
        } catch (CameraAccessException | IllegalStateException e) {
            Log.e(TAG, "Couldn't start the live preview", e);
            runOnUiThread(() -> setStatus("Couldn't start the live preview."));
        }
    }

    private void closeCamera() {
        lensSwitching = false;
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

    /** Pinch: digital zoom on the current lens, never a lens change. */
    private void applyZoom(float newDigitalZoom) {
        currentZoom = Math.max(1f, Math.min(newDigitalZoom, lens.maxDigitalZoom));
        updateZoomLabel();
        pushZoomToCamera();
    }

    private void pushZoomToCamera() {
        if (previewBuilder == null || captureSession == null) {
            return;
        }
        try {
            setZoom(previewBuilder);
            captureSession.setRepeatingRequest(previewBuilder.build(), null, bgHandler);
        } catch (CameraAccessException e) {
            setStatus("Couldn't change zoom.");
        }
    }

    /** The top of the slider is infinity, the bottom is as close as the lens goes. */
    private void applyFocus(float value) {
        if (!manualFocusSupported) {
            return;
        }
        currentFocusDistance = (float) Math.pow(1f - value, FOCUS_CURVE) * lens.minFocusDistance;
        if (previewBuilder == null || captureSession == null) {
            return;
        }
        try {
            setFocus(previewBuilder);
            captureSession.setRepeatingRequest(previewBuilder.build(), null, bgHandler);
        } catch (CameraAccessException e) {
            setStatus("Couldn't change focus.");
        }
    }

    private void updateFocusSlider() {
        focusEdgeSlider.setVisibility(manualFocusSupported ? View.VISIBLE : View.GONE);
        if (manualFocusSupported) {
            focusEdgeSlider.setValue(1f - (float) Math.pow(
                    currentFocusDistance / lens.minFocusDistance, 1f / FOCUS_CURVE));
        }
    }

    private void applyTorch() {
        if (previewBuilder == null || captureSession == null) {
            runOnUiThread(this::updateTorchUi);
            return;
        }
        try {
            setTorch(previewBuilder);
            captureSession.setRepeatingRequest(previewBuilder.build(), null, bgHandler);
        } catch (CameraAccessException e) {
            setStatus("Flashlight unavailable.");
        }
        runOnUiThread(this::updateTorchUi);
    }

    private void updateTorchUi() {
        torchToggle.setActivated(torchOn);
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
            finalBitmap = cropToAspect(rotateBitmap(bitmap, rotationDegrees), stillCropAspect);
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
        if (curveEditorView != null) {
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

    /** Keeps the middle of the picture, the same part PreviewView fills the
     * screen with. */
    private static Bitmap cropToAspect(Bitmap src, float aspect) {
        if (aspect <= 0f) {
            return src;
        }
        int width = Math.max(1, Math.min(src.getWidth(), Math.round(src.getHeight() * aspect)));
        int height = Math.max(1, Math.min(src.getHeight(), Math.round(src.getWidth() / aspect)));
        return Bitmap.createBitmap(src, (src.getWidth() - width) / 2, (src.getHeight() - height) / 2, width, height);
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
        stillCropAspect = fullSurface || previewView.getHeight() == 0
                ? 0f : previewView.getWidth() / (float) previewView.getHeight();
        try {
            CaptureRequest.Builder stillBuilder =
                    newRequest(CameraDevice.TEMPLATE_STILL_CAPTURE, stillReader.getSurface());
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
            } else {
                setStatus(getString(R.string.save_failed));
            }
        });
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
