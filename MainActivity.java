package app.procam;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.SurfaceTexture;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Size;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.GestureDetector;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.OrientationEventListener;
import android.view.ScaleGestureDetector;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.IntConsumer;

public class MainActivity extends Activity implements CameraEngine.Listener {
    private static final int REQ = 7;
    private static final int YELLOW = Color.rgb(255, 214, 10);

    private SharedPreferences sp;
    private CameraEngine eng;
    private final Handler h = new Handler(Looper.getMainLooper());

    private FrameLayout root, stage;
    private AspectTextureView tv;
    private OverlayView overlay;
    private LinearLayout topBar, bottomPanel, modeBar, zoomRow, proPanel, recActions, controls;
    private TextView bFlash, bTimer, bAspect, bGrid, bScene, bFx, bSet;
    private TextView recTime, countdown, zoomInfo, lockLabel, bSwitch, bPause, bSnap;
    private ImageView thumb;
    private ShutterButton shutter;
    private View flashView;
    private final TextView[] modeViews = new TextView[4];

    // Pro-панель
    private SeekBar sbEv, sbIso, sbShut, sbFocus;
    private TextView tEv, tIso, tShut, tFocus, tExpMode, tExpMode2, tFocMode, bWb;

    private OrientationEventListener oel;
    private SensorManager sm;
    private Sensor accel;
    private float gx, gy;
    private boolean permsOk = false, resumed = false;
    private int timerSec = 0;
    private boolean counting = false;
    private Runnable countdownRunnable;
    private Uri lastUri;
    private List<CameraEngine.CamInfo> cams = new ArrayList<>();
    private int insetTop = 0, insetBottom = 0;

    // =====================================================================
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        sp = getSharedPreferences("procam", MODE_PRIVATE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        buildUi();
        eng = new CameraEngine(this, tv, this);
        cams = eng.listCameras();
        String saved = sp.getString("cam", null);
        String chosen = null;
        for (CameraEngine.CamInfo c : cams) if (c.id.equals(saved)) chosen = c.id;
        if (chosen == null) {
            // основная задняя камера
            for (CameraEngine.CamInfo c : cams) {
                if (!c.front && "1×".equals(c.label)) {
                    chosen = c.id;
                    break;
                }
            }
        }
        if (chosen == null && !cams.isEmpty()) chosen = cams.get(0).id;
        eng.cameraId = chosen;
        loadPrefs();
        setupSensors();
        updateModeUi();
        updateTop();
        ensurePermissions();
        refreshThumb();
    }

    private void loadPrefs() {
        eng.mode = sp.getInt("mode", 0);
        eng.jpegQuality = new int[]{100, 95, 90, 85}[sp.getInt("jq", 0)];
        eng.rawEnabled = sp.getBoolean("raw", false);
        eng.burstCount = new int[]{1, 3, 5, 10}[sp.getInt("burst", 0)];
        eng.hevc = sp.getBoolean("hevc", true);
        eng.bitrateFactor = new float[]{1f, 0.7f, 0.45f}[sp.getInt("br", 0)];
        eng.micMode = sp.getInt("mic", 0);
        eng.stabilize = sp.getBoolean("stab", true);
        eng.timelapseRate = new double[]{0.2, 0.5, 1.0, 2.0}[sp.getInt("tl", 2)];
        eng.geotag = sp.getBoolean("geo", false);
        eng.videoFps = sp.getInt("fps", 30);
        timerSec = new int[]{0, 3, 5, 10}[sp.getInt("timer", 0)];
        overlay.gridMode = sp.getInt("grid", 0);
        overlay.showLevel = sp.getBoolean("level", true);
        loadCamPrefs();
    }

    private void loadCamPrefs() {
        if (eng.cameraId == null) return;
        eng.photoSizePref = sp.getString("ps_" + eng.cameraId, null);
        eng.videoSizePref = sp.getString("vs_" + eng.cameraId, null);
    }

    // =====================================================================
    //  Разрешения и жизненный цикл
    // =====================================================================
    private void ensurePermissions() {
        List<String> need = new ArrayList<>();
        for (String p : new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO,
                Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) need.add(p);
        }
        permsOk = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
        if (!need.isEmpty() && sp.getInt("asked", 0) < 2) {
            sp.edit().putInt("asked", sp.getInt("asked", 0) + 1).apply();
            requestPermissions(need.toArray(new String[0]), REQ);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        permsOk = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
        if (!permsOk) {
            toast("Без доступа к камере приложение работать не может. Разрешите его в настройках телефона.");
        } else if (resumed) {
            startCamera();
        }
    }

    private void startCamera() {
        if (!permsOk || eng == null) return;
        if (tv.isAvailable()) eng.open();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (oel != null && oel.canDetectOrientation()) oel.enable();
        if (sm != null && accel != null) sm.registerListener(sensorListener, accel, SensorManager.SENSOR_DELAY_UI);
        permsOk = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
        startCamera();
        refreshThumb();
    }

    @Override
    protected void onPause() {
        resumed = false;
        cancelCountdown();
        if (oel != null) oel.disable();
        if (sm != null) sm.unregisterListener(sensorListener);
        eng.close();
        super.onPause();
    }

    // =====================================================================
    //  Сенсоры
    // =====================================================================
    private void setupSensors() {
        sm = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        oel = new OrientationEventListener(this) {
            @Override
            public void onOrientationChanged(int o) {
                if (o == ORIENTATION_UNKNOWN) return;
                int dev = ((o + 45) / 90 * 90) % 360;
                if (dev != eng.deviceOrientation) {
                    eng.deviceOrientation = dev;
                    float rot = dev == 270 ? 90f : -dev;
                    for (View v : new View[]{thumb, bSwitch, bPause, bSnap}) {
                        if (v != null) v.animate().rotation(rot).setDuration(200).start();
                    }
                }
            }
        };
    }

