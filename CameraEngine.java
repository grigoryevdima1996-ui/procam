package app.procam;

import android.Manifest;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.DngCreator;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.location.Location;
import android.location.LocationManager;
import android.media.AudioManager;
import android.media.ExifInterface;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Range;
import android.util.Size;
import android.util.SizeF;
import android.view.Surface;

import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Движок камеры на чистом Camera2 API (без внешних библиотек).
 *
 * Музыка: движок НИКОГДА не запрашивает аудиофокус и не меняет аудио-режим системы,
 * поэтому плеер продолжает играть при работе приложения и при съёмке видео.
 * Микрофон по умолчанию (режим "Авто") не включается, пока играет музыка.
 */
public class CameraEngine {
    public static final int MODE_PHOTO = 0, MODE_VIDEO = 1, MODE_PRO = 2, MODE_TIMELAPSE = 3;

    public interface Listener {
        void onReady();
        void onMessage(String msg);
        void onShutter();
        void onPhotoSaved(Uri uri);
        void onVideoSaved(Uri uri);
        void onRecordingState(boolean recording);
    }

    public static class CamInfo {
        public String id;
        public boolean front;
        public float eq;      // эквивалентное фокусное расстояние, мм
        public String label;  // 0.5× / 1× / 3×
    }

    // ---------- настройки (выставляются из UI) ----------
    public int mode = MODE_PHOTO;
    public int flashMode = 0;            // 0 выкл, 1 авто, 2 вкл, 3 фонарик
    public int sceneMode = -1;           // -1 выкл
    public int effectMode = 0;
    public float zoom = 1f;
    public int evIndex = 0;
    public boolean manualExposure = false;
    public int iso = 100;
    public long shutterNs = 16_666_666L;
    public boolean manualFocus = false;
    public float focusDiopter = 0f;
    public int awbMode = CameraMetadata.CONTROL_AWB_MODE_AUTO;
    public boolean aeLock = false, afLock = false;
    public int jpegQuality = 100;
    public boolean rawEnabled = false;
    public boolean geotag = false;
    public int burstCount = 1;
    public int videoFps = 30;
    public boolean hevc = true;
    public float bitrateFactor = 1f;
    public int micMode = 0;              // 0 авто (без микрофона пока играет музыка), 1 всегда, 2 выкл
    public boolean stabilize = true;
    public double timelapseRate = 1.0;   // кадров/с захвата
    public volatile int deviceOrientation = 0;
    public String cameraId;
    public String photoSizePref, videoSizePref;

    // ---------- возможности текущей камеры ----------
    public Size photoSize, videoSize, previewSize;
    public boolean hasFlash, rawSupported, front;
    public float zoomMin = 1f, zoomMax = 1f;
    public Range<Integer> isoRange, evRange;
    public Range<Long> expRange;
    public float evStep = 0.33f, minFocus = 0f;
    public int[] awbModes = new int[0], scenes = new int[0], effects = new int[0];

    // ---------- внутреннее ----------
    private final Context ctx;
    private final AspectTextureView tv;
    private final Listener L;
    private final CameraManager mgr;
    private final Handler main = new Handler(Looper.getMainLooper());
    private HandlerThread thread;
    private Handler bg;

    private CameraDevice device;
    private CameraCaptureSession session;
    private CameraCharacteristics chars;
    private StreamConfigurationMap map;
    private ImageReader jpegReader, rawReader;
    private Surface previewSurface, recSurface;
    private CaptureRequest.Builder previewBuilder;
    private int sensorOrientation = 0;
    private Rect activeArray;
    private int[] afModes = new int[0], aeModes = new int[0], vstab = new int[0], ois = new int[0];
    private int[] nrModes = new int[0], edgeModes = new int[0], hotModes = new int[0], abModes = new int[0],
            shadeModes = new int[0], toneModes = new int[0], distModes = new int[0];
    private int maxAf = 0, maxAe = 0;
    private boolean aeLockAvail = false, opening = false;

    private MediaRecorder recorder;
    private Uri videoUri;
    private ParcelFileDescriptor videoPfd;
    private volatile boolean recording = false, paused = false;
    private long recStart, pausedAccum, pauseStart;

    private static final int ST_PREVIEW = 0, ST_LOCK = 1, ST_PRECAP = 2, ST_NONPRECAP = 3, ST_TAKEN = 4;
    private int state = ST_PREVIEW;
    private int burstRemaining = 0;
    private int lastJpegOrientation = 0;

    private final Object rawLock = new Object();
    private final TreeMap<Long, Image> rawImgs = new TreeMap<>();
    private final TreeMap<Long, TotalCaptureResult> rawRes = new TreeMap<>();

    public CameraEngine(Context ctx, AspectTextureView tv, Listener l) {
        this.ctx = ctx;
        this.tv = tv;
        this.L = l;
        this.mgr = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
    }

    // =====================================================================
    //  Перечень камер
    // =====================================================================
    public List<CamInfo> listCameras() {
        List<CamInfo> out = new ArrayList<>();
        try {
            for (String id : mgr.getCameraIdList()) {
                CameraCharacteristics c = mgr.getCameraCharacteristics(id);
                if (!has(c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)) continue;
                StreamConfigurationMap m = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                if (m == null) continue;
                Size[] js = m.getOutputSizes(ImageFormat.JPEG);
                if (js == null || js.length == 0) continue;
                long best = 0;
                for (Size s : js) best = Math.max(best, (long) s.getWidth() * s.getHeight());
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                CamInfo ci = new CamInfo();
                ci.id = id;
                ci.front = facing != null && facing == CameraMetadata.LENS_FACING_FRONT;
                ci.eq = eqFocal(c);
                if (best < 2_500_000L && !ci.front) continue; // отбрасываем макро/служебные модули
                out.add(ci);
            }
        } catch (Exception ignored) {
        }
        // подписи для основных/широких/теле относительно «основной» камеры
        for (boolean fr : new boolean[]{false, true}) {
            CamInfo main = null;
            for (CamInfo ci : out) {
                if (ci.front != fr) continue;
                if (main == null || Math.abs(ci.eq - 26f) < Math.abs(main.eq - 26f)) main = ci;
            }
            for (CamInfo ci : out) {
                if (ci.front != fr) continue;
                float r = (main == null || main.eq <= 0 || ci.eq <= 0) ? 1f : ci.eq / main.eq;
                ci.label = fr ? "Селфи" : fmtZoom(r);
            }
        }
        Collections.sort(out, (a, b) -> {
            if (a.front != b.front) return a.front ? 1 : -1;
            return Float.compare(a.eq, b.eq);
        });
        return out;
    }

