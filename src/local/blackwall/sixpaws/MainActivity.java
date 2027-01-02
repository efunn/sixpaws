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
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;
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
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Log;
import android.util.LongSparseArray;
import android.util.Size;
import android.util.SizeF;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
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
    /** Room beside the curve editor for the delete button and the presets. */
    private static final int CURVE_SIDE_DP = 64;
    private static final int INTENSITY_TOP_DP = 48;
    private static final int SHUTTER_SWIPE_DP = 32;
    private static final int BANANA_BUTTON_DP = 40;
    private static final int BANANA_MARGIN_DP = 4;
    /** Corner space the banana keeps clear of, for its button and distance. */
    private static final int BANANA_CORNER_DP = 52;
    /** How much of the focus slider goes to far distances. 1 spreads it evenly
     * in diopters (1 / meters); higher gives finer control near infinity. */
    private static final float FOCUS_CURVE = 2f;
    /** Frames of the two rangefinder lenses taken this close together belong
     * together. Less than the time between frames at 30 a second. */
    private static final long SAME_MOMENT_NANOS = 25_000_000;
    private static final int RANGEFINDER_GIVE_UP_MS = 5000;
    private static final int PATCH_LONG_EDGE = 2048;
    private static final int BRIEFLY_MS = 3000;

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
        /** The camera whose focal length and sensor these are, or null. */
        final CameraCharacteristics optics;

        /** mainReach is the main lens's {@link #reach}, or 0 if unknown. */
        Lens(String physicalId, float ratio, float maxDigitalZoom, float minFocusDistance, float mainReach,
             CameraCharacteristics optics) {
            this.physicalId = physicalId;
            this.ratio = ratio;
            this.maxDigitalZoom = maxDigitalZoom;
            this.minFocusDistance = minFocusDistance;
            this.optics = optics;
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
    private volatile Lens lens = new Lens(null, 1f, 1f, 0f, 0f, null);
    /** Set if the phone refuses to lock onto a lens. */
    private boolean lensLockRefused = false;
    private volatile boolean lensSwitching = false;
    private CameraCharacteristics characteristics;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private CaptureRequest.Builder previewBuilder;
    private ImageReader previewReader;
    private ImageReader stillReader;
    private volatile ImageReader wideReader;

    private Rect sensorArraySize;
    private int sensorOrientation;
    private int rotationDegrees;
    private float maxZoom = 1f;
    /** Digital-only zoom multiplier driven by pinch, on top of the chosen lens.
     * Only the lens button changes the lens. */
    private volatile float currentZoom = 1f;
    private boolean torchOn = false;
    private boolean torchStrengthSupported = false;
    private int torchLevel = 1;
    private int maxTorchLevel = 1;
    private boolean manualFocusSupported = false;
    private volatile float currentFocusDistance = 0f;
    private volatile int currentFilter = Filters.NORMAL;
    private volatile boolean captureInProgress = false;
    private volatile boolean fullSurface = false;
    /** Width / height to crop the photo being taken to, or 0 to keep all of it. */
    private volatile float stillCropAspect = 0f;
    /** The banana to put in the photo being taken, or null. */
    private volatile Banana.Placement stillBanana;
    /** The latest photo or video. */
    private Uri lastPhotoUri;
    private String lastPhotoType = "image/jpeg";
    private Uri lastInsertedUri;
    // Reused for every preview frame: one bitmap on screen, one on its way, one
    // being filled in.
    private int[] previewPixels = new int[0];
    private final Bitmap[] previewBitmaps = new Bitmap[3];
    private int nextPreviewBitmap = 0;
    private volatile boolean previewFrameWaiting = false;
    private Size previewSizeCache;
    private Size stillSizeCache;

    private final float[] filterIntensity = {0f, 0.5f, 0f};
    // The edge-frequency slider didn't produce a visible difference, so it's
    // pinned at its minimum rather than exposed as a dead control.
    private static final float EDGE_FREQUENCY = 0f;
    private int curveActiveChannel = CurveEditorView.MASTER;

    private PreviewView previewView;
    private Banana banana;
    private volatile boolean bananaOn = false;
    /** Where it was in the latest preview frame, or null. */
    private volatile Banana.Placement bananaPlacement;
    private TextView bananaNote;
    private TextView recordingLabel;
    /** True from the swipe until the video is saved. */
    private boolean recording = false;
    /** Only the camera thread sets this. */
    private volatile VideoRecorder recorder;
    private Uri recordingUri;
    private ParcelFileDescriptor recordingFile;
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
    private CurvePresets curvePresets;
    private PresetCarouselView presetCarousel;
    private ImageView deletePointButton;
    private TextView resetTab;
    private PowerReadout powerReadout;
    private TextView swayTestButton, correctionButton;
    private LinearLayout readoutButtons;
    /** What the patch makes up for, to compare: nothing, stabilization, or also
     * the phone turning between the two lenses' frames. */
    private static final int CORRECT_NOTHING = 0, CORRECT_OIS = 1, CORRECT_TIMING = 2;
    private static final int[] CORRECTION_NAMES = {R.string.rangefinder_correction_off,
            R.string.rangefinder_correction_on, R.string.rangefinder_correction_timing};
    private volatile int correction = CORRECT_TIMING;
    private PhoneTurn phoneTurn;
    /** Whether the gyroscope's clock is the cameras', so they can be compared. */
    private volatile boolean sharedClock;
    /** What stabilization does to the aim in this frame, corrected or not. Camera thread. */
    private double[] swayNow = {0, 0};
    private LaserGrid laserGrid;
    private volatile boolean laserGridOn = false;

    private Rangefinder rangefinder;
    /** The lens behind the rangefinder's patch, the next wider one than the main
     * picture's, or null when that's off. */
    private volatile Lens rangefinderWide;
    /** One for each lens that's been behind the patch, kept until the camera is
     * closed: the camera thread may still be reading from the one before. */
    private final java.util.Map<Lens, ImageReader> patchReaders = new java.util.HashMap<>();
    private volatile boolean alignRequested = false;
    private volatile boolean swayTestRequested = false;
    private static final long SWAY_TEST_NANOS = 10_000_000_000L;
    /** A frame and its details belong together if their times differ by less. */
    private static final long SAME_FRAME_NANOS = 8_000_000;
    /** What the two lenses did in the last few frames, by time. Only the camera
     * thread uses these. */
    private final LongSparseArray<LensSway.Moment> moments = new LongSparseArray<>();
    private LensSway.Moment moment;
    private boolean momentOnTime;
    /** While testing: the aim each frame needed, and how far off it was. */
    private List<double[]> swayNeeded, swayLeft;
    private StringBuilder swayLog;
    private long swayTestStarted;
    private long swaySecondsShown;
    private volatile String swayNote = "", fitNote = "";
    /** The next pair of frames is to be saved as a photo. */
    private volatile boolean pairPhotoRequested = false;
    private long measuredNanos;
    private volatile String rangefinderOffset = "";
    private volatile String rangefinderLive = "";
    // What the lenses say they're doing.
    private volatile float mainFocusActual, wideFocusActual, mainZoomActual = 1f, wideZoomActual = 1f;
    private volatile boolean rangefinderWorks = false;
    // Waiting for the other lens's frame. Only the camera thread uses these.
    private Image waitingMain, waitingWide;
    private int[] widePixels = new int[0];
    private final Bitmap[] wideBitmaps = new Bitmap[3];
    private final Runnable hideStatus = () -> setStatus(null);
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

        CrashNote.watch(this);
        cameraManager = (CameraManager) getSystemService(CAMERA_SERVICE);

        curvePresets = new CurvePresets(getSharedPreferences("curves", MODE_PRIVATE));
        banana = new Banana(this);
        buildUi();
        wireGestures();
        String crash = CrashNote.take(this);
        if (crash != null) {
            setStatus("Last time it crashed. Tap to hide.\n" + crash);
        }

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

    /** A button whose icon says whether it's on. Some icons are blank when off. */
    private ImageView createToggle(int icon, int description) {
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

    private TextView readoutButton(float density) {
        TextView button = new TextView(this);
        button.setTextColor(Color.WHITE);
        button.setTextSize(15);
        button.setGravity(Gravity.CENTER);
        button.setPadding((int) (16 * density), 0, (int) (16 * density), 0);
        GradientDrawable background = pillBackground(density);
        background.setColor(Color.argb(160, 10, 12, 15));
        button.setBackground(background);
        return button;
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
        laserGrid = new LaserGrid(this, previewView);
        laserGrid.setVisibility(View.GONE);
        root.addView(laserGrid, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        rangefinder = new Rangefinder(this, previewView);
        phoneTurn = new PhoneTurn(this);
        rangefinder.setVisibility(View.GONE);
        root.addView(rangefinder, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        statusText = new TextView(this);
        statusText.setTextColor(Color.WHITE);
        statusText.setTextSize(15);
        statusText.setGravity(Gravity.CENTER);
        statusText.setBackgroundColor(Color.argb(235, 10, 12, 15));
        int statusPadH = (int) (16 * density), statusPadV = (int) (10 * density);
        statusText.setPadding(statusPadH, statusPadV, statusPadH, statusPadV);
        statusText.setVisibility(View.GONE);
        statusText.setOnClickListener(v -> setStatus(null));
        FrameLayout.LayoutParams statusLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        statusLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        statusLp.topMargin = (int) (24 * density);
        powerReadout = new PowerReadout(this);
        FrameLayout.LayoutParams powerLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        powerLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        powerLp.topMargin = (int) (8 * density);
        swayTestButton = readoutButton(density);
        swayTestButton.setText(R.string.rangefinder_test);
        swayTestButton.setOnClickListener(v -> {
            if (canAlign()) {
                swayTestRequested = true;
            }
        });
        correctionButton = readoutButton(density);
        correctionButton.setText(CORRECTION_NAMES[correction]);
        correctionButton.setOnClickListener(v -> {
            correction = (correction + 1) % CORRECTION_NAMES.length;
            correctionButton.setText(CORRECTION_NAMES[correction]);
        });
        readoutButtons = new LinearLayout(this);
        readoutButtons.setVisibility(View.GONE);
        LinearLayout.LayoutParams correctionLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT);
        correctionLp.rightMargin = (int) (8 * density);
        readoutButtons.addView(correctionButton, correctionLp);
        readoutButtons.addView(swayTestButton, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT));
        LinearLayout readoutColumn = new LinearLayout(this);
        readoutColumn.setOrientation(LinearLayout.VERTICAL);
        readoutColumn.setGravity(Gravity.CENTER_HORIZONTAL);
        readoutColumn.addView(powerReadout, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams testLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, (int) (48 * density));
        testLp.topMargin = (int) (8 * density);
        readoutColumn.addView(readoutButtons, testLp);
        root.addView(readoutColumn, powerLp);
        // In front of the readout, which would hide it.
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
        zoomLabel.setLayerType(View.LAYER_TYPE_HARDWARE, null);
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
        // High enough to stay clear of the curve presets below it.
        intensityEdgeLp.gravity = Gravity.RIGHT | Gravity.TOP;
        intensityEdgeLp.topMargin = (int) (INTENSITY_TOP_DP * density);
        root.addView(intensityEdgeSlider, intensityEdgeLp);

        ImageView bananaToggle = createToggle(R.drawable.button_banana, R.string.banana_description);
        bananaToggle.setOnClickListener(v -> {
            bananaOn = !bananaOn;
            bananaToggle.setActivated(bananaOn);
            updateBananaNote();
        });
        int bananaButtonSize = (int) (BANANA_BUTTON_DP * density);
        FrameLayout.LayoutParams bananaLp = new FrameLayout.LayoutParams(
                bananaButtonSize, bananaButtonSize, Gravity.TOP | Gravity.RIGHT);
        bananaLp.topMargin = (int) (BANANA_MARGIN_DP * density);
        bananaLp.rightMargin = (int) (BANANA_MARGIN_DP * density);
        root.addView(bananaToggle, bananaLp);

        // The banana's distance, under its button.
        bananaNote = new TextView(this);
        bananaNote.setTextColor(Color.WHITE);
        bananaNote.setShadowLayer(4f, 0f, 1f, Color.BLACK);
        bananaNote.setTextSize(13);
        bananaNote.setGravity(Gravity.CENTER);
        bananaNote.setSingleLine(true);
        bananaNote.setVisibility(View.GONE);
        FrameLayout.LayoutParams noteLp = new FrameLayout.LayoutParams(
                bananaButtonSize + 2 * bananaLp.rightMargin, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.RIGHT);
        noteLp.topMargin = bananaLp.topMargin + bananaButtonSize - (int) (4 * density);
        root.addView(bananaNote, noteLp);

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
        shutterButton.setOnClickListener(v -> {
            if (recording) {
                stopRecording();
            } else {
                capturePhoto();
            }
        });
        shutterButton.setOnTouchListener(new SwipeLeftListener(SHUTTER_SWIPE_DP * density, this::startRecording));
        shutterButton.setOnLongClickListener(v -> {
            powerReadout.toggle();
            updateLaserGrid();
            updateReadoutButtons();
            return true;
        });
        controlsRow.addView(shutterButton);

        // Inside the shutter while recording.
        recordingLabel = new TextView(this);
        recordingLabel.setTextColor(Color.WHITE);
        recordingLabel.setTextSize(16);
        recordingLabel.setGravity(Gravity.CENTER);
        recordingLabel.setVisibility(View.GONE);
        controlsRow.addView(recordingLabel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        // Halfway between the thumbnail and the shutter.
        fullSurfaceToggle = createToggle(R.drawable.button_full_surface, R.string.full_surface_description);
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

        torchToggle = createToggle(R.drawable.button_flashlight, R.string.torch_description);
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
        // The preview behind this changes 30 times a second. Keeping the drawn
        // panel saves redrawing it, shadows and all, each time.
        panel.setLayerType(View.LAYER_TYPE_HARDWARE, null);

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
                updateCurveButtons();
            });
            tabsRow.addView(tab);
            curveTabs.add(tab);
        }
        resetTab = new TextView(this);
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
        resetTab.setOnClickListener(v -> {
            if (curveEditorView.getCurves().isStraight(curveActiveChannel)) {
                // Nothing left to reset here, so go back to the default curves.
                curvePresets.pick(Curves.STRAIGHT);
                curveEditorView.setCurves(new Curves());
                updateCurveControls();
            } else {
                curvePresets.finishDraft();
                curveEditorView.resetChannel(curveActiveChannel);
            }
        });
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
        // Size the editor from the *actual* available screen size instead
        // of a fixed 260dp: on a short screen (or with large system font
        // scaling pushing up the rest of the chrome), a fixed size can push
        // the tabs row above the panel up past the top of the visible area,
        // which looks exactly like the tabs being "cut off" at the top. The
        // width leaves room for the columns on both sides.
        float screenHeightDp = getResources().getDisplayMetrics().heightPixels / density;
        float screenWidthDp = getResources().getDisplayMetrics().widthPixels / density;
        float reservedDp = 50 /* tabs row */ + 24 /* panel padding */ + 140 /* shutter row + status/nav bars */;
        float roomDp = Math.min(screenHeightDp - reservedDp, screenWidthDp - 24 - 2 * CURVE_SIDE_DP);
        int editorSize = (int) (Math.max(180f, Math.min(260f, roomDp)) * density);
        curveEditorView.setListener(() -> {
            int before = curvePresets.list().size();
            curvePresets.edited(curveEditorView.getCurves().encode());
            updateCurveControls();
            if (curvePresets.list().size() > before) {
                presetCarousel.slideInNewest();
            }
        });

        int buttonSize = (int) (48 * density);
        deletePointButton = createCurveButton(R.drawable.ic_delete_point, R.string.delete_point_description);
        deletePointButton.setOnClickListener(v -> curveEditorView.deletePoint());
        FrameLayout leftColumn = new FrameLayout(this);
        leftColumn.addView(deletePointButton, new FrameLayout.LayoutParams(
                buttonSize, buttonSize, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));

        presetCarousel = new PresetCarouselView(this);
        presetCarousel.setContentDescription(getString(R.string.presets_description));
        presetCarousel.setListener(new PresetCarouselView.Listener() {
            @Override
            public void onPicked(String preset) {
                curvePresets.pick(preset);
                curveEditorView.setCurves(Curves.decode(preset));
                // Not the carousel, which may still be scrolling.
                updateCurveButtons();
            }

            @Override
            public boolean canDelete(String preset) {
                return curvePresets.canDelete(preset);
            }

            @Override
            public void onAddTapped() {
                curvePresets.startNew();
                updateCurveControls();
                presetCarousel.slideInNewest();
            }

            @Override
            public void onSwipedAway(String preset) {
                boolean inUse = preset.equals(curvePresets.current());
                curvePresets.delete(preset);
                if (inUse) {
                    curveEditorView.setCurves(Curves.decode(curvePresets.current()));
                }
                updateCurveControls();
            }
        });

        LinearLayout editorRow = new LinearLayout(this);
        editorRow.setOrientation(LinearLayout.HORIZONTAL);
        // A preset being swiped away slides out of its column, behind the curves.
        editorRow.setClipChildren(false);
        curveEditorView.setTranslationZ(1f);
        editorRow.addView(leftColumn, new LinearLayout.LayoutParams(0, editorSize, 1f));
        editorRow.addView(curveEditorView, new LinearLayout.LayoutParams(editorSize, editorSize));
        editorRow.addView(presetCarousel, new LinearLayout.LayoutParams(0, editorSize, 1f));
        panel.addView(editorRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        curveEditorView.setCurves(Curves.decode(curvePresets.current()));
        updateCurveControls();

        parent.addView(panel, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        updateCurveTabHighlight();
    }

    private ImageView createCurveButton(int icon, int description) {
        ImageView button = new ImageView(this);
        button.setImageResource(icon);
        button.setScaleType(ImageView.ScaleType.CENTER);
        button.setContentDescription(getString(description));
        return button;
    }

    private void updateCurveControls() {
        updateCurveButtons();
        presetCarousel.setPresets(curvePresets.list(), curvePresets.current());
    }

    private void updateCurveButtons() {
        boolean usable = curveEditorView.canDeletePoint();
        deletePointButton.setEnabled(usable);
        deletePointButton.setImageAlpha(usable ? 255 : 90);
        presetCarousel.setShowAdd(curvePresets.canStartNew());
        updateCurveTabHighlight();
    }

    private void updateCurveTabHighlight() {
        int[] channels = {CurveEditorView.MASTER, CurveEditorView.RED, CurveEditorView.GREEN, CurveEditorView.BLUE};
        for (int i = 0; i < curveTabs.size(); i++) {
            highlightPill(curveTabs.get(i), channels[i] == curveActiveChannel);
        }
        // In the channel's color while there's something on it to reset. Plain
        // once it's straight, when Reset goes back to the default curves.
        highlightPill(resetTab, !curveEditorView.getCurves().isStraight(curveActiveChannel));
    }

    private void highlightPill(TextView pill, boolean highlighted) {
        float density = getResources().getDisplayMetrics().density;
        GradientDrawable bg = (GradientDrawable) pill.getBackground();
        if (highlighted) {
            bg.setColor(CurveEditorView.channelColor(curveActiveChannel));
            bg.setStroke(0, Color.TRANSPARENT);
            pill.setTextColor(Color.rgb(8, 10, 13));
        } else {
            bg.setColor(Color.TRANSPARENT);
            bg.setStroke((int) (1.5f * density), Color.argb(160, 255, 255, 255));
            pill.setTextColor(Color.WHITE);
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

    /** Runs an action on a swipe left, which then no longer counts as a tap or
     * long press. */
    private static final class SwipeLeftListener implements View.OnTouchListener {
        private final float distance;
        private final Runnable action;
        private float startX, startY;
        private boolean swiped;

        SwipeLeftListener(float distance, Runnable action) {
            this.distance = distance;
            this.action = action;
        }

        @Override
        public boolean onTouch(View v, MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                startX = event.getX();
                startY = event.getY();
                swiped = false;
            } else if (!swiped && event.getActionMasked() == MotionEvent.ACTION_MOVE) {
                float left = startX - event.getX();
                if (left > distance && left > Math.abs(event.getY() - startY)) {
                    swiped = true;
                    MotionEvent cancel = MotionEvent.obtain(event);
                    cancel.setAction(MotionEvent.ACTION_CANCEL);
                    v.onTouchEvent(cancel);
                    cancel.recycle();
                    action.run();
                }
            }
            return swiped;
        }
    }

    private void wireGestures() {
        gestureDetector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onSingleTapUp(MotionEvent e) {
                alignRangefinder();
                return true;
            }

            @Override
            public void onLongPress(MotionEvent e) {
                resetAlignment();
            }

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
                    int count = Filters.NAMES.length;
                    int next = (currentFilter + direction + count) % count;
                    if (next == Filters.RANGEFINDER && !canRangefind()) {
                        next = (next + direction + count) % count;
                    }
                    selectFilter(next);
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
        boolean wantsRangefinder = index == Filters.RANGEFINDER;
        if (wantsRangefinder != (rangefinderWide != null) && !switchRangefinder(wantsRangefinder)) {
            return;
        }
        currentFilter = index;

        // Only Edges has a strength; the curves are their own control.
        boolean showIntensity = index == Filters.EDGES;
        intensityEdgeSlider.setVisibility(showIntensity ? View.VISIBLE : View.GONE);
        if (showIntensity) {
            intensityEdgeSlider.setValue(filterIntensity[index]);
        }
    }

    private void showBriefly(int message) {
        showBriefly(getString(message));
    }

    private void showBriefly(String message) {
        setStatus(message);
        statusText.postDelayed(hideStatus, BRIEFLY_MS);
    }

    private void setStatus(String message) {
        statusText.removeCallbacks(hideStatus);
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
        powerReadout.resume();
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
        powerReadout.pause();
        stopRecording();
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
        if (rangefinderWide != null && target == lenses.get(0)) {
            return; // There's no wider one for the patch.
        }
        currentZoom = 1f;
        useLens(target);
        if (rangefinderWide != null) {
            rangefinderWide = nextWider();
            rangefinder.clear();
        }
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
            View button = lensColumn.getChildAt(row);
            button.setSelected(row == selectedRow);
            // The rangefinder needs a wider lens than the one in use.
            button.setAlpha(rangefinderWide != null && row == lenses.size() - 1 ? 0.35f : 1f);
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
                            Math.min(MAX_USABLE_ZOOM, zoom.getUpper()), closestFocus(c), mainReach, c);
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
                found.add(new Lens(null, minZoomRatio, digital, closest, mainReach, characteristics));
            }
            found.add(new Lens(null, 1f, digital, closest, mainReach, characteristics));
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
        Lens wide = rangefinderWide;
        CaptureRequest.Builder builder;
        if (wide != null && Build.VERSION.SDK_INT >= 28) {
            builder = cameraDevice.createCaptureRequest(template,
                    new java.util.HashSet<>(java.util.Arrays.asList(lens.physicalId, wide.physicalId)));
            builder.addTarget(wideReader.getSurface());
            setStabilization(builder);
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
        } else if (lens.physicalId != null && Build.VERSION.SDK_INT >= 28) {
            builder = cameraDevice.createCaptureRequest(template, Collections.singleton(lens.physicalId));
        } else {
            builder = cameraDevice.createCaptureRequest(template);
        }
        builder.addTarget(target);
        builder.set(CaptureRequest.CONTROL_AF_MODE, manualFocusSupported
                ? CaptureRequest.CONTROL_AF_MODE_OFF : CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        setFocus(builder);
        setZoom(builder);
        setTorch(builder);
        if (laserGridOn && Build.VERSION.SDK_INT >= 29) {
            LaserGrid.enable(builder);
        }
        return builder;
    }

    private void setFocus(CaptureRequest.Builder builder) {
        if (!manualFocusSupported) {
            return;
        }
        builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, currentFocusDistance);
        if (lens.physicalId != null && Build.VERSION.SDK_INT >= 28) {
            builder.setPhysicalCameraKey(CaptureRequest.LENS_FOCUS_DISTANCE, currentFocusDistance, lens.physicalId);
            Lens wide = rangefinderWide;
            if (wide != null) {
                builder.setPhysicalCameraKey(CaptureRequest.LENS_FOCUS_DISTANCE,
                        Math.min(currentFocusDistance, wide.minFocusDistance), wide.physicalId);
            }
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
            Lens wide = rangefinderWide;
            // With two lenses running it zooms both, so the app zooms instead.
            float zoom = wide != null ? 1f : currentZoom;
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom);
            builder.setPhysicalCameraKey(CaptureRequest.CONTROL_ZOOM_RATIO, zoom, lens.physicalId);
            if (wide != null) {
                // The Pixel didn't zoom for other values here, but the patch was farther off.
                builder.setPhysicalCameraKey(CaptureRequest.CONTROL_ZOOM_RATIO, 1f, wide.physicalId);
            }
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
            // Room for a frame that waits for the rangefinder's other lens.
            previewReader = ImageReader.newInstance(
                    previewSizeCache.getWidth(), previewSizeCache.getHeight(),
                    android.graphics.ImageFormat.YUV_420_888, 4);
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
        if (rangefinderWide != null) {
            // The lenses were just looked up again.
            rangefinderWide = canRangefind() && lens != lenses.get(0) ? nextWider() : null;
            if (rangefinderWide == null) {
                currentFilter = Filters.NORMAL;
            }
            showRangefinder();
        }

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
            runOnUiThread(() -> leaveRangefinder());
        }

        @Override
        public void onError(CameraDevice device, int error) {
            device.close();
            cameraDevice = null;
            Log.e(TAG, "Camera error " + error);
            runOnUiThread(() -> {
                if (!leaveRangefinder()) {
                    setStatus("Camera error (" + error + ").");
                }
            });
        }
    };

    private void createSession() {
        CameraDevice device = cameraDevice;
        if (device == null || previewReader == null) {
            return;
        }
        CameraCaptureSession.StateCallback callback = new CameraCaptureSession.StateCallback() {
            @Override
            public void onConfigured(CameraCaptureSession session) {
                if (cameraDevice != device) {
                    lensSwitching = false;
                    return; // The app was left while this was starting.
                }
                startRepeatingPreview(session);
                lensSwitching = false;
            }

            @Override
            public void onConfigureFailed(CameraCaptureSession session) {
                runOnUiThread(() -> sessionFailed(device));
            }
        };
        try {
            Surface preview = previewReader.getSurface();
            Surface still = stillReader.getSurface();
            Lens wide = rangefinderWide;
            if (wide != null && Build.VERSION.SDK_INT >= 28) {
                prepareRangefinder(wide);
                // No photo stream: only one stream for each lens is known to work.
                OutputConfiguration main = new OutputConfiguration(preview);
                main.setPhysicalCameraId(lens.physicalId);
                OutputConfiguration patch = new OutputConfiguration(wideReader.getSurface());
                patch.setPhysicalCameraId(wide.physicalId);
                device.createCaptureSessionByOutputConfigurations(
                        java.util.Arrays.asList(main, patch), callback, bgHandler);
            } else if (laserGridOn && Build.VERSION.SDK_INT >= 29) {
                List<OutputConfiguration> outputs = new ArrayList<>();
                for (Surface surface : new Surface[]{preview, still}) {
                    OutputConfiguration output = new OutputConfiguration(surface);
                    if (lens.physicalId != null) {
                        output.setPhysicalCameraId(lens.physicalId);
                    }
                    outputs.add(output);
                }
                SessionConfiguration session = new SessionConfiguration(
                        SessionConfiguration.SESSION_REGULAR, outputs, bgHandler::post, callback);
                CaptureRequest.Builder settings = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                if (LaserGrid.enable(settings)) {
                    session.setSessionParameters(settings.build());
                }
                device.createCaptureSession(session);
            } else if (lens.physicalId != null && Build.VERSION.SDK_INT >= 28) {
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
        if (cameraDevice != device || leaveRangefinder()) {
            return;
        }
        if (lens.physicalId == null) {
            setStatus("Couldn't start the camera.");
            return;
        }
        Log.e(TAG, "Phone refused to lock onto lens " + lens.physicalId);
        lensLockRefused = true;
        lens = new Lens(null, 1f, 1f, 0f, 0f, null);
        closeCamera();
        tryOpenCamera();
        setStatus("This phone won't lock onto a lens.");
    }

    /** The laser grid comes and goes with the readout. The camera has to start
     * over for it, so that waits if something else is using the camera. */
    private void updateLaserGrid() {
        boolean on = wantsLaserGrid();
        laserGrid.setVisibility(on ? View.VISIBLE : View.GONE);
        if (on != laserGridOn && Build.VERSION.SDK_INT >= 29 && !recording && !captureInProgress && !lensSwitching
                && cameraDevice != null && captureSession != null) {
            laserGridOn = on;
            laserGrid.clear();
            lensSwitching = true;
            captureSession = null;
            createSession();
        }
    }

    private boolean wantsLaserGrid() {
        return powerReadout.getVisibility() == View.VISIBLE && rangefinderWide == null;
    }

    // -------------------------------------------------------- Rangefinder --

    /** It takes two lenses that can be used by themselves. */
    private boolean canRangefind() {
        return Build.VERSION.SDK_INT >= 28 && lenses.size() >= 2 && lenses.get(0).physicalId != null;
    }

    private Lens nextWider() {
        return lenses.get(lenses.indexOf(lens) - 1);
    }

    /** The camera has to start over for this. False if it's busy. */
    private boolean switchRangefinder(boolean on) {
        if (recording || captureInProgress || lensSwitching || cameraDevice == null || captureSession == null
                || on && !canRangefind()) {
            return false;
        }
        lensSwitching = true;
        captureSession = null;
        if (on && lens == lenses.get(0)) {
            currentZoom = 1f;
            useLens(lenses.get(1));
        }
        rangefinderWide = on ? nextWider() : null;
        showRangefinder();
        updateLensUi();
        createSession();
        if (on && !rangefinder.knowsPositions()) {
            showBriefly(R.string.rangefinder_no_positions);
        }
        return true;
    }

    private void updateReadoutButtons() {
        readoutButtons.setVisibility(rangefinderWide != null && powerReadout.getVisibility() == View.VISIBLE
                ? View.VISIBLE : View.GONE);
    }

    private void showRangefinder() {
        updateReadoutButtons();
        if (rangefinderWide == null) {
            phoneTurn.stop();
        }
        rangefinder.clear();
        rangefinder.setVisibility(rangefinderWide != null ? View.VISIBLE : View.GONE);
        laserGridOn = Build.VERSION.SDK_INT >= 29 && wantsLaserGrid();
        laserGrid.clear();
        laserGrid.setVisibility(laserGridOn ? View.VISIBLE : View.GONE);
    }

    private void prepareRangefinder(Lens wide) {
        ImageReader reader = patchReaders.get(wide);
        if (reader == null) {
            StreamConfigurationMap map = wide.optics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size[] sizes = map != null ? map.getOutputSizes(android.graphics.ImageFormat.YUV_420_888) : null;
            // Only a small part of it ends up in the patch, so it has to be big.
            Size size = sizes == null || sizes.length == 0 ? previewSizeCache
                    : chooseSizeUnderLongEdge(sizes, previewSizeCache, PATCH_LONG_EDGE);
            reader = ImageReader.newInstance(size.getWidth(), size.getHeight(),
                    android.graphics.ImageFormat.YUV_420_888, 4);
            reader.setOnImageAvailableListener(this::onWideFrame, bgHandler);
            patchReaders.put(wide, reader);
        }
        wideReader = reader;
        float[] aim = loadAim(lens, wide);
        rangefinder.setLenses(lens.optics, previewSizeCache, wide.optics,
                new Size(reader.getWidth(), reader.getHeight()), aim[0], aim[1]);
        Integer clock = lens.optics.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
        sharedClock = clock != null && clock == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME;
        phoneTurn.start(bgHandler);
        alignRequested = false;
        swayTestRequested = false;
        fitNote = "";
        mainFocusActual = currentFocusDistance;
        wideFocusActual = Math.min(currentFocusDistance, wide.minFocusDistance);
        mainZoomActual = 1f;
        wideZoomActual = 1f;
        rangefinderWorks = false;
        rangefinderOffset = "";
        bgHandler.post(this::dropWaitingFrames);
    }

    /** If running two lenses fails, goes back to the normal view and starts the
     * camera again. False if the rangefinder wasn't on. */
    private boolean leaveRangefinder() {
        if (rangefinderWide == null) {
            return false;
        }
        Log.e(TAG, "Rangefinder failed with lens " + lens.physicalId);
        stopRecording();
        if (captureInProgress) {
            finishCapture();
        }
        rangefinderWide = null;
        currentFilter = Filters.NORMAL;
        showRangefinder();
        closeCamera();
        if (bgHandler != null) {
            tryOpenCamera();
            showBriefly(R.string.rangefinder_failed);
        }
        return true;
    }

    /** Camera thread. */
    private void onWideFrame(ImageReader reader) {
        showPair(true);
        Image image = reader.acquireLatestImage();
        if (image == null) {
            return;
        }
        if (rangefinderWide == null || reader != wideReader) {
            image.close(); // From before the lens was changed.
            return;
        }
        if (waitingWide != null) {
            waitingWide.close();
        }
        waitingWide = image;
        showPair(false);
    }

    /** Shows both lenses' frames together, so that moving the phone doesn't pull
     * the two images apart. Waits for where the lenses were, unless it has to be
     * now because the next frame is here. Camera thread. */
    private void showPair(boolean now) {
        if (waitingMain == null || waitingWide == null) {
            return;
        }
        long ahead, taken;
        try {
            taken = waitingMain.getTimestamp();
            ahead = taken - waitingWide.getTimestamp();
        } catch (IllegalStateException e) {
            dropWaitingFrames(); // The camera was closed in the meantime.
            return;
        }
        if (Math.abs(ahead) <= SAME_MOMENT_NANOS) {
            LensSway.Moment found = momentAt(taken);
            if (found == null && !now) {
                return;
            }
            if (found != null) {
                moment = found;
            }
            momentOnTime = found != null;
            steady();
            Image main = waitingMain, wide = waitingWide;
            waitingMain = null;
            waitingWide = null;
            try {
                showFrame(main, wide);
            } finally {
                wide.close();
            }
        } else if (ahead > 0) {
            waitingWide.close();
            waitingWide = null;
        } else {
            waitingMain.close();
            waitingMain = null;
        }
    }

    private LensSway.Moment momentAt(long time) {
        for (int i = moments.size() - 1; i >= 0; i--) {
            if (Math.abs(moments.keyAt(i) - time) <= SAME_FRAME_NANOS) {
                return moments.valueAt(i);
            }
        }
        return null;
    }

    /** Moves the patch to make up for what stabilization did to both pictures,
     * and for how far the phone turned between them. Camera thread. */
    private void steady() {
        Lens wide = rangefinderWide;
        LensSway.Moment m = moment;
        double[] sway = new double[2], lag = null;
        boolean known = true;
        if (m != null && wide != null) {
            double[] ofMain = m.main == null ? new double[2] : LensSway.effect(lens.physicalId, m.main);
            double[] ofWide = m.wide == null ? new double[2] : LensSway.effect(wide.physicalId, m.wide);
            known = ofMain != null && ofWide != null;
            if (known) { // Correcting only one of them could make it worse.
                sway[0] = ofMain[0] - ofWide[0];
                sway[1] = ofMain[1] - ofWide[1];
            }
            lag = sharedClock && momentOnTime && m.mainAt != 0 && m.wideAt != 0
                    ? phoneTurn.between(m.mainAt, m.wideAt) : null;
        }
        int correct = correction;
        boolean timing = correct == CORRECT_TIMING && lag != null;
        swayNow = timing ? new double[]{sway[0] + lag[0], sway[1] + lag[1]} : sway;
        rangefinder.setSway(correct == CORRECT_NOTHING ? 0 : swayNow[0], correct == CORRECT_NOTHING ? 0 : swayNow[1]);
        if (powerReadout.isShown()) {
            swayNote = (known ? String.format(java.util.Locale.US, (correct != CORRECT_NOTHING ? "corrected by" : "NOT corrected, would be")
                            + " %.2f\u00b0, %.2f\u00b0",
                    Math.toDegrees(sway[0]), Math.toDegrees(sway[1])) : "lens movement unknown")
                    + (correct != CORRECT_TIMING ? "" : lag == null ? ", timing unknown"
                    : String.format(java.util.Locale.US, ", timing %.2f\u00b0, %.2f\u00b0 (%.1f ms)",
                    Math.toDegrees(lag[0]), Math.toDegrees(lag[1]), (m.wideAt - m.mainAt) / 1e6))
                    + (momentOnTime ? "" : " (late)");
        }
        if (swayNeeded != null && m != null) {
            swayLog.append("steady ").append(momentOnTime)
                    .append(" main ").append(java.util.Arrays.toString(m.main))
                    .append(" patch ").append(java.util.Arrays.toString(m.wide))
                    .append(" sway ").append(java.util.Arrays.toString(sway))
                    .append(" timing ").append(java.util.Arrays.toString(lag)).append(" setting ").append(correct).append('\n');
        }
    }

    private void dropWaitingFrames() {
        moments.clear();
        moment = null;
        swayNeeded = null;
        if (waitingMain != null) {
            waitingMain.close();
            waitingMain = null;
        }
        if (waitingWide != null) {
            waitingWide.close();
            waitingWide = null;
        }
    }

    /** Part of the wide lens's frame with the same curves as the preview. */
    private Bitmap convertWide(Image image, Rect area) {
        int width = area.width(), height = area.height();
        if (wideBitmaps[0] == null || wideBitmaps[0].getWidth() != width || wideBitmaps[0].getHeight() != height) {
            widePixels = new int[width * height];
            for (int i = 0; i < wideBitmaps.length; i++) {
                wideBitmaps[i] = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            }
        }
        runFilter(image, area, 1f, widePixels, 0f, null);
        Bitmap bitmap = wideBitmaps[nextPreviewBitmap];
        bitmap.setPixels(widePixels, 0, width, 0, 0, width, height);
        return bitmap;
    }

    /** Takes note of what both lenses are really doing. Camera thread. */
    private void readRangefinder(TotalCaptureResult total) {
        Lens wide = rangefinderWide;
        if (wide == null || Build.VERSION.SDK_INT < 28) {
            return;
        }
        CaptureResult mainResult = total.getPhysicalCameraResults().get(lens.physicalId);
        CaptureResult wideResult = total.getPhysicalCameraResults().get(wide.physicalId);
        Float mainFocus = mainResult == null ? null : mainResult.get(CaptureResult.LENS_FOCUS_DISTANCE);
        Float wideFocus = wideResult == null ? null : wideResult.get(CaptureResult.LENS_FOCUS_DISTANCE);
        Float wideZoom = wideResult == null || Build.VERSION.SDK_INT < 30 ? null
                : wideResult.get(CaptureResult.CONTROL_ZOOM_RATIO);
        Long taken = total.get(CaptureResult.SENSOR_TIMESTAMP);
        if (swayNeeded != null) {
            swayLog.append("result ").append(taken).append("\n main ").append(LensSway.raw(mainResult))
                    .append("\n patch ").append(LensSway.raw(wideResult)).append('\n');
        }
        if (taken != null) {
            moments.put(taken, new LensSway.Moment(mainResult, wideResult));
            while (moments.size() > 8) {
                moments.removeAt(0);
            }
        }
        mainFocusActual = mainFocus != null ? mainFocus : currentFocusDistance;
        wideFocusActual = wideFocus != null ? wideFocus : Math.min(currentFocusDistance, wide.minFocusDistance);
        Float mainZoom = mainResult == null || Build.VERSION.SDK_INT < 30 ? null
                : mainResult.get(CaptureResult.CONTROL_ZOOM_RATIO);
        mainZoomActual = mainZoom != null ? mainZoom : 1f;
        wideZoomActual = wideZoom != null ? wideZoom : 1f;
        if (powerReadout.isShown()) {
            rangefinderLive = "now: main " + live(mainResult) + ", patch " + live(wideResult);
        }
        showPair(false);
    }

    /** Stabilization, and where the lens says its center is right now. */
    private static String live(CaptureResult result) {
        if (result == null) {
            return "?";
        }
        Integer stabilizing = result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE);
        float[] k = Build.VERSION.SDK_INT >= 28 ? result.get(CaptureResult.LENS_INTRINSIC_CALIBRATION) : null;
        return (stabilizing == null ? "OIS ?" : stabilizing == 0 ? "OIS off" : "OIS on")
                + (k == null || k.length < 4 ? "" : String.format(java.util.Locale.US, " f %.0f at %.0f,%.0f",
                k[0], k[2], k[3]))
                + positionText(LensSway.read(result));
    }

    private static String positionText(double[] position) {
        return position == null ? ", no position"
                : String.format(java.util.Locale.US, ", position %.0f,%.0f", position[0], position[1]);
    }

    /** Each lens steadies itself, which moves their pictures apart. The patch
     * is corrected for that in steady(). */
    private static void setStabilization(CaptureRequest.Builder builder) {
        builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
    }

    /** Which way the two lenses point is saved for each pair of them. */
    private static String aimKey(Lens main, Lens wide) {
        return main.physicalId + "-" + wide.physicalId;
    }

    private float[] loadAim(Lens main, Lens wide) {
        android.content.SharedPreferences saved = getSharedPreferences("rangefinder", MODE_PRIVATE);
        String key = aimKey(main, wide);
        float[] usual = measuredAim(key);
        return new float[]{saved.getFloat("aim" + key + "x", usual[0]), saved.getFloat("aim" + key + "y", usual[1])};
    }

    /** Measured by lining up something about 1 m away on one Pixel 10 Pro XL,
     * and still good at a distance. Another one may differ, and other phones
     * start from 0. */
    private static float[] measuredAim(String key) {
        if (Build.MODEL.equals("Pixel 10 Pro XL")) {
            if (key.equals("2-3")) {
                return new float[]{-0.01413f, 0.00353f}; // Main with wide.
            }
            if (key.equals("4-2")) {
                return new float[]{0.00079f, -0.01893f}; // Telephoto with main.
            }
        }
        return new float[]{0f, 0f};
    }

    /** What's saved for every pair, for the readout. */
    private String describeAims() {
        StringBuilder text = new StringBuilder();
        List<Lens> all = lenses;
        for (int i = 1; i < all.size(); i++) {
            float[] aim = loadAim(all.get(i), all.get(i - 1));
            // The frame's right is the phone's bottom, and its bottom is the
            // phone's left. A lens that points up sees everything lower.
            text.append(String.format(java.util.Locale.US,
                    "\n%s with %s: patch lens points %.2f\u00b0 %s, %.2f\u00b0 %s (%.5f, %.5f)",
                    formatZoomLabel(all.get(i).ratio), formatZoomLabel(all.get(i - 1).ratio),
                    Math.toDegrees(Math.atan(Math.abs(aim[1]))), aim[1] < 0 ? "left" : "right",
                    Math.toDegrees(Math.atan(Math.abs(aim[0]))), aim[0] < 0 ? "down" : "up", aim[0], aim[1]));
        }
        return text.toString();
    }

    private void saveAim(double x, double y) {
        String key = aimKey(lens, rangefinderWide);
        getSharedPreferences("rangefinder", MODE_PRIVATE).edit()
                .putFloat("aim" + key + "x", (float) x).putFloat("aim" + key + "y", (float) y).apply();
    }

    /** Only with the readout on, so that a stray touch can't spoil it. */
    private boolean canAlign() {
        return rangefinderWide != null && captureSession != null && powerReadout.getVisibility() == View.VISIBLE;
    }

    /** Tapping lines the patch up with what's in focus. */
    private void alignRangefinder() {
        if (canAlign()) {
            alignRequested = true;
        }
    }

    private void resetAlignment() {
        if (canAlign()) {
            String key = aimKey(lens, rangefinderWide);
            getSharedPreferences("rangefinder", MODE_PRIVATE).edit().remove("aim" + key + "x").remove("aim" + key + "y").apply();
            float[] aim = loadAim(lens, rangefinderWide);
            rangefinder.setAim(aim[0], aim[1]);
            fitNote = "";
            showBriefly(R.string.rangefinder_reset);
        }
    }

    /** Does what was asked for by tapping or with the test button, and measures
     * how far off the patch is once a second while the readout is up. Camera thread. */
    private void measureRangefinder(Image main, Rect wideArea, float mainZoom) {
        if (swayTestRequested) {
            swayTestRequested = false;
            startSwayTest();
        }
        if (swayNeeded != null) {
            alignRequested = false;
            continueSwayTest(main, wideArea, mainZoom);
            return;
        }
        if (alignRequested) {
            alignRequested = false;
            double[] aim = rangefinder.aimFor(compareLenses(main, wideArea, mainZoom), mainFocusActual, mainZoom);
            double[] sway = swayNow;
            alignOnce(aim == null ? null : new double[]{aim[0] - sway[0], aim[1] - sway[1]});
        }
        long now = System.nanoTime();
        if (!powerReadout.isShown() || now - measuredNanos < 1_000_000_000L) {
            return;
        }
        measuredNanos = now;
        rangefinderOffset = rangefinder.measure(previewPixels, main.getWidth(), main.getHeight(),
                widePixels, wideArea, rotationDegrees,
                mainFocusActual, mainZoom, wideFocusActual, wideZoomActual);
    }

    private Rangefinder.Offset compareLenses(Image main, Rect wideArea, float mainZoom) {
        return rangefinder.compare(previewPixels, main.getWidth(), main.getHeight(),
                widePixels, wideArea, rotationDegrees,
                mainFocusActual, mainZoom, wideFocusActual, wideZoomActual);
    }

    /** Null if there was no clear match. */
    private void alignOnce(double[] aim) {
        CameraCaptureSession session = captureSession;
        runOnUiThread(() -> {
            if (session == null || captureSession != session || rangefinderWide == null) {
                return;
            }
            if (aim == null) {
                showBriefly(R.string.rangefinder_no_match);
            } else {
                rangefinder.setAim(aim[0], aim[1]);
                saveAim(aim[0], aim[1]);
                showBriefly(R.string.rangefinder_aligned);
            }
        });
    }

    /** Watches for ten seconds how far the two pictures drift apart, and how much
     * of that is left after correcting it. Changes nothing. */
    private void startSwayTest() {
        Lens wide = rangefinderWide;
        if (wide == null) {
            return;
        }
        swayNeeded = new ArrayList<>();
        swayLeft = new ArrayList<>();
        swayLog = new StringBuilder("sixpaws stabilizer test, main lens " + lens.physicalId + ", patch lens "
                + wide.physicalId + ", " + Build.MODEL + "\n");
        swayTestStarted = System.nanoTime();
        swaySecondsShown = -1;
    }

    private void continueSwayTest(Image main, Rect wideArea, float mainZoom) {
        Rangefinder.Offset offset = compareLenses(main, wideArea, mainZoom);
        double[] needed = rangefinder.aimFor(offset, mainFocusActual, mainZoom);
        double[] sway = swayNow;
        swayLog.append("frame ").append(main.getTimestamp())
                .append(" offset ").append(offset.x).append(' ').append(offset.y)
                .append(" match ").append(offset.match).append(" doubtful ").append(offset.doubtful)
                .append(" zoom ").append(mainZoom)
                .append(" aim ").append(java.util.Arrays.toString(needed)).append('\n');
        if (needed != null && momentOnTime) {
            swayNeeded.add(needed);
            swayLeft.add(new double[]{needed[0] - sway[0], needed[1] - sway[1]});
        }
        long left = SWAY_TEST_NANOS - (System.nanoTime() - swayTestStarted);
        long secondsLeft = (left + 999_999_999L) / 1_000_000_000L;
        if (left <= 0) {
            finishSwayTest();
        } else if (secondsLeft != swaySecondsShown) {
            swaySecondsShown = secondsLeft;
            String message = getString(R.string.rangefinder_sway, secondsLeft);
            runOnUiThread(() -> showBriefly(message));
        }
    }

    private void finishSwayTest() {
        int matches = swayNeeded.size();
        String result = matches < 20 ? getString(R.string.rangefinder_no_sway)
                : getString(R.string.rangefinder_sway_done, drift(swayNeeded), drift(swayLeft));
        swayNeeded = null;
        boolean saved = saveLog("sixpaws_sway_", swayLog.append(result).append('\n').toString());
        runOnUiThread(() -> {
            fitNote = "\n" + result + " (" + matches + " matches" + (saved ? ")" : ", data not saved)");
            showBriefly(result);
        });
    }

    /** How far these typically are from their middle, in degrees. Medians, so
     * that a few frames matched wrongly don't count. */
    private static double drift(List<double[]> aims) {
        int count = aims.size();
        double[] x = new double[count], y = new double[count], away = new double[count];
        for (int i = 0; i < count; i++) {
            x[i] = aims.get(i)[0];
            y[i] = aims.get(i)[1];
        }
        java.util.Arrays.sort(x);
        java.util.Arrays.sort(y);
        for (int i = 0; i < count; i++) {
            away[i] = Math.hypot(aims.get(i)[0] - x[count / 2], aims.get(i)[1] - y[count / 2]);
        }
        java.util.Arrays.sort(away);
        return Math.toDegrees(away[count / 2]);
    }

    /** Into the phone's Downloads folder, to look at later. */
    private boolean saveLog(String name, String text) {
        if (Build.VERSION.SDK_INT < 29) {
            return false;
        }
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name + System.currentTimeMillis() + ".txt");
        values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        try {
            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                return false;
            }
            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                out.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            return true;
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "Couldn't save the sway test", e);
            return false;
        }
    }

    /** The few lines worth reading on screen. The rest is in the log. */
    private String rangefinderSummary() {
        Lens l = lens, wide = rangefinderWide;
        if (wide == null) {
            return null;
        }
        float[] aim = loadAim(l, wide);
        String text = formatZoomLabel(l.ratio) + ": " + swayNote
                + "\npatch should move " + rangefinderOffset
                + String.format(java.util.Locale.US, "\naim %.5f, %.5f", aim[0], aim[1]) + fitNote;
        return text;
    }

    private String describeRangefinder() {
        return rangefinderWide == null ? "" : String.format(java.util.Locale.US,
                "\n%s\npatch focus %s, zoom %.2f, cameras say %.2f and %.2f\npatch should move %s\n%s%s",
                rangefinder.describe(mainFocusActual, mainZoomActual * currentZoom),
                centimeters(wideFocusActual), currentZoom, mainZoomActual, wideZoomActual, rangefinderOffset, rangefinderLive, "\nsway " + swayNote + fitNote + describeAims());
    }

    private void startRepeatingPreview(CameraCaptureSession started) {
        ImageReader reader = previewReader;
        if (reader == null) {
            return;
        }
        try {
            CaptureRequest.Builder builder = newRequest(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface());
            started.setRepeatingRequest(builder.build(), focusReporter, bgHandler);
            // Only now, so that focus and zoom can't be set on a request for other lenses.
            previewBuilder = builder;
            captureSession = started;
            if (rangefinderWide != null) {
                previewView.postDelayed(() -> {
                    if (captureSession == started && !rangefinderWorks) {
                        leaveRangefinder();
                    }
                }, RANGEFINDER_GIVE_UP_MS);
            }
            runOnUiThread(() -> {
                torchSlider.setMax(Math.max(1, maxTorchLevel - 1));
                torchSlider.setProgress(Math.max(0, torchLevel - 1));
                torchSlider.setVisibility(torchStrengthSupported ? View.INVISIBLE : View.GONE);
                updateTorchUi();
                updateFocusSlider();
                updateLensUi();
            });
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.e(TAG, "Couldn't start the live preview", e);
            runOnUiThread(() -> {
                if (!leaveRangefinder()) {
                    setStatus("Couldn't start the live preview.");
                }
            });
        }
    }

    private void closeCamera() {
        lensSwitching = false;
        phoneTurn.stop();
        if (captureSession != null) {
            captureSession.close();
            captureSession = null;
        }
        if (cameraDevice != null) {
            cameraDevice.close();
            cameraDevice = null;
        }
        List<ImageReader> readers = new ArrayList<>(patchReaders.values());
        patchReaders.clear();
        if (previewReader != null) {
            readers.add(previewReader);
            previewReader = null;
        }
        if (stillReader != null) {
            readers.add(stillReader);
            stillReader = null;
        }
        Runnable close = () -> {
            dropWaitingFrames();
            for (ImageReader reader : readers) {
                reader.close();
            }
        };
        // On the camera thread, so that none is closed while a frame is being read.
        if (bgHandler == null || !bgHandler.post(close)) {
            close.run();
        }
        wideReader = null;
    }

    /** Width / height of the part of the picture that's kept, or 0 for all of it. */
    private float cropAspect() {
        return fullSurface || previewView.getHeight() == 0
                ? 0f : previewView.getWidth() / (float) previewView.getHeight();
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
            captureSession.setRepeatingRequest(previewBuilder.build(), focusReporter, bgHandler);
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
        sendFocus();
    }

    private void sendFocus() {
        if (previewBuilder == null || captureSession == null) {
            return;
        }
        try {
            setFocus(previewBuilder);
            captureSession.setRepeatingRequest(previewBuilder.build(), focusReporter, bgHandler);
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

    // ------------------------------------------------------------- Banana --

    /** Where the banana goes in a frame cropped to aspect, or null if there
     * isn't one. Runs for every frame, so it follows zoom, focus and lens. */
    private Banana.Placement placeBanana(float aspect) {
        float meter = bananaOn ? framePixelsPerMeter() : 0f;
        float viewWidth = previewView.getWidth(), viewHeight = previewView.getHeight();
        if (meter <= 0f || viewWidth <= 0f || viewHeight <= 0f) {
            return null;
        }
        boolean sideways = rotationDegrees % 180 != 0;
        RectF picture = Banana.picture(
                sideways ? previewSizeCache.getHeight() : previewSizeCache.getWidth(),
                sideways ? previewSizeCache.getWidth() : previewSizeCache.getHeight(), aspect);
        // The picture's size on screen, to keep the banana clear of its button.
        float scale = Math.min(viewWidth / picture.width(), viewHeight / picture.height());
        float width = picture.width() * scale;
        float density = getResources().getDisplayMetrics().density;
        float button = BANANA_CORNER_DP * density
                - Math.max((viewWidth - width) / 2f, (viewHeight - picture.height() * scale) / 2f);
        return banana.place(meter / picture.width(), 2 * BANANA_MARGIN_DP * density / width, button / width);
    }

    /** At most four characters, to fit under the banana button. */
    private static String shortDistance(float meters) {
        if (meters < 0.995f) {
            return Math.round(meters * 100f) + "cm";
        }
        return meters < 9.95f ? String.format(java.util.Locale.US, "%.1fm", meters) : Math.round(meters) + "m";
    }

    /** Shows how far away the banana is: the focus distance, up to where it
     * stops. Marked ~ if the lens doesn't know its distances well. */
    private void updateBananaNote() {
        String note = "";
        if (bananaOn && lens.optics != null) {
            Integer calibration = lens.optics.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION);
            boolean guess = calibration == null
                    || calibration == CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED;
            float diopters = bananaDiopters();
            note = diopters <= 0f ? "?" : (guess ? "~" : "") + shortDistance(1f / diopters);
        }
        if (!note.contentEquals(bananaNote.getText())) {
            bananaNote.setText(note);
            bananaNote.setVisibility(note.isEmpty() ? View.GONE : View.VISIBLE);
        }
    }

    /** Tells the readout what the lens says it's really doing, to check the
     * banana's size against. */
    private final CameraCaptureSession.CaptureCallback focusReporter = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureCompleted(CameraCaptureSession session, CaptureRequest request,
                                       TotalCaptureResult total) {
            readRangefinder(total);
            Lens l = lens;
            if (!powerReadout.isShown() || l.optics == null) {
                return;
            }
            showLaserGrid(total);
            CaptureResult result = total;
            if (l.physicalId != null && Build.VERSION.SDK_INT >= 28) {
                CaptureResult own = total.getPhysicalCameraResults().get(l.physicalId);
                result = own != null ? own : total;
            }
            Float actual = result.get(CaptureResult.LENS_FOCUS_DISTANCE);
            Integer calibration = l.optics.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION);
            float[] focalLengths = l.optics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            SizeF sensor = l.optics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            Size allPixels = l.optics.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
            float[] intrinsics = Build.VERSION.SDK_INT >= 28
                    ? result.get(CaptureResult.LENS_INTRINSIC_CALIBRATION) : null;
            // The lens to sensor distance the phone works with, in mm.
            String effective = intrinsics == null || sensor == null || allPixels == null ? "?"
                    : String.format(java.util.Locale.US, "%.2f", intrinsics[0] * sensor.getWidth() / allPixels.getWidth());
            powerReadout.showInstead(rangefinderWide == null ? null : rangefinderSummary());
            powerReadout.setFocus(String.format(java.util.Locale.US,
                    "focus %s asked, %s actual, %s\nsharp from %s to %s\nf %.2f mm, effective %s mm",
                    centimeters(currentFocusDistance), actual == null ? "?" : centimeters(actual),
                    calibration == null ? "no calibration info" : calibration == 0 ? "uncalibrated"
                            : calibration == 1 ? "approximate" : "calibrated",
                    centimeters(currentFocusDistance + sharpDiopters()),
                    centimeters(currentFocusDistance - sharpDiopters()),
                    focalLengths == null ? 0f : focalLengths[0], effective) + describeRangefinder());
        }
    };

    /** Camera thread. */
    private void showLaserGrid(TotalCaptureResult total) {
        float[] distances = laserGridOn && Build.VERSION.SDK_INT >= 29 ? LaserGrid.read(total) : null;
        float focal = focalMeters();
        float pixel = framePixelMeters();
        if (distances == null || focal <= 0f || pixel <= 0f) {
            return;
        }
        // Focusing closer moves the lens away from the sensor, which narrows the view.
        float focalPixels = focal / (1f - focal * currentFocusDistance) / pixel;
        runOnUiThread(() -> laserGrid.show(distances, focalPixels));
    }

    private static String centimeters(float diopters) {
        return diopters <= 0f ? "infinity" : String.format(java.util.Locale.US, "%.1f cm", 100f / diopters);
    }

    /** How many preview pixels something a meter long covers at the banana's
     * distance, or 0 if that's infinitely far or unknown. */
    private float framePixelsPerMeter() {
        float focal = focalMeters();
        float pixel = framePixelMeters();
        float diopters = bananaDiopters();
        if (focal <= 0f || pixel <= 0f || diopters <= 0f) {
            return 0f;
        }
        // Thin lens: size on the sensor over real size = f / (distance - f).
        return focal * diopters / (1f - focal * diopters) / pixel;
    }

    /** The focus distance, but no farther than the point that's still sharp
     * when focused at infinity. That point is sharp at every setting beyond it,
     * so a banana there always belongs in the picture. In diopters, 0 if unknown. */
    private float bananaDiopters() {
        return manualFocusSupported ? Math.max(currentFocusDistance, sharpDiopters()) : 0f;
    }

    /** How far from the focus distance things still look sharp, in diopters
     * either way: 1 / the hyperfocal distance. Sharp means a point blurs to no
     * more than one preview pixel. 0 if unknown. */
    private float sharpDiopters() {
        float focal = focalMeters();
        float pixel = framePixelMeters();
        float[] apertures = lens.optics == null ? null
                : lens.optics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
        if (focal <= 0f || pixel <= 0f || apertures == null || apertures.length == 0 || apertures[0] <= 0f) {
            return 0f;
        }
        return 1f / (focal * focal / (apertures[0] * pixel) + focal);
    }

    private float focalMeters() {
        float[] focalLengths = lens.optics == null ? null
                : lens.optics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        return focalLengths == null || focalLengths.length == 0 ? 0f : focalLengths[0] / 1000f;
    }

    /** How much of the sensor one preview pixel covers, or 0 if unknown. */
    private float framePixelMeters() {
        CameraCharacteristics c = lens.optics;
        if (c == null) {
            return 0f;
        }
        SizeF sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        Size allPixels = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        Rect usedPixels = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (sensor == null || allPixels == null || usedPixels == null) {
            return 0f;
        }
        // The preview is the biggest part of the sensor with its shape, less
        // whatever digital zoom crops away.
        float sensorPixel = sensor.getWidth() / 1000f / allPixels.getWidth();
        float sensorPixelsPerFramePixel = Math.min(
                usedPixels.width() / (float) previewSizeCache.getWidth(),
                usedPixels.height() / (float) previewSizeCache.getHeight());
        float zoom = zoomRatioSupported && lens.physicalId == null ? effectiveZoomRatio() : currentZoom;
        return sensorPixel * sensorPixelsPerFramePixel / zoom;
    }

    // --------------------------------------------------------- Flashlight --

    private void applyTorch() {
        if (previewBuilder == null || captureSession == null) {
            runOnUiThread(this::updateTorchUi);
            return;
        }
        try {
            setTorch(previewBuilder);
            captureSession.setRepeatingRequest(previewBuilder.build(), focusReporter, bgHandler);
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
        showPair(true);
        Image image = reader.acquireLatestImage();
        if (image == null) {
            return;
        }
        if (rangefinderWide == null) {
            showFrame(image, null);
            return;
        }
        if (waitingMain != null) {
            waitingMain.close();
        }
        waitingMain = image;
        showPair(false);
    }

    /** Filters a frame, puts it on screen and closes it. The wide lens's frame
     * is for the rangefinder, or null. */
    private void showFrame(Image image, Image wideImage) {
        try {
            if (previewFrameWaiting) {
                return; // The screen is behind, so this one would never be seen.
            }
            long start = System.nanoTime();
            int width = image.getWidth();
            int height = image.getHeight();
            if (previewPixels.length != width * height) {
                previewPixels = new int[width * height];
                for (int i = 0; i < previewBitmaps.length; i++) {
                    previewBitmaps[i] = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                }
            }
            // Pinching may change it before this frame is on screen.
            float appZoom = wideImage != null ? currentZoom : 1f;
            float mainZoom = mainZoomActual * appZoom;
            float aspect = cropAspect();
            bananaPlacement = placeBanana(aspect);
            runFilter(image, null, appZoom, previewPixels, aspect, bananaPlacement);
            nextPreviewBitmap = (nextPreviewBitmap + 1) % previewBitmaps.length;
            Bitmap bitmap = previewBitmaps[nextPreviewBitmap];
            bitmap.setPixels(previewPixels, 0, width, 0, 0, width, height);
            Rect wideArea = wideImage == null ? null
                    : rangefinder.wideArea(mainFocusActual, mainZoom, wideFocusActual, wideZoomActual);
            if (wideArea != null && !new Rect(0, 0, wideImage.getWidth(), wideImage.getHeight()).contains(wideArea)) {
                wideArea = null; // The lens was just changed.
            }
            Bitmap wideBitmap = wideArea != null ? convertWide(wideImage, wideArea) : null;
            if (wideArea != null) {
                measureRangefinder(image, wideArea, mainZoom);
            } else if (wideImage != null && alignRequested) {
                alignRequested = false;
                runOnUiThread(() -> showBriefly(R.string.rangefinder_too_close));
            }
            Rangefinder.Patch patch = wideArea == null ? null
                    : rangefinder.place(wideBitmap, wideArea, mainFocusActual, mainZoom, wideFocusActual, wideZoomActual);
            powerReadout.countFrame(System.nanoTime() - start);
            previewFrameWaiting = true;
            runOnUiThread(() -> {
                previewView.setFrame(bitmap, rotationDegrees);
                if (wideImage != null) {
                    rangefinderWorks = true;
                }
                if (patch != null && rangefinderWide != null) {
                    rangefinder.show(patch);
                }
                updateBananaNote();
                updateRecordingLabel();
                previewFrameWaiting = false;
            });
            if (recorder != null) {
                try {
                    recorder.add(bitmap, patch, image.getTimestamp());
                } catch (RuntimeException e) {
                    Log.e(TAG, "Recording failed", e);
                    finishRecording();
                }
            }
            if (pairPhotoRequested && wideImage != null) {
                pairPhotoRequested = false;
                savePairPhoto(bitmap, patch, aspect);
            }
        } finally {
            image.close();
        }
    }

    /** There's no photo stream next to the rangefinder's two, so its photos are
     * preview frames. Camera thread. */
    private void savePairPhoto(Bitmap frame, Rangefinder.Patch patch, float aspect) {
        Bitmap copy = frame.copy(Bitmap.Config.ARGB_8888, true);
        if (patch != null) {
            patch.draw(new Canvas(copy));
        }
        Bitmap photo = cropToAspect(rotateBitmap(copy, rotationDegrees), aspect);
        // After the camera has its frames back.
        bgHandler.post(() -> savePhoto(photo));
    }

    private void onStillFrame(ImageReader reader) {
        Image image = reader.acquireLatestImage();
        if (image == null) {
            runOnUiThread(this::finishCapture);
            return;
        }
        Bitmap finalBitmap;
        try {
            int[] filtered = new int[image.getWidth() * image.getHeight()];
            runFilter(image, null, 1f, filtered, stillCropAspect, stillBanana);
            Bitmap bitmap = Bitmap.createBitmap(filtered, image.getWidth(), image.getHeight(), Bitmap.Config.ARGB_8888);
            finalBitmap = cropToAspect(rotateBitmap(bitmap, rotationDegrees), stillCropAspect);
        } finally {
            image.close();
        }
        savePhoto(finalBitmap);
    }

    /** Fills pixels with the camera image, or just an area of it, banana and
     * all, zoomed and filtered. */
    private void runFilter(Image image, Rect area, float zoom, int[] pixels, float aspect, Banana.Placement placement) {
        int filterId = currentFilter;
        int width = area != null ? area.width() : image.getWidth();
        int height = area != null ? area.height() : image.getHeight();
        Image.Plane[] planes = image.getPlanes();
        Filters.yuvToArgb(planes[0].getBuffer(), planes[0].getRowStride(), planes[0].getPixelStride(),
                planes[1].getBuffer(), planes[2].getBuffer(),
                planes[1].getRowStride(), planes[1].getPixelStride(),
                area != null ? area.left : 0, area != null ? area.top : 0, width, height, pixels);
        if (zoom > 1f) {
            Filters.enlarge(pixels, width, height, zoom);
        }
        if (placement != null) {
            banana.drawInto(pixels, width, height, rotationDegrees, aspect, placement);
        }
        int[][] luts = curveEditorView.getCurves().lut;
        Filters.apply(filterId, pixels, width, height,
                filterIntensity[filterId], EDGE_FREQUENCY, luts[CurveEditorView.MASTER],
                luts[CurveEditorView.RED], luts[CurveEditorView.GREEN], luts[CurveEditorView.BLUE]);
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

    // ------------------------------------------------------------ Capture --

    private void capturePhoto() {
        if (recording || captureInProgress || cameraDevice == null || captureSession == null) {
            return;
        }
        captureInProgress = true;
        shutterButton.setEnabled(false);
        if (rangefinderWide != null) {
            pairPhotoRequested = true;
            return;
        }
        stillCropAspect = cropAspect();
        stillBanana = bananaPlacement;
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
        pairPhotoRequested = false;
        captureInProgress = false;
        shutterButton.setEnabled(true);
    }

    // ---------------------------------------------------------- Recording --

    private void startRecording() {
        if (recording || captureInProgress || captureSession == null || bgHandler == null) {
            return;
        }
        recording = true;
        shutterButton.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        ((GradientDrawable) shutterButton.getBackground()).setColor(Color.rgb(200, 30, 30));
        shutterButton.setContentDescription(getString(R.string.stop_recording_description));
        recordingLabel.setText("0:00");
        recordingLabel.setVisibility(View.VISIBLE);
        // The video can't change shape partway through.
        fullSurfaceToggle.setEnabled(false);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        float aspect = cropAspect();
        bgHandler.post(() -> {
            try {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Video.Media.DISPLAY_NAME, "sixpaws_" + System.currentTimeMillis() + ".mp4");
                values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/sixpaws");
                values.put(MediaStore.Video.Media.IS_PENDING, 1);
                recordingUri = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
                recordingFile = recordingUri == null ? null
                        : getContentResolver().openFileDescriptor(recordingUri, "rw");
                if (recordingFile == null) {
                    throw new IOException("Couldn't create the video file");
                }
                recorder = new VideoRecorder(recordingFile.getFileDescriptor(),
                        previewSizeCache.getWidth(), previewSizeCache.getHeight(), rotationDegrees, aspect);
            } catch (IOException | RuntimeException e) {
                Log.e(TAG, "Couldn't start recording", e);
                finishRecording();
            }
        });
    }

    private void stopRecording() {
        if (!recording || !shutterButton.isEnabled()) {
            return;
        }
        shutterButton.setEnabled(false);
        bgHandler.post(this::finishRecording);
    }

    /** Saves the video, or clears up if there isn't one. On the camera thread. */
    private void finishRecording() {
        VideoRecorder finished = recorder;
        Uri uri = recordingUri;
        recorder = null;
        recordingUri = null;
        boolean saved = finished != null && finished.finish();
        try {
            if (recordingFile != null) {
                recordingFile.close();
            }
            if (saved) {
                ContentValues done = new ContentValues();
                done.put(MediaStore.Video.Media.IS_PENDING, 0);
                getContentResolver().update(uri, done, null, null);
            } else if (uri != null) {
                getContentResolver().delete(uri, null, null);
            }
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "Couldn't save the video", e);
            saved = false;
        }
        recordingFile = null;
        boolean good = saved;
        runOnUiThread(() -> {
            if (!recording) {
                return; // It failed just as it was being stopped, and was already dealt with.
            }
            recording = false;
            shutterButton.setEnabled(true);
            ((GradientDrawable) shutterButton.getBackground()).setColor(Color.TRANSPARENT);
            shutterButton.setContentDescription(getString(R.string.shutter_description));
            recordingLabel.setVisibility(View.GONE);
            fullSurfaceToggle.setEnabled(true);
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (good) {
                showLast(uri, "video/mp4", finished.getPicture());
            } else {
                setStatus(getString(R.string.recording_failed));
            }
        });
    }

    private void updateRecordingLabel() {
        VideoRecorder current = recorder;
        if (current == null) {
            return;
        }
        long seconds = current.getMillis() / 1000;
        String text = String.format(java.util.Locale.US, "%d:%02d", seconds / 60, seconds % 60);
        if (!text.contentEquals(recordingLabel.getText())) {
            recordingLabel.setText(text);
        }
    }

    /** Puts the latest photo or video in the corner, to tap and open. */
    private void showLast(Uri uri, String type, Bitmap picture) {
        lastPhotoUri = uri;
        lastPhotoType = type;
        thumbnailView.setImageBitmap(Bitmap.createScaledBitmap(picture,
                thumbnailView.getWidth() > 0 ? thumbnailView.getWidth() : 128,
                thumbnailView.getHeight() > 0 ? thumbnailView.getHeight() : 128, true));
    }

    private void savePhoto(Bitmap bitmap) {
        String name = "sixpaws_" + System.currentTimeMillis();
        boolean saved = saveViaMediaStore(bitmap, name);
        final boolean finalSaved = saved;
        final Uri finalUri = lastInsertedUri;
        runOnUiThread(() -> {
            finishCapture();
            if (finalSaved) {
                showLast(finalUri, "image/jpeg", bitmap);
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
            intent.setDataAndType(lastPhotoUri, lastPhotoType);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(intent);
        } catch (android.content.ActivityNotFoundException | SecurityException e) {
            // No viewer available on this device; the album still has the photo.
        }
    }

    /** Looks up the most recent SixPaws photo or video directly from MediaStore
     * so the thumbnail and tap-to-open still work after the app restarts. */
    private void loadLastPhotoThumbnail() {
        bgHandler.post(() -> {
            long[] photo = newest(MediaStore.Images.Media.EXTERNAL_CONTENT_URI);
            // Thumbnails of videos need Android 10.
            long[] video = Build.VERSION.SDK_INT >= 29 ? newest(MediaStore.Video.Media.EXTERNAL_CONTENT_URI) : null;
            boolean isVideo = video != null && (photo == null || video[1] > photo[1]);
            if (!isVideo && photo == null) {
                return;
            }
            Uri uri = isVideo
                    ? ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, video[0])
                    : ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, photo[0]);
            Bitmap thumb = null;
            try {
                if (isVideo) {
                    thumb = getContentResolver().loadThumbnail(uri, new Size(512, 512), null);
                } else {
                    try (InputStream in = getContentResolver().openInputStream(uri)) {
                        thumb = in != null ? BitmapFactory.decodeStream(in) : null;
                    }
                }
            } catch (IOException | SecurityException ignored) {
                // The thumbnail simply stays empty.
            }
            Bitmap finalThumb = thumb;
            if (finalThumb != null) {
                runOnUiThread(() -> showLast(uri, isVideo ? "video/mp4" : "image/jpeg", finalThumb));
            }
        });
    }

    /** The id and date of the newest thing this app saved there, or null. */
    private long[] newest(Uri collection) {
        String[] columns = {MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_ADDED};
        try (Cursor cursor = getContentResolver().query(collection, columns,
                MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?",
                new String[]{Environment.DIRECTORY_PICTURES + "/sixpaws%"},
                MediaStore.MediaColumns.DATE_ADDED + " DESC")) {
            return cursor != null && cursor.moveToFirst()
                    ? new long[]{cursor.getLong(0), cursor.getLong(1)} : null;
        } catch (SecurityException e) {
            return null;
        }
    }
}