    private final SensorEventListener sensorListener = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent e) {
            gx = gx * 0.85f + e.values[0] * 0.15f;
            gy = gy * 0.85f + e.values[1] * 0.15f;
            overlay.setRoll((float) Math.toDegrees(Math.atan2(gx, gy)));
        }

        @Override
        public void onAccuracyChanged(Sensor s, int a) {
        }
    };

    // =====================================================================
    //  Callback'и движка
    // =====================================================================
    @Override
    public void onReady() {
        buildZoomRow();
        setupPro();
        updateTop();
        updateModeUi();
    }

    @Override
    public void onMessage(String msg) {
        toast(msg);
    }

    @Override
    public void onShutter() {
        flashView.setAlpha(0.7f);
        flashView.animate().alpha(0f).setDuration(180).start();
    }

    @Override
    public void onPhotoSaved(Uri uri) {
        lastUri = uri;
        loadThumb(uri);
    }

    @Override
    public void onVideoSaved(Uri uri) {
        lastUri = uri;
        loadThumb(uri);
        toast("Видео сохранено в DCIM/ProCam");
    }

    @Override
    public void onRecordingState(boolean rec) {
        recActions.setVisibility(rec ? View.VISIBLE : View.GONE);
        modeBar.setVisibility(rec ? View.INVISIBLE : View.VISIBLE);
        recTime.setVisibility(rec ? View.VISIBLE : View.GONE);
        bSwitch.setEnabled(!rec);
        bSwitch.setAlpha(rec ? 0.3f : 1f);
        bPause.setText("⏸");
        shutter.setStyle(true, rec);
        if (rec) {
            h.post(recTick);
        } else {
            h.removeCallbacks(recTick);
        }
    }

    private final Runnable recTick = new Runnable() {
        @Override
        public void run() {
            if (!eng.isRecording()) return;
            long s = eng.recordElapsedMs() / 1000;
            recTime.setText(String.format(Locale.US, "● %02d:%02d", s / 60, s % 60));
            h.postDelayed(this, 300);
        }
    };

    // =====================================================================
    //  Построение интерфейса
    // =====================================================================
    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private TextView label(String t, int sp, int color) {
        TextView v = new TextView(this);
        v.setText(t);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        v.setTextColor(color);
        v.setGravity(Gravity.CENTER);
        return v;
    }

    private TextView topBtn(String t) {
        TextView v = label(t, 13, Color.WHITE);
        v.setSingleLine(true);
        v.setPadding(dp(2), dp(10), dp(2), dp(10));
        v.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        return v;
    }

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        // --- превью ---
        stage = new FrameLayout(this);
        tv = new AspectTextureView(this);
        tv.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture s, int w, int hh) {
                if (resumed) startCamera();
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int hh) {
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture s) {
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture s) {
            }
        });
        stage.addView(tv, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        overlay = new OverlayView(this);
        stage.addView(overlay, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        slp.topMargin = dp(56);
        root.addView(stage, slp);
        setupTouch();

        // --- вспышка затвора ---
        flashView = new View(this);
        flashView.setBackgroundColor(Color.WHITE);
        flashView.setAlpha(0f);
        flashView.setClickable(false);
        root.addView(flashView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // --- верхняя панель ---
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setBackgroundColor(Color.argb(150, 0, 0, 0));
        bFlash = topBtn("⚡ Выкл");
        bTimer = topBtn("⏱ Выкл");
        bAspect = topBtn("4:3");
        bGrid = topBtn("▦");
        bScene = topBtn("Сцена");
        bFx = topBtn("Фильтр");
        bSet = topBtn("⚙");
        for (TextView t : new TextView[]{bFlash, bTimer, bAspect, bGrid, bScene, bFx, bSet}) topBar.addView(t);
        bFlash.setOnClickListener(v -> cycleFlash());
        bTimer.setOnClickListener(v -> {
            int i = (sp.getInt("timer", 0) + 1) % 4;
            sp.edit().putInt("timer", i).apply();
            timerSec = new int[]{0, 3, 5, 10}[i];
            updateTop();
        });
        bAspect.setOnClickListener(v -> cycleAspect());
        bGrid.setOnClickListener(v -> {
            overlay.gridMode = (overlay.gridMode + 1) % 3;
            sp.edit().putInt("grid", overlay.gridMode).apply();
            overlay.invalidate();
            updateTop();
        });
        bScene.setOnClickListener(v -> pickScene());
        bFx.setOnClickListener(v -> pickEffect());
        bSet.setOnClickListener(v -> showSettings());
        root.addView(topBar, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52), Gravity.TOP));

        // --- индикаторы ---
        recTime = label("● 00:00", 16, Color.rgb(255, 80, 80));
        recTime.setVisibility(View.GONE);
        FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        rlp.topMargin = dp(64);
        root.addView(recTime, rlp);

        zoomInfo = label("1.0×", 15, YELLOW);
        zoomInfo.setAlpha(0f);
        FrameLayout.LayoutParams zlp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        zlp.topMargin = dp(90);
        root.addView(zoomInfo, zlp);

        lockLabel = label("AE/AF заблокированы", 12, Color.BLACK);
        lockLabel.setBackgroundColor(YELLOW);
        lockLabel.setPadding(dp(8), dp(2), dp(8), dp(2));
        lockLabel.setVisibility(View.GONE);
        FrameLayout.LayoutParams llp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        llp.topMargin = dp(118);
        root.addView(lockLabel, llp);

        countdown = label("", 96, Color.WHITE);
        countdown.setVisibility(View.GONE);
        root.addView(countdown, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        // --- нижняя панель ---
        bottomPanel = new LinearLayout(this);
        bottomPanel.setOrientation(LinearLayout.VERTICAL);
        bottomPanel.setBackgroundColor(Color.argb(150, 0, 0, 0));
        buildProPanel();
        bottomPanel.addView(proPanel);

        zoomRow = new LinearLayout(this);
        zoomRow.setOrientation(LinearLayout.HORIZONTAL);
        zoomRow.setGravity(Gravity.CENTER);
        bottomPanel.addView(zoomRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)));

        FrameLayout midHolder = new FrameLayout(this);
        modeBar = new LinearLayout(this);
        modeBar.setOrientation(LinearLayout.HORIZONTAL);
        modeBar.setGravity(Gravity.CENTER);
        String[] names = {"ФОТО", "ВИДЕО", "PRO", "ТАЙМЛАПС"};
        for (int i = 0; i < 4; i++) {
            final int m = i;
            TextView t = label(names[i], 13, Color.WHITE);
            t.setPadding(dp(12), dp(8), dp(12), dp(8));
            t.setOnClickListener(v -> setMode(m));
            modeViews[i] = t;
            modeBar.addView(t);
        }
        midHolder.addView(modeBar, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        recActions = new LinearLayout(this);
        recActions.setOrientation(LinearLayout.HORIZONTAL);
        recActions.setGravity(Gravity.CENTER);
        recActions.setVisibility(View.GONE);
        bPause = label("⏸", 26, Color.WHITE);
        bSnap = label("📷", 24, Color.WHITE);
        bPause.setPadding(dp(24), dp(2), dp(24), dp(2));
        bSnap.setPadding(dp(24), dp(2), dp(24), dp(2));
        bPause.setOnClickListener(v -> bPause.setText(eng.togglePause() ? "▶" : "⏸"));
        bSnap.setOnClickListener(v -> eng.snapshot());
        recActions.addView(bPause);
        recActions.addView(bSnap);
        midHolder.addView(recActions, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        bottomPanel.addView(midHolder, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));

        controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER_VERTICAL);

        thumb = new ImageView(this);
        thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumb.setBackgroundColor(Color.argb(120, 255, 255, 255));
        thumb.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View v, Outline o) {
                o.setOval(0, 0, v.getWidth(), v.getHeight());
            }
        });
        thumb.setClipToOutline(true);
        thumb.setOnClickListener(v -> openGallery());
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(dp(52), dp(52));
        LinearLayout lw = new LinearLayout(this);
        lw.setGravity(Gravity.CENTER);
        lw.addView(thumb, tlp);
        controls.addView(lw, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        shutter = new ShutterButton(this);
        shutter.setOnClickListener(v -> onShutterClick());
        controls.addView(shutter, new LinearLayout.LayoutParams(dp(78), dp(78)));

        bSwitch = label("🔄", 28, Color.WHITE);
        bSwitch.setOnClickListener(v -> flipCamera());
        LinearLayout rw = new LinearLayout(this);
        rw.setGravity(Gravity.CENTER);
        rw.addView(bSwitch, new LinearLayout.LayoutParams(dp(52), dp(52)));
        controls.addView(rw, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        bottomPanel.addView(controls, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(92)));

        root.addView(bottomPanel, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        root.setOnApplyWindowInsetsListener((v, ins) -> {
            insetTop = ins.getSystemWindowInsetTop();
            insetBottom = ins.getSystemWindowInsetBottom();
            topBar.setPadding(0, insetTop, 0, 0);
            ((FrameLayout.LayoutParams) topBar.getLayoutParams()).height = dp(52) + insetTop;
            ((FrameLayout.LayoutParams) stage.getLayoutParams()).topMargin = dp(52) + insetTop;
            bottomPanel.setPadding(0, 0, 0, insetBottom);
            ((FrameLayout.LayoutParams) recTime.getLayoutParams()).topMargin = dp(64) + insetTop;
            ((FrameLayout.LayoutParams) zoomInfo.getLayoutParams()).topMargin = dp(90) + insetTop;
            ((FrameLayout.LayoutParams) lockLabel.getLayoutParams()).topMargin = dp(118) + insetTop;
            root.requestLayout();
            return ins;
        });
        setContentView(root);
        root.requestApplyInsets();
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    private void setupTouch() {
        final ScaleGestureDetector sd = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector d) {
                eng.setZoom(eng.zoom * d.getScaleFactor());
                showZoomInfo();
                return true;
            }
        });
        final GestureDetector gd = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onSingleTapUp(MotionEvent e) {
                if (eng.afLock) {
                    unlock();
                    return true;
                }
                focusTap(e.getX(), e.getY(), false);
                return true;
            }

            @Override
            public void onLongPress(MotionEvent e) {
                focusTap(e.getX(), e.getY(), true);
            }
        });
        overlay.setOnTouchListener((v, ev) -> {
            sd.onTouchEvent(ev);
            if (!sd.isInProgress()) gd.onTouchEvent(ev);
            return true;
        });
    }

    private void focusTap(float x, float y, boolean lock) {
        int w = overlay.getWidth(), hh = overlay.getHeight();
        if (w == 0 || hh == 0) return;
        eng.focusAt(x / w, y / hh);
        overlay.showFocus(x, y, lock);
        h.removeCallbacks(hideFocus);
        if (lock) {
            eng.setLock(true);
            lockLabel.setVisibility(View.VISIBLE);
        } else {
            h.postDelayed(hideFocus, 1500);
        }
    }

    private final Runnable hideFocus = () -> overlay.hideFocus();

    private void unlock() {
        eng.setLock(false);
        lockLabel.setVisibility(View.GONE);
        overlay.hideFocus();
    }

    private void showZoomInfo() {
        zoomInfo.setText(String.format(Locale.US, "%.1f×", eng.zoom));
        zoomInfo.setAlpha(1f);
        zoomInfo.animate().cancel();
        zoomInfo.animate().alpha(0f).setStartDelay(1200).setDuration(400).start();
        updateZoomChips();
    }

    // =====================================================================
    //  Ряд выбора объективов / зума
    // =====================================================================
    private List<CameraEngine.CamInfo> camsFacing(boolean front) {
        List<CameraEngine.CamInfo> l = new ArrayList<>();
        for (CameraEngine.CamInfo c : cams) if (c.front == front) l.add(c);
        return l;
    }

    private TextView chip(String t, boolean sel, Object tag, View.OnClickListener cl) {
        TextView v = label(t, 13, sel ? YELLOW : Color.WHITE);
        v.setPadding(dp(14), dp(6), dp(14), dp(6));
        v.setTag(tag);
        v.setOnClickListener(cl);
        return v;
    }

    private void buildZoomRow() {
        zoomRow.removeAllViews();
        List<CameraEngine.CamInfo> same = camsFacing(eng.front);
        if (same.size() > 1) {
            for (final CameraEngine.CamInfo c : same) {
                zoomRow.addView(chip(c.label, c.id.equals(eng.cameraId), c.id, v -> switchTo(c.id)));
            }
        } else {
            float[] pre = {0.5f, 1f, 2f, 3f, 5f, 10f};
            for (final float z : pre) {
                if (z >= eng.zoomMin - 0.01f && z <= eng.zoomMax + 0.01f) {
                    String t = z < 1f ? "0.5×" : ((int) z) + "×";
                    zoomRow.addView(chip(t, Math.abs(eng.zoom - z) < 0.05f, z, v -> {
                        eng.setZoom(z);
                        showZoomInfo();
                    }));
                }
            }
        }
    }

    private void updateZoomChips() {
        for (int i = 0; i < zoomRow.getChildCount(); i++) {
            View c = zoomRow.getChildAt(i);
            if (c.getTag() instanceof Float) {
                ((TextView) c).setTextColor(Math.abs(eng.zoom - (Float) c.getTag()) < 0.05f ? YELLOW : Color.WHITE);
            }
        }
    }

    private void switchTo(String id) {
        if (eng.isRecording()) return;
        eng.photoSizePref = sp.getString("ps_" + id, null);
        eng.videoSizePref = sp.getString("vs_" + id, null);
        sp.edit().putString("cam", id).apply();
        eng.switchCamera(id);
        unlock();
    }

    private void flipCamera() {
        if (eng.isRecording()) return;
        boolean toFront = !eng.front;
        List<CameraEngine.CamInfo> l = camsFacing(toFront);
        if (l.isEmpty()) {
            toast("Другой камеры нет");
            return;
        }
        CameraEngine.CamInfo pick = l.get(0);
        if (!toFront) for (CameraEngine.CamInfo c : l) if ("1×".equals(c.label)) pick = c;
        switchTo(pick.id);
    }

    // =====================================================================
    //  Режимы и верхняя панель
    // =====================================================================
    private void setMode(int m) {
        if (eng.isRecording() || counting) return;
        sp.edit().putInt("mode", m).apply();
        eng.mode = m;
        updateModeUi();
        eng.setMode(m);
    }

    private void updateModeUi() {
        int m = eng.mode;
        for (int i = 0; i < 4; i++) {
            modeViews[i].setTextColor(i == m ? YELLOW : Color.WHITE);
            modeViews[i].setTypeface(null, i == m ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        }
        boolean video = eng.isVideoMode();
        shutter.setStyle(video, eng.isRecording());
        proPanel.setVisibility(m == CameraEngine.MODE_PRO ? View.VISIBLE : View.GONE);
        bAspect.setVisibility(video ? View.GONE : View.VISIBLE);
        updateTop();
    }

    private void updateTop() {
        String[] fl = {"⚡ Выкл", "⚡ Авто", "⚡ Вкл", "🔦 Свет"};
        if (!eng.hasFlash && eng.device() != null) bFlash.setText("⚡ —");
        else bFlash.setText(fl[Math.max(0, Math.min(3, eng.flashMode))]);
        bFlash.setTextColor(eng.flashMode > 0 ? YELLOW : Color.WHITE);
        bTimer.setText(timerSec == 0 ? "⏱ Выкл" : "⏱ " + timerSec + "с");
        bTimer.setTextColor(timerSec > 0 ? YELLOW : Color.WHITE);
        if (eng.photoSize != null) bAspect.setText(CameraEngine.ratioLabel(eng.photoSize));
        bGrid.setTextColor(overlay.gridMode > 0 ? YELLOW : Color.WHITE);
        bGrid.setText(overlay.gridMode == 2 ? "▦ φ" : "▦");
        bScene.setText(eng.sceneMode > 0 ? CameraEngine.sceneName(eng.sceneMode) : "Сцена");
        bScene.setTextColor(eng.sceneMode > 0 ? YELLOW : Color.WHITE);
        bFx.setText(eng.effectMode > 0 ? CameraEngine.effectName(eng.effectMode) : "Фильтр");
        bFx.setTextColor(eng.effectMode > 0 ? YELLOW : Color.WHITE);
    }

    private void cycleFlash() {
        if (!eng.hasFlash) {
            toast("У этой камеры нет вспышки");
            return;
        }
        if (eng.isVideoMode()) eng.flashMode = eng.flashMode == 3 ? 0 : 3;
        else eng.flashMode = (eng.flashMode + 1) % 4;
        updateTop();
        eng.refresh();
    }

    private void cycleAspect() {
        List<Size> opts = eng.aspectOptions();
        if (opts.size() < 2) {
            toast("Другие пропорции недоступны");
            return;
        }
        String cur = eng.photoSize == null ? "" : CameraEngine.ratioLabel(eng.photoSize);
        int idx = 0;
        for (int i = 0; i < opts.size(); i++) if (CameraEngine.ratioLabel(opts.get(i)).equals(cur)) idx = i;
        Size next = opts.get((idx + 1) % opts.size());
        eng.setPhotoSize(next);
        sp.edit().putString("ps_" + eng.cameraId, CameraEngine.sizeKey(next)).apply();
        updateTop();
    }

    private void pickScene() {
        final List<Integer> l = eng.sceneList();
        if (l.isEmpty()) {
            toast("Сюжетные режимы не поддерживаются этой камерой");
            return;
        }
        String[] items = new String[l.size() + 1];
        items[0] = "Авто";
        int cur = 0;
        for (int i = 0; i < l.size(); i++) {
            items[i + 1] = CameraEngine.sceneName(l.get(i));
            if (l.get(i) == eng.sceneMode) cur = i + 1;
        }
        choose("Сюжетный режим (HDR, ночь...)", items, cur, w -> {
            eng.sceneMode = w == 0 ? -1 : l.get(w - 1);
            updateTop();
            eng.refresh();
        });
    }

    private void pickEffect() {
        final List<Integer> l = eng.effectList();
        if (l.isEmpty()) {
            toast("Фильтры не поддерживаются этой камерой");
            return;
        }
        String[] items = new String[l.size() + 1];
        items[0] = "Без фильтра";
        int cur = 0;
        for (int i = 0; i < l.size(); i++) {
            items[i + 1] = CameraEngine.effectName(l.get(i));
            if (l.get(i) == eng.effectMode) cur = i + 1;
        }
        choose("Фильтр", items, cur, w -> {
            eng.effectMode = w == 0 ? 0 : l.get(w - 1);
            updateTop();
            eng.refresh();
        });
    }

    // =====================================================================
    //  Затвор
    // =====================================================================
    private void onShutterClick() {
        if (counting) {
            cancelCountdown();
            return;
        }
        if (eng.isVideoMode()) {
            if (eng.isRecording()) {
                eng.stopRecording();
            } else if (timerSec > 0) {
                startCountdown(timerSec, () -> eng.startRecording());
            } else {
                eng.startRecording();
            }
        } else {
            if (timerSec > 0) startCountdown(timerSec, () -> eng.takePhoto());
            else eng.takePhoto();
        }
    }

    private void startCountdown(final int sec, final Runnable done) {
        counting = true;
        countdown.setVisibility(View.VISIBLE);
        final int[] n = {sec};
        countdownRunnable = new Runnable() {
            @Override
            public void run() {
                if (!counting) return;
                if (n[0] > 0) {
                    countdown.setText(String.valueOf(n[0]--));
                    h.postDelayed(this, 1000);
                } else {
                    counting = false;
                    countdown.setVisibility(View.GONE);
                    done.run();
                }
            }
        };
        h.post(countdownRunnable);
    }

    private void cancelCountdown() {
        counting = false;
        if (countdownRunnable != null) h.removeCallbacks(countdownRunnable);
        countdown.setVisibility(View.GONE);
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent ev) {
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            int mode = sp.getInt("vol", 0);
            if (mode == 0) {
                if (ev.getRepeatCount() == 0) onShutterClick();
                return true;
            } else if (mode == 1) {
                eng.setZoom(eng.zoom * (code == KeyEvent.KEYCODE_VOLUME_UP ? 1.08f : 0.93f));
                showZoomInfo();
                return true;
            }
        }
        return super.onKeyDown(code, ev);
    }

    // =====================================================================
    //  PRO-панель
    // =====================================================================
    private void buildProPanel() {
        proPanel = new LinearLayout(this);
        proPanel.setOrientation(LinearLayout.VERTICAL);
        proPanel.setPadding(dp(10), dp(4), dp(10), dp(4));
        proPanel.setVisibility(View.GONE);

        sbEv = seek(1000);
        tEv = label("0.0", 12, Color.WHITE);
        proPanel.addView(proRow("EV", sbEv, tEv, null));

        sbIso = seek(1000);
        tIso = label("Авто", 12, Color.WHITE);
        tExpMode = toggleView();
        tExpMode.setOnClickListener(v -> toggleManualExposure());
        proPanel.addView(proRow("ISO", sbIso, tIso, tExpMode));

        sbShut = seek(1000);
        tShut = label("Авто", 12, Color.WHITE);
        tExpMode2 = toggleView();
        tExpMode2.setOnClickListener(v -> toggleManualExposure());
        proPanel.addView(proRow("Выдержка", sbShut, tShut, tExpMode2));

        sbFocus = seek(1000);
        tFocus = label("Авто", 12, Color.WHITE);
        tFocMode = toggleView();
        tFocMode.setOnClickListener(v -> {
            if (eng.minFocus <= 0f) {
                toast("Ручной фокус не поддерживается");
                return;
            }
            eng.manualFocus = !eng.manualFocus;
            updatePro();
            eng.refresh();
        });
        proPanel.addView(proRow("Фокус", sbFocus, tFocus, tFocMode));

        bWb = label("Баланс белого: Авто", 13, Color.WHITE);
        bWb.setPadding(0, dp(6), 0, dp(6));
        bWb.setOnClickListener(v -> {
            List<Integer> l = eng.awbList();
            if (l.isEmpty()) return;
            int i = l.indexOf(eng.awbMode);
            eng.awbMode = l.get((i + 1) % l.size());
            updatePro();
            eng.refresh();
        });
        proPanel.addView(bWb);

        sbEv.setOnSeekBarChangeListener(new Seek(p -> {
            if (eng.evRange != null) eng.evIndex = eng.evRange.getLower() + p * (eng.evRange.getUpper() - eng.evRange.getLower()) / 1000;
            updatePro();
            eng.refresh();
        }));
        sbIso.setOnSeekBarChangeListener(new Seek(p -> {
            if (eng.isoRange != null) {
                double lo = eng.isoRange.getLower(), hi = eng.isoRange.getUpper();
                eng.iso = (int) Math.round(lo * Math.pow(hi / lo, p / 1000.0));
            }
            updatePro();
            eng.refresh();
        }));
        sbShut.setOnSeekBarChangeListener(new Seek(p -> {
            if (eng.expRange != null) {
                double lo = eng.expRange.getLower(), hi = Math.min(eng.expRange.getUpper(), 4_000_000_000L);
                eng.shutterNs = (long) Math.round(lo * Math.pow(hi / lo, p / 1000.0));
            }
            updatePro();
            eng.refresh();
        }));
        sbFocus.setOnSeekBarChangeListener(new Seek(p -> {
            eng.focusDiopter = eng.minFocus * p / 1000f;
            updatePro();
            eng.refresh();
        }));
    }

    private interface IntCb {
        void on(int p);
    }

    private static class Seek implements SeekBar.OnSeekBarChangeListener {
        private final IntCb cb;

        Seek(IntCb cb) {
            this.cb = cb;
        }

        @Override
        public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
            if (fromUser) cb.on(p);
        }

        @Override
        public void onStartTrackingTouch(SeekBar s) {
        }

        @Override
        public void onStopTrackingTouch(SeekBar s) {
        }
    }

    private SeekBar seek(int max) {
        SeekBar s = new SeekBar(this);
        s.setMax(max);
        s.setProgressTintList(ColorStateList.valueOf(YELLOW));
        s.setThumbTintList(ColorStateList.valueOf(YELLOW));
        return s;
    }

    private TextView toggleView() {
        TextView t = label("A", 13, Color.BLACK);
        t.setBackgroundColor(YELLOW);
        t.setPadding(dp(8), dp(2), dp(8), dp(2));
        return t;
    }

    private LinearLayout proRow(String title, SeekBar sb, TextView val, TextView toggle) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = label(title, 12, Color.WHITE);
        t.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        r.addView(t, new LinearLayout.LayoutParams(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT));
        r.addView(sb, new LinearLayout.LayoutParams(0, dp(34), 1f));
        r.addView(val, new LinearLayout.LayoutParams(dp(58), ViewGroup.LayoutParams.WRAP_CONTENT));
        if (toggle != null) r.addView(toggle, new LinearLayout.LayoutParams(dp(32), dp(26)));
        else r.addView(new View(this), new LinearLayout.LayoutParams(dp(32), dp(26)));
        return r;
    }

    private void toggleManualExposure() {
        if (eng.expRange == null || eng.isoRange == null) {
            toast("Ручная экспозиция не поддерживается");
            return;
        }
        eng.manualExposure = !eng.manualExposure;
        updatePro();
        eng.refresh();
    }

    private void setupPro() {
        if (eng.evRange != null) {
            int lo = eng.evRange.getLower(), hi = eng.evRange.getUpper();
            sbEv.setEnabled(hi > lo);
            sbEv.setProgress(hi == lo ? 0 : (eng.evIndex - lo) * 1000 / (hi - lo));
        } else {
            sbEv.setEnabled(false);
        }
        if (eng.isoRange != null) {
            double lo = eng.isoRange.getLower(), hi = eng.isoRange.getUpper();
            eng.iso = (int) Math.max(lo, Math.min(hi, eng.iso));
            sbIso.setProgress((int) (1000 * Math.log(eng.iso / lo) / Math.log(hi / lo)));
        }
        if (eng.expRange != null) {
            double lo = eng.expRange.getLower(), hi = Math.min(eng.expRange.getUpper(), 4_000_000_000L);
            eng.shutterNs = (long) Math.max(lo, Math.min(hi, eng.shutterNs));
            sbShut.setProgress((int) (1000 * Math.log(eng.shutterNs / lo) / Math.log(hi / lo)));
        }
        sbFocus.setProgress(minFocusProgress());
        updatePro();
    }

    private int minFocusProgress() {
        return eng.minFocus <= 0 ? 0 : (int) (1000 * Math.min(eng.focusDiopter, eng.minFocus) / eng.minFocus);
    }

    private void updatePro() {
        if (eng.evRange != null) tEv.setText(String.format(Locale.US, "%+.1f", eng.evIndex * eng.evStep));
        boolean man = eng.manualExposure;
        tIso.setText(man ? String.valueOf(eng.iso) : "Авто");
        tShut.setText(man ? fmtShutter(eng.shutterNs) : "Авто");
        tExpMode.setText(man ? "M" : "A");
        tExpMode2.setText(man ? "M" : "A");
        sbIso.setEnabled(man);
        sbShut.setEnabled(man);
        sbEv.setEnabled(!man && eng.evRange != null && eng.evRange.getUpper() > eng.evRange.getLower());
        sbIso.setAlpha(man ? 1f : 0.4f);
        sbShut.setAlpha(man ? 1f : 0.4f);
        sbEv.setAlpha(man ? 0.4f : 1f);
        boolean mf = eng.manualFocus && eng.minFocus > 0f;
        tFocMode.setText(mf ? "M" : "A");
        sbFocus.setEnabled(mf);
        sbFocus.setAlpha(mf ? 1f : 0.4f);
        tFocus.setText(!mf ? "Авто" : (eng.focusDiopter < 0.01f ? "∞" : String.format(Locale.US, "%.2f м", 1f / eng.focusDiopter)));
        bWb.setText("Баланс белого: " + CameraEngine.awbName(eng.awbMode) + "  (нажмите для смены)");
    }

    private static String fmtShutter(long ns) {
        if (ns >= 400_000_000L) return String.format(Locale.US, "%.1f″", ns / 1e9);
        return "1/" + Math.max(1, Math.round(1e9 / ns));
    }

    // =====================================================================
    //  Настройки
    // =====================================================================
    private void choose(String title, String[] items, int cur, final IntConsumer cb) {
        new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                .setTitle(title)
                .setSingleChoiceItems(items, cur, (d, w) -> {
                    d.dismiss();
                    cb.accept(w);
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void item(List<String> labels, List<Runnable> acts, String title, String value, Runnable r) {
        labels.add(title + ":  " + value);
        acts.add(r);
    }

    private static String onOff(boolean b) {
        return b ? "вкл" : "выкл";
    }

    private static String sizeLabel(Size s, boolean hi) {
        double mp = s.getWidth() * (double) s.getHeight() / 1e6;
        return String.format(Locale.US, "%.1f МП · %d×%d · %s%s", mp, s.getWidth(), s.getHeight(),
                CameraEngine.ratioLabel(s), hi ? " · медленно" : "");
    }

    private void showSettings() {
        final List<String> labels = new ArrayList<>();
        final List<Runnable> acts = new ArrayList<>();

        item(labels, acts, "Разрешение фото", eng.photoSize == null ? "—" : sizeLabel(eng.photoSize, eng.isHighRes(eng.photoSize)), () -> {
            final List<Size> l = eng.photoSizes();
            String[] it = new String[l.size()];
            int cur = 0;
            for (int i = 0; i < l.size(); i++) {
                it[i] = sizeLabel(l.get(i), eng.isHighRes(l.get(i)));
                if (l.get(i).equals(eng.photoSize)) cur = i;
            }
            choose("Разрешение фото", it, cur, w -> {
                eng.setPhotoSize(l.get(w));
                sp.edit().putString("ps_" + eng.cameraId, CameraEngine.sizeKey(l.get(w))).apply();
                updateTop();
                showSettings();
            });
        });
        item(labels, acts, "Качество JPEG", String.valueOf(eng.jpegQuality), () ->
                choose("Качество JPEG", new String[]{"100 (максимум)", "95", "90", "85"}, sp.getInt("jq", 0), w -> {
                    sp.edit().putInt("jq", w).apply();
                    eng.jpegQuality = new int[]{100, 95, 90, 85}[w];
                    showSettings();
                }));
        item(labels, acts, "RAW (DNG) вместе с JPEG", eng.rawSupported ? onOff(eng.rawEnabled) : "не поддерживается", () -> {
            if (!eng.rawSupported) {
                toast("Эта камера не отдаёт RAW");
            } else {
                eng.rawEnabled = !eng.rawEnabled;
                sp.edit().putBoolean("raw", eng.rawEnabled).apply();
                eng.restartSession();
            }
            showSettings();
        });
        item(labels, acts, "Серийная съёмка", eng.burstCount == 1 ? "выкл" : eng.burstCount + " кадров", () ->
                choose("Серия", new String[]{"Выкл", "3 кадра", "5 кадров", "10 кадров"}, sp.getInt("burst", 0), w -> {
                    sp.edit().putInt("burst", w).apply();
                    eng.burstCount = new int[]{1, 3, 5, 10}[w];
                    showSettings();
                }));
        item(labels, acts, "Разрешение видео", eng.videoSize == null ? "—" : CameraEngine.videoLabel(eng.videoSize), () -> {
            final List<Size> l = eng.videoSizes();
            if (l.isEmpty()) {
                toast("Нет доступных размеров");
                return;
            }
            String[] it = new String[l.size()];
            int cur = 0;
            for (int i = 0; i < l.size(); i++) {
                it[i] = CameraEngine.videoLabel(l.get(i));
                if (l.get(i).equals(eng.videoSize)) cur = i;
            }
            choose("Разрешение видео", it, cur, w -> {
                eng.setVideoSize(l.get(w));
                sp.edit().putString("vs_" + eng.cameraId, CameraEngine.sizeKey(l.get(w))).putInt("fps", eng.videoFps).apply();
                showSettings();
            });
        });
        item(labels, acts, "Частота кадров", eng.videoFps + " к/с", () -> {
            final List<Integer> l = eng.fpsOptions(eng.videoSize);
            String[] it = new String[l.size()];
            int cur = 0;
            for (int i = 0; i < l.size(); i++) {
                it[i] = l.get(i) + " к/с";
                if (l.get(i) == eng.videoFps) cur = i;
            }
            choose("Частота кадров (для выбранного разрешения)", it, cur, w -> {
                eng.videoFps = l.get(w);
                sp.edit().putInt("fps", eng.videoFps).apply();
                eng.refresh();
                showSettings();
            });
        });
        item(labels, acts, "Видеокодек", eng.hevc ? "HEVC (H.265)" : "H.264", () ->
                choose("Видеокодек", new String[]{"HEVC (H.265) — лучше качество/размер", "H.264 — максимальная совместимость"}, eng.hevc ? 0 : 1, w -> {
                    eng.hevc = w == 0;
                    sp.edit().putBoolean("hevc", eng.hevc).apply();
                    showSettings();
                }));
        item(labels, acts, "Битрейт видео", new String[]{"максимум", "высокий", "обычный"}[sp.getInt("br", 0)], () ->
                choose("Битрейт видео", new String[]{"Максимум", "Высокий (−30%)", "Обычный (−55%)"}, sp.getInt("br", 0), w -> {
                    sp.edit().putInt("br", w).apply();
                    eng.bitrateFactor = new float[]{1f, 0.7f, 0.45f}[w];
                    showSettings();
                }));
        item(labels, acts, "Микрофон при записи", new String[]{"авто (музыка не прерывается)", "всегда включён", "выключен"}[eng.micMode], () ->
                choose("Микрофон при записи видео", new String[]{
                        "Авто: если играет музыка — без микрофона, музыка не прерывается",
                        "Всегда писать звук с микрофона (музыка продолжит играть, но в записи будет только микрофон)",
                        "Без звука"}, eng.micMode, w -> {
                    eng.micMode = w;
                    sp.edit().putInt("mic", w).apply();
                    showSettings();
                }));
        item(labels, acts, "Стабилизация видео", onOff(eng.stabilize), () -> {
            eng.stabilize = !eng.stabilize;
            sp.edit().putBoolean("stab", eng.stabilize).apply();
            eng.refresh();
            showSettings();
        });
        item(labels, acts, "Таймлапс: захват", new String[]{"1 кадр / 5 с (×150)", "1 кадр / 2 с (×60)", "1 кадр / с (×30)", "2 кадра / с (×15)"}[sp.getInt("tl", 2)], () ->
                choose("Таймлапс", new String[]{"1 кадр в 5 секунд (×150)", "1 кадр в 2 секунды (×60)", "1 кадр в секунду (×30)", "2 кадра в секунду (×15)"}, sp.getInt("tl", 2), w -> {
                    sp.edit().putInt("tl", w).apply();
                    eng.timelapseRate = new double[]{0.2, 0.5, 1.0, 2.0}[w];
                    showSettings();
                }));
        item(labels, acts, "Геотеги (GPS)", onOff(eng.geotag), () -> {
            eng.geotag = !eng.geotag;
            sp.edit().putBoolean("geo", eng.geotag).apply();
            if (eng.geotag && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
                requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, REQ);
            showSettings();
        });
        item(labels, acts, "Уровень (горизонт)", onOff(overlay.showLevel), () -> {
            overlay.showLevel = !overlay.showLevel;
            sp.edit().putBoolean("level", overlay.showLevel).apply();
            overlay.invalidate();
            showSettings();
        });
        item(labels, acts, "Кнопки громкости", new String[]{"затвор", "зум", "системные"}[sp.getInt("vol", 0)], () ->
                choose("Кнопки громкости", new String[]{"Затвор / запись", "Зум", "Системная громкость"}, sp.getInt("vol", 0), w -> {
                    sp.edit().putInt("vol", w).apply();
                    showSettings();
                }));
        item(labels, acts, "О приложении", "ProCam 1.0", () -> {
            new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                    .setTitle("ProCam")
                    .setMessage("Камера на Camera2 API: максимальное разрешение, RAW, ручной режим, 4K/8K видео, HEVC, таймлапс.\n\n"
                            + "Музыка: приложение не запрашивает аудиофокус и не трогает аудио-режим системы, поэтому плеер продолжает играть.\n\n"
                            + "Файлы сохраняются в DCIM/ProCam.")
                    .setPositiveButton("OK", null).show();
        });

        new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                .setTitle("Настройки")
                .setItems(labels.toArray(new String[0]), (d, w) -> acts.get(w).run())
                .setNegativeButton("Закрыть", null)
                .show();
    }

    // =====================================================================
    //  Галерея / миниатюра
    // =====================================================================
    private void openGallery() {
        if (lastUri == null) {
            toast("Пока нет снимков");
            return;
        }
        try {
            String type = getContentResolver().getType(lastUri);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(lastUri, type == null ? "image/*" : type);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(i);
        } catch (Exception e) {
            toast("Не удалось открыть галерею");
        }
    }

    private void loadThumb(final Uri u) {
        new Thread(() -> {
            Bitmap b = null;
            try {
                b = getContentResolver().loadThumbnail(u, new Size(256, 256), null);
            } catch (Exception ignored) {
            }
            final Bitmap bb = b;
            runOnUiThread(() -> {
                if (bb != null) thumb.setImageBitmap(bb);
            });
        }).start();
    }

    private void refreshThumb() {
        new Thread(() -> {
            long[] d1 = {0}, d2 = {0};
            Uri a = newest(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, d1);
            Uri v = newest(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, d2);
            final Uri pick = (a == null) ? v : (v == null ? a : (d1[0] >= d2[0] ? a : v));
            if (pick != null) {
                runOnUiThread(() -> {
                    lastUri = pick;
                    loadThumb(pick);
                });
            }
        }).start();
    }

    private Uri newest(Uri coll, long[] date) {
        String[] proj = {MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_ADDED};
        try (Cursor c = getContentResolver().query(coll, proj, MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?",
                new String[]{"DCIM/ProCam%"}, MediaStore.MediaColumns.DATE_ADDED + " DESC")) {
            if (c != null && c.moveToFirst()) {
                date[0] = c.getLong(1);
                return ContentUris.withAppendedId(coll, c.getLong(0));
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void toast(String m) {
        Toast.makeText(this, m, Toast.LENGTH_LONG).show();
    }
}