    public static String fmtZoom(float r) {
        if (r < 0.75f) return "0.5×";
        if (r < 1.4f) return "1×";
        return Math.round(r) + "×";
    }

    private static float eqFocal(CameraCharacteristics c) {
        try {
            float[] fl = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            SizeF ps = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            if (fl == null || fl.length == 0 || ps == null) return 0f;
            double diag = Math.hypot(ps.getWidth(), ps.getHeight());
            return (float) (fl[0] * 43.27 / diag);
        } catch (Exception e) {
            return 0f;
        }
    }

    // =====================================================================
    //  Открытие / закрытие
    // =====================================================================
    public void open() {
        if (ctx.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        if (device != null || opening || cameraId == null) return;
        startThread();
        opening = true;
        try {
            mgr.openCamera(cameraId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice cd) {
                    opening = false;
                    device = cd;
                    try {
                        loadCaps();
                    } catch (Exception e) {
                        msg("Ошибка чтения параметров камеры: " + e.getMessage());
                    }
                    main.post(L::onReady);
                    createSession();
                }

                @Override
                public void onDisconnected(CameraDevice cd) {
                    opening = false;
                    cd.close();
                    device = null;
                }

                @Override
                public void onError(CameraDevice cd, int error) {
                    opening = false;
                    cd.close();
                    device = null;
                    msg("Ошибка камеры: " + error);
                }
            }, bg);
        } catch (Exception e) {
            opening = false;
            msg("Не удалось открыть камеру: " + e.getMessage());
        }
    }

    public void close() {
        if (recording) stopRecording();
        closeSession();
        if (device != null) {
            try {
                device.close();
            } catch (Exception ignored) {
            }
            device = null;
        }
        opening = false;
        if (thread != null) {
            thread.quitSafely();
            thread = null;
            bg = null;
        }
    }

    public void switchCamera(String id) {
        if (id == null || id.equals(cameraId)) return;
        if (recording) return;
        closeSession();
        if (device != null) {
            try {
                device.close();
            } catch (Exception ignored) {
            }
            device = null;
        }
        cameraId = id;
        zoom = 1f;
        aeLock = afLock = false;
        startThread();
        bg.postDelayed(this::open, 350);
    }

    private void startThread() {
        if (thread == null) {
            thread = new HandlerThread("cam-bg");
            thread.start();
            bg = new Handler(thread.getLooper());
        }
    }

    private void loadCaps() throws Exception {
        chars = mgr.getCameraCharacteristics(cameraId);
        Integer so = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
        sensorOrientation = so == null ? 0 : so;
        Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
        front = facing != null && facing == CameraMetadata.LENS_FACING_FRONT;
        activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Boolean fl = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
        hasFlash = fl != null && fl;
        afModes = nz(chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES));
        aeModes = nz(chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES));
        awbModes = nz(chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES));
        scenes = nz(chars.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES));
        effects = nz(chars.get(CameraCharacteristics.CONTROL_AVAILABLE_EFFECTS));
        vstab = nz(chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES));
        ois = nz(chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION));
        nrModes = nz(chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES));
        edgeModes = nz(chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES));
        hotModes = nz(chars.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES));
        abModes = nz(chars.get(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES));
        shadeModes = nz(chars.get(CameraCharacteristics.SHADING_AVAILABLE_MODES));
        toneModes = nz(chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES));
        distModes = nz(chars.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES));
        evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        android.util.Rational step = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
        evStep = step == null ? 0.33f : step.floatValue();
        isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        Float mf = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        minFocus = mf == null ? 0f : mf;
        Integer a1 = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
        Integer a2 = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
        maxAf = a1 == null ? 0 : a1;
        maxAe = a2 == null ? 0 : a2;
        Boolean al = chars.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE);
        aeLockAvail = al != null && al;

        zoomMin = 1f;
        zoomMax = 1f;
        if (Build.VERSION.SDK_INT >= 30) {
            Range<Float> zr = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
            if (zr != null) {
                zoomMin = zr.getLower();
                zoomMax = zr.getUpper();
            }
        }
        if (zoomMax <= 1f) {
            Float mz = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            zoomMax = mz == null ? 1f : mz;
            zoomMin = 1f;
        }
        zoomMax = Math.min(zoomMax, 20f);
        zoom = Math.max(zoomMin, Math.min(zoomMax, Math.max(1f, zoom)));

        rawSupported = has(chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)
                && map != null && map.getOutputSizes(ImageFormat.RAW_SENSOR) != null;

        List<Size> ps = photoSizes();
        photoSize = resolveSize(photoSizePref, ps, defaultPhotoSize());
        List<Size> vs = videoSizes();
        videoSize = resolveSize(videoSizePref, vs, defaultVideoSize());
        List<Integer> fps = fpsOptions(videoSize);
        if (!fps.contains(videoFps)) videoFps = fps.contains(30) ? 30 : (fps.isEmpty() ? 30 : fps.get(0));
    }

    // =====================================================================
    //  Размеры
    // =====================================================================
    public List<Size> photoSizes() {
        List<Size> l = new ArrayList<>();
        if (map == null) return l;
        Size[] a = map.getOutputSizes(ImageFormat.JPEG);
        if (a != null) for (Size s : a) if (!l.contains(s)) l.add(s);
        Size[] h = map.getHighResolutionOutputSizes(ImageFormat.JPEG);
        if (h != null) for (Size s : h) if (!l.contains(s)) l.add(s);
        List<Size> f = new ArrayList<>();
        for (Size s : l) if ((long) s.getWidth() * s.getHeight() >= 2_000_000L) f.add(s);
        if (f.isEmpty()) f = l;
        Collections.sort(f, (x, y) -> Long.compare((long) y.getWidth() * y.getHeight(), (long) x.getWidth() * x.getHeight()));
        return f;
    }

    public boolean isHighRes(Size s) {
        if (map == null) return false;
        Size[] h = map.getHighResolutionOutputSizes(ImageFormat.JPEG);
        if (h == null) return false;
        for (Size x : h) if (x.equals(s)) return true;
        return false;
    }

    private Size defaultPhotoSize() {
        Size best = null, bestAny = null;
        Size[] std = map.getOutputSizes(ImageFormat.JPEG);
        if (std != null) {
            for (Size s : std) {
                if (bestAny == null || area(s) > area(bestAny)) bestAny = s;
                if (Math.abs(ratio(s) - 4.0 / 3.0) < 0.02 && (best == null || area(s) > area(best))) best = s;
            }
        }
        return best != null ? best : bestAny;
    }

    /** Самые крупные размеры для каждого из ходовых соотношений сторон: 4:3, 16:9, 1:1, 3:2. */
    public List<Size> aspectOptions() {
        double[] r = {4.0 / 3.0, 16.0 / 9.0, 1.0, 3.0 / 2.0};
        List<Size> out = new ArrayList<>();
        Size[] std = map == null ? null : map.getOutputSizes(ImageFormat.JPEG);
        if (std == null) return out;
        for (double want : r) {
            Size best = null;
            for (Size s : std) {
                if (Math.abs(ratio(s) - want) < 0.02 && area(s) >= 1_000_000L && (best == null || area(s) > area(best)))
                    best = s;
            }
            if (best != null) out.add(best);
        }
        return out;
    }

    public static String ratioLabel(Size s) {
        double r = ratio(s);
        if (Math.abs(r - 4.0 / 3.0) < 0.02) return "4:3";
        if (Math.abs(r - 16.0 / 9.0) < 0.02) return "16:9";
        if (Math.abs(r - 1.0) < 0.02) return "1:1";
        if (Math.abs(r - 1.5) < 0.02) return "3:2";
        int a = Math.max(s.getWidth(), s.getHeight()), b = Math.min(s.getWidth(), s.getHeight());
        int g = gcd(a, b);
        return (a / g) + ":" + (b / g);
    }

    private static int gcd(int a, int b) {
        return b == 0 ? a : gcd(b, a % b);
    }

    public List<Size> videoSizes() {
        List<Size> out = new ArrayList<>();
        if (map == null) return out;
        Size[] ss = map.getOutputSizes(MediaRecorder.class);
        if (ss == null) return out;
        for (Size s : ss) {
            int mn = Math.min(s.getWidth(), s.getHeight()), mx = Math.max(s.getWidth(), s.getHeight());
            double r = ratio(s);
            boolean okRatio = Math.abs(r - 16.0 / 9.0) < 0.03 || Math.abs(r - 4.0 / 3.0) < 0.03;
            if (mn >= 720 && mx <= 7680 && okRatio && !out.contains(s)) out.add(s);
        }
        Collections.sort(out, (x, y) -> Long.compare(area(y), area(x)));
        return out;
    }

    private Size defaultVideoSize() {
        Size best = null;
        for (Size s : videoSizes()) {
            if (Math.abs(ratio(s) - 16.0 / 9.0) < 0.03 && Math.min(s.getWidth(), s.getHeight()) <= 2160) {
                best = s;
                break;
            }
        }
        if (best == null) {
            List<Size> v = videoSizes();
            if (!v.isEmpty()) best = v.get(0);
        }
        if (best == null) best = new Size(1920, 1080);
        return best;
    }

    public static String videoLabel(Size s) {
        int mn = Math.min(s.getWidth(), s.getHeight());
        String tag = mn >= 4320 ? " (8K)" : mn >= 2160 ? " (4K)" : mn >= 1440 ? " (2K)" : mn >= 1080 ? " (FHD)" : mn >= 720 ? " (HD)" : "";
        return Math.max(s.getWidth(), s.getHeight()) + "×" + mn + tag;
    }

    public List<Integer> fpsOptions(Size vs) {
        List<Integer> out = new ArrayList<>();
        if (chars == null || map == null) return out;
        Range<Integer>[] rs = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        long minDur = 0;
        try {
            minDur = map.getOutputMinFrameDuration(MediaRecorder.class, vs);
        } catch (Exception ignored) {
        }
        for (int f : new int[]{24, 30, 60, 120}) {
            boolean rangeOk = false;
            if (rs != null) for (Range<Integer> r : rs) if (r.getUpper() >= f && r.getLower() <= f) rangeOk = true;
            boolean durOk = minDur <= 0 || (1e9 / f) >= minDur * 0.97;
            if (rangeOk && durOk) out.add(f);
        }
        if (out.isEmpty()) out.add(30);
        return out;
    }

    private Range<Integer> fpsRangeFor(int f) {
        Range<Integer>[] rs = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (rs == null) return null;
        Range<Integer> best = null;
        for (Range<Integer> r : rs) {
            if (r.getUpper() == f && r.getLower() <= f) {
                if (best == null || r.getLower() > best.getLower()) best = r;
            }
        }
        if (best == null) {
            for (Range<Integer> r : rs) {
                if (r.getUpper() >= f && r.getLower() <= f) {
                    if (best == null || r.getUpper() < best.getUpper()) best = r;
                }
            }
        }
        return best;
    }

    private Size choosePreview(Size target) {
        Size[] ss = map.getOutputSizes(SurfaceTexture.class);
        double r = ratio(target);
        Size best = null;
        for (Size s : ss) {
            if (Math.abs(ratio(s) - r) > 0.02) continue;
            if (area(s) > 1920L * 1440L) continue;
            if (best == null || area(s) > area(best)) best = s;
        }
        if (best == null) {
            for (Size s : ss) {
                if (area(s) > 1920L * 1440L) continue;
                if (best == null || area(s) > area(best)) best = s;
            }
        }
        return best != null ? best : ss[ss.length - 1];
    }

    private static Size resolveSize(String pref, List<Size> list, Size def) {
        if (pref != null) for (Size s : list) if (sizeKey(s).equals(pref)) return s;
        return def;
    }

    public static String sizeKey(Size s) {
        return s.getWidth() + "x" + s.getHeight();
    }

    private static double ratio(Size s) {
        return (double) Math.max(s.getWidth(), s.getHeight()) / Math.min(s.getWidth(), s.getHeight());
    }

    private static long area(Size s) {
        return (long) s.getWidth() * s.getHeight();
    }

    // =====================================================================
    //  Сессия и превью
    // =====================================================================
    public CameraDevice device() {
        return device;
    }

    public boolean isVideoMode() {
        return mode == MODE_VIDEO || mode == MODE_TIMELAPSE;
    }

    public boolean isRecording() {
        return recording;
    }

    public boolean isPaused() {
        return paused;
    }

    public void setMode(int m) {
        if (recording) return;
        mode = m;
        createSession();
    }

    public void setPhotoSize(Size s) {
        photoSize = s;
        photoSizePref = sizeKey(s);
        if (!isVideoMode()) createSession();
    }

    public void setVideoSize(Size s) {
        videoSize = s;
        videoSizePref = sizeKey(s);
        List<Integer> f = fpsOptions(s);
        if (!f.contains(videoFps)) videoFps = f.contains(30) ? 30 : f.get(0);
        if (isVideoMode()) createSession();
    }

    public void restartSession() {
        createSession();
    }

    private synchronized void closeSession() {
        if (session != null) {
            try {
                session.close();
            } catch (Exception ignored) {
            }
            session = null;
        }
        if (jpegReader != null) {
            jpegReader.close();
            jpegReader = null;
        }
        if (rawReader != null) {
            rawReader.close();
            rawReader = null;
        }
        synchronized (rawLock) {
            for (Image i : rawImgs.values()) i.close();
            rawImgs.clear();
            rawRes.clear();
        }
        if (previewSurface != null) {
            previewSurface.release();
            previewSurface = null;
        }
        state = ST_PREVIEW;
    }

    private void createSession() {
        if (device == null || bg == null) return;
        closeSession();
        SurfaceTexture st = tv.getSurfaceTexture();
        if (st == null || map == null) return;
        try {
            boolean vid = isVideoMode();
            Size target = vid ? videoSize : photoSize;
            previewSize = choosePreview(target);
            st.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            final int pw = previewSize.getWidth(), ph = previewSize.getHeight();
            main.post(() -> tv.setAspect(pw, ph));
            previewSurface = new Surface(st);
            List<Surface> surfaces = new ArrayList<>();
            surfaces.add(previewSurface);
            if (!vid) {
                jpegReader = ImageReader.newInstance(photoSize.getWidth(), photoSize.getHeight(), ImageFormat.JPEG, 4);
                jpegReader.setOnImageAvailableListener(r -> onJpegAvailable(r), bg);
                surfaces.add(jpegReader.getSurface());
                if (rawEnabled && rawSupported) {
                    Size[] rs = map.getOutputSizes(ImageFormat.RAW_SENSOR);
                    Size rbest = rs[0];
                    for (Size s : rs) if (area(s) > area(rbest)) rbest = s;
                    rawReader = ImageReader.newInstance(rbest.getWidth(), rbest.getHeight(), ImageFormat.RAW_SENSOR, 3);
                    rawReader.setOnImageAvailableListener(r -> onRawAvailable(r), bg);
                    surfaces.add(rawReader.getSurface());
                }
            }
            final boolean hadRaw = rawReader != null;
            device.createCaptureSession(surfaces, new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession cs) {
                    if (device == null) return;
                    session = cs;
                    startRepeating(false);
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession cs) {
                    if (hadRaw) {
                        rawEnabled = false;
                        msg("RAW вместе с JPEG не поддерживается этой камерой — RAW выключен");
                        createSession();
                    } else {
                        msg("Не удалось настроить камеру для выбранного режима/разрешения");
                    }
                }
            }, bg);
        } catch (Exception e) {
            msg("Ошибка сессии: " + e.getMessage());
        }
    }

    private void startRepeating(boolean withRecorder) {
        try {
            CaptureRequest.Builder b = device.createCaptureRequest(
                    withRecorder ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW);
            b.addTarget(previewSurface);
            if (withRecorder && recSurface != null) b.addTarget(recSurface);
            applyControls(b, false);
            previewBuilder = b;
            session.setRepeatingRequest(b.build(), previewCb, bg);
        } catch (Exception e) {
            msg("Ошибка превью: " + e.getMessage());
        }
    }

    /** Применить текущие настройки к идущему превью. */
    public void refresh() {
        if (session == null || device == null || previewSurface == null) return;
        try {
            CaptureRequest.Builder b = device.createCaptureRequest(
                    recording ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW);
            b.addTarget(previewSurface);
            if (recording && recSurface != null) b.addTarget(recSurface);
            applyControls(b, false);
            previewBuilder = b;
            session.setRepeatingRequest(b.build(), previewCb, bg);
        } catch (Exception ignored) {
        }
    }

    private int aeModeForFlash() {
        if (isVideoMode()) return CameraMetadata.CONTROL_AE_MODE_ON;
        if (flashMode == 1 && has(aeModes, CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH))
            return CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH;
        if (flashMode == 2 && has(aeModes, CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH))
            return CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH;
        return CameraMetadata.CONTROL_AE_MODE_ON;
    }

    private void applyControls(CaptureRequest.Builder b, boolean still) {
        boolean vid = isVideoMode();
        boolean pro = mode == MODE_PRO;
        boolean manualAE = pro && manualExposure && expRange != null && isoRange != null;
        boolean manualAF = pro && manualFocus && minFocus > 0f;

        if (sceneMode > 0 && has(scenes, sceneMode) && !manualAE) {
            b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_USE_SCENE_MODE);
            b.set(CaptureRequest.CONTROL_SCENE_MODE, sceneMode);
        } else {
            b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
        }
        if (effectMode > 0 && has(effects, effectMode)) b.set(CaptureRequest.CONTROL_EFFECT_MODE, effectMode);

        // Фокус
        if (manualAF) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF);
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, Math.min(focusDiopter, minFocus));
        } else {
            int want = vid ? CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO : CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE;
            if (has(afModes, want)) b.set(CaptureRequest.CONTROL_AF_MODE, want);
            else if (has(afModes, CameraMetadata.CONTROL_AF_MODE_AUTO))
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO);
        }

        // Экспозиция
        if (manualAE) {
            long exp = Math.max(expRange.getLower(), Math.min(expRange.getUpper(), shutterNs));
            int s = Math.max(isoRange.getLower(), Math.min(isoRange.getUpper(), iso));
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF);
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp);
            b.set(CaptureRequest.SENSOR_SENSITIVITY, s);
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, Math.max(exp, 33_333_333L));
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, aeModeForFlash());
            if (evRange != null) {
                int ev = Math.max(evRange.getLower(), Math.min(evRange.getUpper(), evIndex));
                b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev);
            }
            if (aeLock && aeLockAvail) b.set(CaptureRequest.CONTROL_AE_LOCK, true);
        }
        if (flashMode == 3 && hasFlash) b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH);
        else b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF);

        if (has(awbModes, awbMode)) b.set(CaptureRequest.CONTROL_AWB_MODE, awbMode);

        if (vid && !manualAE) {
            Range<Integer> r = fpsRangeFor(videoFps);
            if (r != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, r);
        }

        // Стабилизация
        if (vid && stabilize && has(vstab, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON))
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON);
        if ((stabilize || !vid) && has(ois, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON))
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON);

        // Максимальное качество обработки (для фото)
        if (still) {
            if (has(nrModes, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY))
                b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY);
            if (has(edgeModes, CameraMetadata.EDGE_MODE_HIGH_QUALITY))
                b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_HIGH_QUALITY);
            if (has(hotModes, CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY))
                b.set(CaptureRequest.HOT_PIXEL_MODE, CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY);
            if (has(abModes, CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY))
                b.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY);
            if (has(shadeModes, CameraMetadata.SHADING_MODE_HIGH_QUALITY))
                b.set(CaptureRequest.SHADING_MODE, CameraMetadata.SHADING_MODE_HIGH_QUALITY);
            if (has(toneModes, CameraMetadata.TONEMAP_MODE_HIGH_QUALITY))
                b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_HIGH_QUALITY);
            if (has(distModes, CameraMetadata.DISTORTION_CORRECTION_MODE_HIGH_QUALITY))
                b.set(CaptureRequest.DISTORTION_CORRECTION_MODE, CameraMetadata.DISTORTION_CORRECTION_MODE_HIGH_QUALITY);
        }

        applyZoom(b);
    }

    private boolean ratioZoom() {
        return Build.VERSION.SDK_INT >= 30 && chars != null
                && chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null;
    }

    private void applyZoom(CaptureRequest.Builder b) {
        if (ratioZoom()) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom);
        } else if (zoom > 1.001f && activeArray != null) {
            b.set(CaptureRequest.SCALER_CROP_REGION, cropFor(zoom));
        }
    }

    private Rect cropFor(float z) {
        Rect a = activeArray;
        if (z <= 1f) return a;
        int cw = (int) (a.width() / z), ch = (int) (a.height() / z);
        int l = a.centerX() - cw / 2, t = a.centerY() - ch / 2;
        return new Rect(l, t, l + cw, t + ch);
    }

    public void setZoom(float z) {
        zoom = Math.max(zoomMin, Math.min(zoomMax, z));
        refresh();
    }

    // =====================================================================
    //  Фокус по касанию
    // =====================================================================
    /** u,v — нормализованные координаты касания (0..1) в портретном виде превью. */
    public void focusAt(float u, float v) {
        if (session == null || previewBuilder == null || activeArray == null) return;
        if (mode == MODE_PRO && manualFocus) return;
        try {
            float sx, sy;
            switch (sensorOrientation) {
                case 90: sx = v; sy = 1f - u; break;
                case 180: sx = 1f - u; sy = 1f - v; break;
                case 270: sx = 1f - v; sy = u; break;
                default: sx = u; sy = v; break;
            }
            Rect c = cropFor(zoom);
            int px = c.left + (int) (sx * c.width());
            int py = c.top + (int) (sy * c.height());
            int half = (int) (Math.min(c.width(), c.height()) * 0.08f);
            int x = Math.max(activeArray.left, Math.min(activeArray.right - 2 * half, px - half));
            int y = Math.max(activeArray.top, Math.min(activeArray.bottom - 2 * half, py - half));
            MeteringRectangle[] reg = new MeteringRectangle[]{new MeteringRectangle(x, y, 2 * half, 2 * half, 1000)};
            if (maxAf > 0) previewBuilder.set(CaptureRequest.CONTROL_AF_REGIONS, reg);
            if (maxAe > 0 && !(mode == MODE_PRO && manualExposure)) previewBuilder.set(CaptureRequest.CONTROL_AE_REGIONS, reg);
            previewBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL);
            session.capture(previewBuilder.build(), null, bg);
            previewBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START);
            session.capture(previewBuilder.build(), null, bg);
            previewBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
            session.setRepeatingRequest(previewBuilder.build(), previewCb, bg);
            bg.removeCallbacks(resumeAf);
            if (!afLock) bg.postDelayed(resumeAf, 3500);
        } catch (Exception ignored) {
        }
    }

    private final Runnable resumeAf = this::doResumeAf;

    private void doResumeAf() {
        if (afLock || session == null || previewBuilder == null) return;
        try {
            previewBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL);
            session.capture(previewBuilder.build(), null, bg);
            previewBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
            session.setRepeatingRequest(previewBuilder.build(), previewCb, bg);
        } catch (Exception ignored) {
        }
    }

    public void setLock(boolean lock) {
        aeLock = lock;
        afLock = lock;
        if (!lock && session != null && bg != null) {
            bg.removeCallbacks(resumeAf);
            bg.post(resumeAf);
        }
        if (lock && bg != null) bg.removeCallbacks(resumeAf);
        if (!lock) refresh();
        else {
            // сохранить блокировку AE в идущем запросе
            refresh();
        }
    }

    // =====================================================================
    //  Фото
    // =====================================================================
    private final CameraCaptureSession.CaptureCallback previewCb = new CameraCaptureSession.CaptureCallback() {
        private void process(CaptureResult r) {
            switch (state) {
                case ST_LOCK: {
                    Integer af = r.get(CaptureResult.CONTROL_AF_STATE);
                    if (af == null) {
                        state = ST_TAKEN;
                        captureStill();
                    } else if (af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
                            || af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED) {
                        Integer ae = r.get(CaptureResult.CONTROL_AE_STATE);
                        if (ae == null || ae == CaptureResult.CONTROL_AE_STATE_CONVERGED) {
                            state = ST_TAKEN;
                            captureStill();
                        } else {
                            runPrecapture();
                        }
                    }
                    break;
                }
                case ST_PRECAP: {
                    Integer ae = r.get(CaptureResult.CONTROL_AE_STATE);
                    if (ae == null || ae == CaptureResult.CONTROL_AE_STATE_PRECAPTURE
                            || ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED
                            || ae == CaptureResult.CONTROL_AE_STATE_CONVERGED) state = ST_NONPRECAP;
                    break;
                }
                case ST_NONPRECAP: {
                    Integer ae = r.get(CaptureResult.CONTROL_AE_STATE);
                    if (ae == null || ae != CaptureResult.CONTROL_AE_STATE_PRECAPTURE) {
                        state = ST_TAKEN;
                        captureStill();
                    }
                    break;
                }
                default:
                    break;
            }
        }

        @Override
        public void onCaptureProgressed(CameraCaptureSession s, CaptureRequest rq, CaptureResult pr) {
            process(pr);
        }

        @Override
        public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest rq, TotalCaptureResult r) {
            process(r);
        }
    };

    public void takePhoto() {
        if (session == null || device == null || isVideoMode() || jpegReader == null) return;
        if (state != ST_PREVIEW) return;
        burstRemaining = Math.max(0, burstCount - 1);
        startCaptureSequence();
    }

    private void startCaptureSequence() {
        try {
            boolean needAf = !(mode == MODE_PRO && manualFocus) && !afLock && has(afModes, CameraMetadata.CONTROL_AF_MODE_AUTO)
                    && minFocus > 0f;
            boolean needFlash = (flashMode == 1 || flashMode == 2) && hasFlash && !(mode == MODE_PRO && manualExposure);
            if (!needAf && !needFlash) {
                state = ST_TAKEN;
                captureStill();
                return;
            }
            if (needAf) {
                state = ST_LOCK;
                previewBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START);
                session.capture(previewBuilder.build(), previewCb, bg);
                previewBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
            } else {
                runPrecapture();
            }
            bg.postDelayed(() -> {
                if (state == ST_LOCK || state == ST_PRECAP || state == ST_NONPRECAP) {
                    state = ST_TAKEN;
                    captureStill();
                }
            }, 2000);
        } catch (Exception e) {
            state = ST_TAKEN;
            captureStill();
        }
    }

    private void runPrecapture() {
        try {
            state = ST_PRECAP;
            previewBuilder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START);
            session.capture(previewBuilder.build(), previewCb, bg);
            previewBuilder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE);
        } catch (Exception e) {
            state = ST_TAKEN;
            captureStill();
        }
    }

    private void captureStill() {
        if (device == null || session == null || jpegReader == null) {
            state = ST_PREVIEW;
            return;
        }
        try {
            CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            b.addTarget(jpegReader.getSurface());
            if (rawReader != null) b.addTarget(rawReader.getSurface());
            applyControls(b, true);
            lastJpegOrientation = jpegOrientation();
            b.set(CaptureRequest.JPEG_ORIENTATION, lastJpegOrientation);
            b.set(CaptureRequest.JPEG_QUALITY, (byte) jpegQuality);
            Location loc = lastLoc();
            if (loc != null) b.set(CaptureRequest.JPEG_GPS_LOCATION, loc);
            main.post(L::onShutter);
            session.capture(b.build(), new CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest rq, TotalCaptureResult r) {
                    if (rawReader != null) {
                        Long ts = r.get(CaptureResult.SENSOR_TIMESTAMP);
                        if (ts != null) {
                            synchronized (rawLock) {
                                rawRes.put(ts, r);
                                trySaveRaw();
                            }
                        }
                    }
                    afterStill();
                }

                @Override
                public void onCaptureFailed(CameraCaptureSession s, CaptureRequest rq, CaptureFailure f) {
                    msg("Снимок не удался");
                    afterStill();
                }
            }, bg);
        } catch (Exception e) {
            msg("Ошибка съёмки: " + e.getMessage());
            state = ST_PREVIEW;
        }
    }

    private void afterStill() {
        try {
            if (session == null || previewBuilder == null) return;
            if (!afLock) {
                previewBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL);
                session.capture(previewBuilder.build(), null, bg);
                previewBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
            }
            session.setRepeatingRequest(previewBuilder.build(), previewCb, bg);
        } catch (Exception ignored) {
        }
        state = ST_PREVIEW;
        if (burstRemaining > 0) {
            burstRemaining--;
            bg.postDelayed(() -> {
                if (state == ST_PREVIEW) startCaptureSequence();
            }, 120);
        }
    }

    private void onJpegAvailable(ImageReader r) {
        Image img = null;
        try {
            img = r.acquireNextImage();
            if (img == null) return;
            ByteBuffer buf = img.getPlanes()[0].getBuffer();
            byte[] data = new byte[buf.remaining()];
            buf.get(data);
            Uri u = saveBytes(data, "IMG_" + stamp() + ".jpg", "image/jpeg");
            if (u != null) main.post(() -> L.onPhotoSaved(u));
        } catch (Exception e) {
            msg("Ошибка сохранения фото: " + e.getMessage());
        } finally {
            if (img != null) img.close();
        }
    }

    private void onRawAvailable(ImageReader r) {
        try {
            Image img = r.acquireNextImage();
            if (img == null) return;
            synchronized (rawLock) {
                rawImgs.put(img.getTimestamp(), img);
                while (rawImgs.size() > 3) {
                    Map.Entry<Long, Image> e = rawImgs.pollFirstEntry();
                    e.getValue().close();
                }
                trySaveRaw();
            }
        } catch (Exception ignored) {
        }
    }

    private void trySaveRaw() {
        List<Long> done = new ArrayList<>();
        for (Long ts : rawImgs.keySet()) {
            TotalCaptureResult res = rawRes.get(ts);
            if (res == null) continue;
            Image img = rawImgs.get(ts);
            try {
                Uri u = newMedia(false, "RAW_" + stamp() + ".dng", "image/x-adobe-dng");
                if (u != null) {
                    try (OutputStream os = ctx.getContentResolver().openOutputStream(u)) {
                        DngCreator dng = new DngCreator(chars, res);
                        dng.setOrientation(exifOrientation(lastJpegOrientation));
                        dng.writeImage(os, img);
                        dng.close();
                    }
                    publish(u);
                }
            } catch (Exception e) {
                msg("Ошибка сохранения RAW: " + e.getMessage());
            } finally {
                img.close();
            }
            done.add(ts);
        }
        for (Long ts : done) {
            rawImgs.remove(ts);
            rawRes.remove(ts);
        }
    }

    private static int exifOrientation(int jpegOrientation) {
        switch (jpegOrientation) {
            case 90: return ExifInterface.ORIENTATION_ROTATE_90;
            case 180: return ExifInterface.ORIENTATION_ROTATE_180;
            case 270: return ExifInterface.ORIENTATION_ROTATE_270;
            default: return ExifInterface.ORIENTATION_NORMAL;
        }
    }

    /** Кадр из превью во время записи видео. */
    public void snapshot() {
        final Bitmap bmp = tv.getBitmap();
        if (bmp == null || bg == null) return;
        bg.post(() -> {
            try {
                Uri u = newMedia(false, "IMG_" + stamp() + "_snap.jpg", "image/jpeg");
                if (u == null) return;
                try (OutputStream os = ctx.getContentResolver().openOutputStream(u)) {
                    bmp.compress(Bitmap.CompressFormat.JPEG, 95, os);
                }
                publish(u);
                main.post(() -> L.onPhotoSaved(u));
            } catch (Exception e) {
                msg("Не удалось сохранить кадр");
            }
        });
    }

    // =====================================================================
    //  Видео / таймлапс
    // =====================================================================
    public long recordElapsedMs() {
        if (!recording) return 0;
        long now = paused ? pauseStart : SystemClock.elapsedRealtime();
        return now - recStart - pausedAccum;
    }

    private boolean wantAudio() {
        if (mode == MODE_TIMELAPSE || micMode == 2) return false;
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false;
        if (micMode == 0) {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null && am.isMusicActive()) {
                msg("Играет музыка — видео пишется без микрофона, чтобы музыка не прервалась");
                return false;
            }
        }
        return true;
    }

    private static MediaCodecInfo.VideoCapabilities videoCaps(String mime) {
        try {
            for (MediaCodecInfo ci : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (!ci.isEncoder()) continue;
                for (String t : ci.getSupportedTypes()) {
                    if (t.equalsIgnoreCase(mime)) {
                        MediaCodecInfo.VideoCapabilities vc = ci.getCapabilitiesForType(mime).getVideoCapabilities();
                        if (vc != null) return vc;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private boolean codecOk(String mime, Size s, int fps) {
        MediaCodecInfo.VideoCapabilities vc = videoCaps(mime);
        if (vc == null) return false;
        try {
            return vc.areSizeAndRateSupported(s.getWidth(), s.getHeight(), fps)
                    || vc.isSizeSupported(s.getWidth(), s.getHeight());
        } catch (Exception e) {
            return false;
        }
    }

    private int computeBitrate(boolean useHevc, Size s, int fps) {
        double bpp = useHevc ? 0.22 : 0.30;
        if (fps >= 60) bpp *= 0.8;
        long br = (long) (area(s) * (double) fps * bpp * bitrateFactor);
        br = Math.min(br, 250_000_000L);
        br = Math.max(br, 4_000_000L);
        MediaCodecInfo.VideoCapabilities vc = videoCaps(useHevc ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC);
        if (vc != null) {
            try {
                br = vc.getBitrateRange().clamp((int) Math.min(br, Integer.MAX_VALUE));
            } catch (Exception ignored) {
            }
        }
        return (int) br;
    }

    private boolean prepareRecorder() {
        boolean audio = wantAudio();
        boolean hevcOk = hevc && codecOk(MediaFormat.MIMETYPE_VIDEO_HEVC, videoSize, videoFps);
        videoUri = newMedia(true, "VID_" + stamp() + (mode == MODE_TIMELAPSE ? "_timelapse" : "") + ".mp4", "video/mp4");
        if (videoUri == null) {
            msg("Не удалось создать файл видео");
            return false;
        }
        try {
            videoPfd = ctx.getContentResolver().openFileDescriptor(videoUri, "w");
        } catch (Exception e) {
            msg("Не удалось открыть файл видео");
            return false;
        }
        for (int attempt = 0; attempt < 3; attempt++) {
            boolean useHevc = hevcOk && attempt == 0;
            boolean stereo = attempt < 2;
            MediaRecorder mr = new MediaRecorder();
            try {
                if (audio) mr.setAudioSource(MediaRecorder.AudioSource.MIC);
                mr.setVideoSource(MediaRecorder.VideoSource.SURFACE);
                mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
                mr.setOutputFile(videoPfd.getFileDescriptor());
                mr.setVideoEncodingBitRate(computeBitrate(useHevc, videoSize, videoFps));
                mr.setVideoFrameRate(videoFps);
                if (mode == MODE_TIMELAPSE) mr.setCaptureRate(timelapseRate);
                mr.setVideoSize(videoSize.getWidth(), videoSize.getHeight());
                mr.setVideoEncoder(useHevc ? MediaRecorder.VideoEncoder.HEVC : MediaRecorder.VideoEncoder.H264);
                if (audio) {
                    mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                    mr.setAudioEncodingBitRate(256_000);
                    mr.setAudioSamplingRate(48_000);
                    mr.setAudioChannels(stereo ? 2 : 1);
                }
                mr.setOrientationHint(jpegOrientation());
                Location loc = lastLoc();
                if (loc != null) mr.setLocation((float) loc.getLatitude(), (float) loc.getLongitude());
                mr.prepare();
                recorder = mr;
                return true;
            } catch (Exception e) {
                try {
                    mr.release();
                } catch (Exception ignored) {
                }
            }
        }
        discardVideo();
        msg("Эта камера не поддерживает выбранные параметры видео. Попробуйте меньшее разрешение или другую частоту кадров");
        return false;
    }

    private void discardVideo() {
        closePfd();
        if (videoUri != null) {
            try {
                ctx.getContentResolver().delete(videoUri, null, null);
            } catch (Exception ignored) {
            }
            videoUri = null;
        }
    }

    private void closePfd() {
        if (videoPfd != null) {
            try {
                videoPfd.close();
            } catch (Exception ignored) {
            }
            videoPfd = null;
        }
    }

    public void startRecording() {
        if (device == null || recording || !isVideoMode() || bg == null) return;
        bg.post(() -> {
            try {
                closeSession();
                if (!prepareRecorder()) {
                    createSession();
                    return;
                }
                SurfaceTexture st = tv.getSurfaceTexture();
                previewSize = choosePreview(videoSize);
                st.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
                final int pw = previewSize.getWidth(), ph = previewSize.getHeight();
                main.post(() -> tv.setAspect(pw, ph));
                previewSurface = new Surface(st);
                recSurface = recorder.getSurface();
                List<Surface> surfaces = new ArrayList<>();
                surfaces.add(previewSurface);
                surfaces.add(recSurface);
                device.createCaptureSession(surfaces, new CameraCaptureSession.StateCallback() {
                    @Override
                    public void onConfigured(CameraCaptureSession cs) {
                        if (device == null) return;
                        session = cs;
                        recording = true;
                        paused = false;
                        pausedAccum = 0;
                        startRepeating(true);
                        try {
                            recorder.start();
                            recStart = SystemClock.elapsedRealtime();
                            main.post(() -> L.onRecordingState(true));
                        } catch (Exception e) {
                            recording = false;
                            msg("Не удалось начать запись: " + e.getMessage());
                            releaseRecorder(true);
                            createSession();
                        }
                    }

                    @Override
                    public void onConfigureFailed(CameraCaptureSession cs) {
                        msg("Камера не смогла настроить запись в таком разрешении. Выберите меньшее.");
                        releaseRecorder(true);
                        createSession();
                    }
                }, bg);
            } catch (Exception e) {
                msg("Ошибка записи: " + e.getMessage());
                releaseRecorder(true);
                createSession();
            }
        });
    }

    private void releaseRecorder(boolean deleteFile) {
        if (recorder != null) {
            try {
                recorder.reset();
                recorder.release();
            } catch (Exception ignored) {
            }
            recorder = null;
        }
        recSurface = null;
        if (deleteFile) discardVideo();
        else closePfd();
    }

    public void stopRecording() {
        if (!recording) return;
        recording = false;
        paused = false;
        boolean ok = true;
        try {
            if (session != null) {
                session.stopRepeating();
                session.abortCaptures();
            }
        } catch (Exception ignored) {
        }
        try {
            recorder.stop();
        } catch (RuntimeException e) {
            ok = false;
        }
        Uri u = videoUri;
        releaseRecorder(!ok);
        if (ok && u != null) {
            publish(u);
            videoUri = null;
            main.post(() -> L.onVideoSaved(u));
        } else {
            msg("Запись слишком короткая и не сохранена");
        }
        main.post(() -> L.onRecordingState(false));
        if (bg != null) bg.post(this::createSession);
    }

    /** @return true, если после вызова запись на паузе */
    public boolean togglePause() {
        if (!recording || recorder == null) return false;
        try {
            if (paused) {
                recorder.resume();
                pausedAccum += SystemClock.elapsedRealtime() - pauseStart;
                paused = false;
            } else {
                recorder.pause();
                pauseStart = SystemClock.elapsedRealtime();
                paused = true;
            }
        } catch (Exception e) {
            msg("Пауза недоступна");
        }
        return paused;
    }

    // =====================================================================
    //  Хранилище
    // =====================================================================
    private Uri newMedia(boolean video, String name, String mime) {
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/ProCam");
            v.put(MediaStore.MediaColumns.DATE_TAKEN, System.currentTimeMillis());
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri coll = video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
            return ctx.getContentResolver().insert(coll, v);
        } catch (Exception e) {
            return null;
        }
    }

    private void publish(Uri u) {
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.IS_PENDING, 0);
            ctx.getContentResolver().update(u, v, null, null);
        } catch (Exception ignored) {
        }
    }

    private Uri saveBytes(byte[] data, String name, String mime) throws Exception {
        Uri u = newMedia(false, name, mime);
        if (u == null) throw new Exception("MediaStore недоступен");
        ContentResolver cr = ctx.getContentResolver();
        try (OutputStream os = cr.openOutputStream(u)) {
            os.write(data);
            os.flush();
        }
        publish(u);
        return u;
    }

    private static String stamp() {
        return new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date());
    }

    private Location lastLoc() {
        if (!geotag) return null;
        if (ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
                && ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED)
            return null;
        try {
            LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            Location best = null;
            for (String p : lm.getProviders(true)) {
                Location l = lm.getLastKnownLocation(p);
                if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
            }
            return best;
        } catch (SecurityException e) {
            return null;
        }
    }

    // =====================================================================
    //  Утилиты
    // =====================================================================
    private int jpegOrientation() {
        int dev = ((deviceOrientation + 45) / 90 * 90) % 360;
        if (front) dev = -dev;
        return (sensorOrientation + dev + 360) % 360;
    }

    private void msg(String m) {
        main.post(() -> L.onMessage(m));
    }

    private static int[] nz(int[] a) {
        return a == null ? new int[0] : a;
    }

    private static boolean has(int[] arr, int v) {
        if (arr == null) return false;
        for (int a : arr) if (a == v) return true;
        return false;
    }

    // ---------- названия для UI ----------
    public static String sceneName(int s) {
        switch (s) {
            case CameraMetadata.CONTROL_SCENE_MODE_HDR: return "HDR";
            case CameraMetadata.CONTROL_SCENE_MODE_NIGHT: return "Ночь";
            case CameraMetadata.CONTROL_SCENE_MODE_NIGHT_PORTRAIT: return "Ночной портрет";
            case CameraMetadata.CONTROL_SCENE_MODE_PORTRAIT: return "Портрет";
            case CameraMetadata.CONTROL_SCENE_MODE_LANDSCAPE: return "Пейзаж";
            case CameraMetadata.CONTROL_SCENE_MODE_ACTION: return "Движение";
            case CameraMetadata.CONTROL_SCENE_MODE_SPORTS: return "Спорт";
            case CameraMetadata.CONTROL_SCENE_MODE_BEACH: return "Пляж";
            case CameraMetadata.CONTROL_SCENE_MODE_SNOW: return "Снег";
            case CameraMetadata.CONTROL_SCENE_MODE_SUNSET: return "Закат";
            case CameraMetadata.CONTROL_SCENE_MODE_STEADYPHOTO: return "Без дрожания";
            case CameraMetadata.CONTROL_SCENE_MODE_FIREWORKS: return "Салют";
            case CameraMetadata.CONTROL_SCENE_MODE_PARTY: return "Вечеринка";
            case CameraMetadata.CONTROL_SCENE_MODE_CANDLELIGHT: return "Свечи";
            case CameraMetadata.CONTROL_SCENE_MODE_THEATRE: return "Театр";
            case CameraMetadata.CONTROL_SCENE_MODE_BARCODE: return "Штрихкод";
            default: return "Сцена " + s;
        }
    }

    public static String effectName(int e) {
        switch (e) {
            case CameraMetadata.CONTROL_EFFECT_MODE_MONO: return "Ч/Б";
            case CameraMetadata.CONTROL_EFFECT_MODE_NEGATIVE: return "Негатив";
            case CameraMetadata.CONTROL_EFFECT_MODE_SOLARIZE: return "Соляризация";
            case CameraMetadata.CONTROL_EFFECT_MODE_SEPIA: return "Сепия";
            case CameraMetadata.CONTROL_EFFECT_MODE_POSTERIZE: return "Постеризация";
            case CameraMetadata.CONTROL_EFFECT_MODE_WHITEBOARD: return "Белая доска";
            case CameraMetadata.CONTROL_EFFECT_MODE_BLACKBOARD: return "Чёрная доска";
            case CameraMetadata.CONTROL_EFFECT_MODE_AQUA: return "Аква";
            default: return "Эффект " + e;
        }
    }

    public static String awbName(int m) {
        switch (m) {
            case CameraMetadata.CONTROL_AWB_MODE_AUTO: return "Авто";
            case CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT: return "Лампа";
            case CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT: return "Люминесц.";
            case CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT: return "Тёплая люм.";
            case CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT: return "Дневной";
            case CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT: return "Облачно";
            case CameraMetadata.CONTROL_AWB_MODE_TWILIGHT: return "Сумерки";
            case CameraMetadata.CONTROL_AWB_MODE_SHADE: return "Тень";
            default: return "Режим " + m;
        }
    }

    /** Список режимов БС, пригодных для выбора (без OFF). */
    public List<Integer> awbList() {
        List<Integer> l = new ArrayList<>();
        for (int m : awbModes) if (m != CameraMetadata.CONTROL_AWB_MODE_OFF) l.add(m);
        return l;
    }

    public List<Integer> sceneList() {
        List<Integer> l = new ArrayList<>();
        for (int s : scenes) {
            if (s == CameraMetadata.CONTROL_SCENE_MODE_DISABLED || s == CameraMetadata.CONTROL_SCENE_MODE_FACE_PRIORITY
                    || s == CameraMetadata.CONTROL_SCENE_MODE_HIGH_SPEED_VIDEO) continue;
            l.add(s);
        }
        return l;
    }

    public List<Integer> effectList() {
        List<Integer> l = new ArrayList<>();
        for (int e : effects) if (e != CameraMetadata.CONTROL_EFFECT_MODE_OFF) l.add(e);
        return l;
    }
}
