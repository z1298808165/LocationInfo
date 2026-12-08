package com.locationinfo.probe;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.TotalCaptureResult;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Gravity;
import android.view.TextureView;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 虚拟摄像头的端到端验证页。
 *
 * <p>用法（adb 启动，用 extra 选路径）： ``` adb shell am start -n com.locationinfo.probe/.CameraProbeActivity
 * # Camera2 只预览 adb shell am start -n com.locationinfo.probe/.CameraProbeActivity --es api 1 #
 * Camera1 预览 + 拍照 adb shell am start -n com.locationinfo.probe/.CameraProbeActivity --es photo 1 #
 * Camera2 额外抓 JPEG ```
 *
 * <p>**在模拟器上不要用 `photo 1`**：这个 AVD 的相机 HAL 给 `ImageReader(JPEG)` 的 BLOB 缓冲区几何不对， 一旦 `getPlanes()`
 * 就会触发 `Abort message: 'RGBA override BLOB format buffer should have height == width'` 直接
 * SIGABRT（关掉本模块也一样崩，属于模拟器问题）。Camera1 的 `takePicture` 不走那条路径，可以用来验拍照。
 *
 * <p>判断方法（外部）： 1. 预览：TextureView 区域被替换后会显示模块选中的素材（例如纯品红图）→ 截图取样看像素； 2. 拍照：日志打印 JPEG 字节数与开头 4
 * 个字节（`FF D8 FF E0` = JPEG 头），内容靠外部落盘比对。
 *
 * <p>日志 tag：`ProbeCam`。
 */
public class CameraProbeActivity extends Activity
    implements TextureView.SurfaceTextureListener, android.view.SurfaceHolder.Callback {

  private static final String TAG = "ProbeCam";

  private TextureView textureView;
  private TextView status;
  private HandlerThread background;
  private Handler handler;

  // Camera2
  private CameraDevice device;
  private CameraCaptureSession session;
  private ImageReader jpegReader;
  private CaptureRequest.Builder requestBuilder;

  // Camera1
  private Camera camera1;

  private boolean useCamera1;
  private boolean wantPhoto;
  private boolean wantRecord;

  /** `--es config 1`：用 `OutputConfiguration` 重载建会话（覆盖 mSurface / mSurfaces 反射改写那条路径）。 */
  private boolean wantConfig;

  /** `--es dual 1`：会话里放两路预览输出（验证「多路输出共用一份素材字节」那条分支）。 */
  private boolean wantDual;

  private android.graphics.SurfaceTexture dualTexture;
  private android.view.Surface dualSurface;

  private android.media.MediaRecorder recorder;
  private android.view.Surface recorderSurface;
  private boolean useSurfaceView;
  private android.view.SurfaceView surfaceView;
  private int captures = 0;

  @Override
  protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    useCamera1 = "1".equals(getIntent().getStringExtra("api"));
    wantPhoto = "1".equals(getIntent().getStringExtra("photo"));
    wantRecord = "1".equals(getIntent().getStringExtra("record"));
    wantConfig = "1".equals(getIntent().getStringExtra("config"));
    wantDual = "1".equals(getIntent().getStringExtra("dual"));
    useSurfaceView = "surface".equals(getIntent().getStringExtra("view"));
    Log.i(
        TAG,
        "mode camera1="
            + useCamera1
            + " photo="
            + wantPhoto
            + " record="
            + wantRecord
            + " config="
            + wantConfig
            + " sdk="
            + android.os.Build.VERSION.SDK_INT);

    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    if (useSurfaceView) {
      surfaceView = new android.view.SurfaceView(this);
      surfaceView.getHolder().addCallback(this);
      root.addView(
          surfaceView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 3f));
    } else {
      textureView = new TextureView(this);
      textureView.setSurfaceTextureListener(this);
      root.addView(
          textureView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 3f));
    }
    status = new TextView(this);
    status.setTextColor(Color.BLACK);
    status.setGravity(Gravity.START);
    status.setPadding(24, 24, 24, 24);
    status.setText("等待相机…（camera1=" + useCamera1 + "）");
    root.addView(status, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
    setContentView(root);
    background = new HandlerThread("ProbeCam");
    background.start();
    handler = new Handler(background.getLooper());
  }

  @Override
  protected void onDestroy() {
    closeCamera();
    if (background != null) {
      background.quitSafely();
    }
    super.onDestroy();
  }

  @Override
  public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
    Log.i(TAG, "surface available " + width + "x" + height);
    if (useCamera1) {
      openCamera1(surface);
    } else {
      openCamera2(surface);
    }
  }

  @Override
  public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
    Log.i(TAG, "surface size changed " + width + "x" + height);
  }

  @Override
  public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
    return true;
  }

  @Override
  public void onSurfaceTextureUpdated(SurfaceTexture surface) {
    // 每帧都来，不打印
  }

  // ------------------------------------------------------------------ SurfaceHolder（SurfaceView）

  @Override
  public void surfaceCreated(android.view.SurfaceHolder holder) {
    holder.setFixedSize(1280, 720);
    Log.i(
        TAG,
        "surfaceCreated holder=" + holder.getSurface() + " valid=" + holder.getSurface().isValid());
    if (useCamera1) {
      openCamera1Holder(holder);
    } else {
      openCamera2Surface(holder.getSurface());
    }
  }

  @Override
  public void surfaceChanged(android.view.SurfaceHolder holder, int format, int width, int height) {
    Log.i(TAG, "surfaceChanged " + width + "x" + height + " format=" + format);
  }

  @Override
  public void surfaceDestroyed(android.view.SurfaceHolder holder) {
    Log.i(TAG, "surfaceDestroyed");
  }

  /** Camera1 + SurfaceHolder：走 setPreviewDisplay 那条路（模块要换成假 holder）。 */
  private void openCamera1Holder(android.view.SurfaceHolder holder) {
    try {
      Camera camera = Camera.open(0);
      camera1 = camera;
      Camera.Size size = camera.getParameters().getPreviewSize();
      Log.i(TAG, "camera1(holder) opened previewSize=" + size.width + "x" + size.height);
      camera.setPreviewDisplay(holder);
      camera.startPreview();
      Log.i(TAG, "camera1(holder) preview started");
      setStatus("Camera1 + SurfaceView 预览中" + (wantPhoto ? " · 3 秒后拍照" : ""));
      if (wantPhoto) {
        handler.postDelayed(this::takePicture1, 3000L);
      }
    } catch (Throwable t) {
      Log.e(TAG, "openCamera1Holder failed", t);
      setStatus("Camera1(holder) 打开失败：" + t);
    }
  }

  /** Camera2 + SurfaceView 的 Surface。 */
  private void openCamera2Surface(android.view.Surface preview) {
    try {
      CameraManager manager = (CameraManager) getSystemService(CAMERA_SERVICE);
      String id = manager.getCameraIdList()[0];
      Log.i(TAG, "camera2(surface) open id=" + id);
      manager.openCamera(
          id,
          new CameraDevice.StateCallback() {
            @Override
            public void onOpened(CameraDevice camera) {
              Log.i(TAG, "camera2(surface) opened");
              device = camera;
              try {
                // createCaptureRequest 会抛 CameraAccessException：必须包在 try 里
                requestBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                requestBuilder.addTarget(preview);
                camera.createCaptureSession(
                    java.util.Collections.singletonList(preview),
                    new CameraCaptureSession.StateCallback() {
                      @Override
                      public void onConfigured(CameraCaptureSession configured) {
                        Log.i(TAG, "camera2(surface) session configured");
                        session = configured;
                        try {
                          configured.setRepeatingRequest(requestBuilder.build(), null, handler);
                          Log.i(TAG, "camera2(surface) repeating request set");
                        } catch (Throwable t) {
                          Log.e(TAG, "setRepeatingRequest failed", t);
                        }
                        setStatus("Camera2 + SurfaceView 预览中");
                      }

                      @Override
                      public void onConfigureFailed(CameraCaptureSession failed) {
                        Log.e(TAG, "camera2(surface) configure failed");
                        setStatus("SurfaceView 会话创建失败");
                      }
                    },
                    handler);
              } catch (Throwable t) {
                Log.e(TAG, "createCaptureSession(surface) failed", t);
              }
            }

            @Override
            public void onDisconnected(CameraDevice camera) {
              Log.w(TAG, "camera2(surface) disconnected");
              camera.close();
            }

            @Override
            public void onError(CameraDevice camera, int error) {
              Log.e(TAG, "camera2(surface) error " + error);
              camera.close();
            }
          },
          handler);
    } catch (Throwable t) {
      Log.e(TAG, "openCamera2Surface failed", t);
      setStatus("Camera2(surface) 打开失败：" + t);
    }
  }

  // ------------------------------------------------------------------ Camera1

  private void openCamera1(SurfaceTexture surface) {
    try {
      Camera camera = Camera.open(0);
      camera1 = camera;
      Camera.Parameters parameters = camera.getParameters();
      Camera.Size size = parameters.getPreviewSize();
      Log.i(TAG, "camera1 opened previewSize=" + size.width + "x" + size.height);
      surface.setDefaultBufferSize(size.width, size.height);
      camera.setPreviewTexture(surface);
      camera.startPreview();
      Log.i(TAG, "camera1 preview started");
      setStatus("Camera1 预览中" + (wantPhoto ? " · 3 秒后拍照" : ""));
      if (wantPhoto) {
        handler.postDelayed(this::takePicture1, 3000L);
      }
    } catch (Throwable t) {
      Log.e(TAG, "openCamera1 failed", t);
      setStatus("Camera1 打开失败：" + t);
    }
  }

  private void takePicture1() {
    Camera camera = camera1;
    if (camera == null) {
      return;
    }
    try {
      camera.takePicture(
          null,
          null,
          (data, cam) -> {
            String hex = head(data);
            captures++;
            String saved = saveShot(data, captures);
            Log.i(
                TAG,
                "camera1 jpeg #"
                    + captures
                    + " bytes="
                    + data.length
                    + " head="
                    + hex
                    + " mean="
                    + meanRgb(data)
                    + (saved.isEmpty() ? "" : " saved=" + saved));
            setStatus("Camera1 拍照 " + data.length + " 字节 · head " + hex);
            // 连拍三次，便于外部确认每次都替换成功
            if (captures < 3) {
              try {
                cam.startPreview();
              } catch (Throwable ignored) {
              }
              handler.postDelayed(this::takePicture1, 1500L);
            }
          });
      Log.i(TAG, "camera1 takePicture called");
    } catch (Throwable t) {
      Log.e(TAG, "takePicture1 failed", t);
    }
  }

  // ------------------------------------------------------------------ Camera2

  private void openCamera2(SurfaceTexture surface) {
    try {
      CameraManager manager = (CameraManager) getSystemService(CAMERA_SERVICE);
      String id = manager.getCameraIdList()[0];
      CameraCharacteristics characteristics = manager.getCameraCharacteristics(id);
      Log.i(
          TAG,
          "camera2 open id="
              + id
              + " facing="
              + characteristics.get(CameraCharacteristics.LENS_FACING));
      surface.setDefaultBufferSize(1280, 720);
      android.view.Surface preview = new android.view.Surface(surface);
      List<android.view.Surface> outputs = new ArrayList<>();
      outputs.add(preview);

      if (wantDual) {
        // 第二路预览输出：让「多路输出共用一份素材字节」那条分支真正被走到
        dualTexture = new SurfaceTexture(false);
        dualTexture.setDefaultBufferSize(1280, 720);
        dualSurface = new android.view.Surface(dualTexture);
        outputs.add(dualSurface);
        Log.i(TAG, "camera2 dual preview output added");
      }

      if (wantPhoto) {
        jpegReader = ImageReader.newInstance(1280, 720, ImageFormat.JPEG, 2);
        jpegReader.setOnImageAvailableListener(this::onJpegAvailable, handler);
        outputs.add(jpegReader.getSurface());
      }
      if (wantRecord) {
        recorderSurface = prepareRecorder();
        if (recorderSurface != null) {
          outputs.add(recorderSurface);
        }
      }

      manager.openCamera(
          id,
          new CameraDevice.StateCallback() {
            @Override
            public void onOpened(CameraDevice camera) {
              Log.i(TAG, "camera2 opened");
              device = camera;
              createSession2(preview, outputs);
            }

            @Override
            public void onDisconnected(CameraDevice camera) {
              Log.w(TAG, "camera2 disconnected");
              camera.close();
              device = null;
            }

            @Override
            public void onError(CameraDevice camera, int error) {
              Log.e(TAG, "camera2 error " + error);
              camera.close();
              device = null;
            }
          },
          handler);
    } catch (Throwable t) {
      Log.e(TAG, "openCamera2 failed", t);
      setStatus("Camera2 打开失败：" + t);
    }
  }

  private void onJpegAvailable(ImageReader reader) {
    Image image = null;
    try {
      image = reader.acquireLatestImage();
      if (image == null) {
        return;
      }
      ByteBuffer buffer = image.getPlanes()[0].getBuffer();
      byte[] all = new byte[buffer.remaining()];
      buffer.get(all);
      captures++;
      String saved = saveShot(all, captures);
      Log.i(
          TAG,
          "camera2 jpeg #"
              + captures
              + " width="
              + image.getWidth()
              + " height="
              + image.getHeight()
              + " bytes="
              + all.length
              + " head="
              + head(all)
              + " mean="
              + meanRgb(all)
              + (saved.isEmpty() ? "" : " saved=" + saved));
      setStatus("Camera2 JPEG " + all.length + " 字节 · head " + head(all));
    } catch (Throwable t) {
      Log.e(TAG, "acquire jpeg failed", t);
    } finally {
      if (image != null) {
        image.close();
      }
    }
  }

  private void createSession2(android.view.Surface preview, List<android.view.Surface> outputs) {
    try {
      requestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
      requestBuilder.addTarget(preview);
      if (dualSurface != null) {
        requestBuilder.addTarget(dualSurface);
      }
      if (recorderSurface != null) {
        requestBuilder.addTarget(recorderSurface);
      }
      CameraCaptureSession.StateCallback stateCallback =
          new CameraCaptureSession.StateCallback() {
            @Override
            public void onConfigured(CameraCaptureSession configured) {
              Log.i(TAG, "camera2 session configured outputs=" + outputs.size());
              session = configured;
              try {
                configured.setRepeatingRequest(requestBuilder.build(), null, handler);
                Log.i(TAG, "camera2 repeating request set");
              } catch (Throwable t) {
                Log.e(TAG, "setRepeatingRequest failed", t);
              }
              setStatus("Camera2 预览中" + (wantPhoto ? " · 每 3 秒抓一张" : ""));
              if (wantPhoto) {
                scheduleCapture2();
              }
              if (wantRecord) {
                startRecording();
              }
            }

            @Override
            public void onConfigureFailed(CameraCaptureSession failed) {
              Log.e(TAG, "camera2 session configure failed");
              setStatus("会话创建失败");
            }
          };
      if (wantConfig) {
        // --es config 1：走 SessionConfiguration（内部是一批 OutputConfiguration），
        // 覆盖「mSurface / mSurfaces 反射改写」那条路径 —— MIUI 相机用的就是它
        List<android.hardware.camera2.params.OutputConfiguration> configs = new ArrayList<>();
        for (android.view.Surface surface : outputs) {
          configs.add(new android.hardware.camera2.params.OutputConfiguration(surface));
        }
        java.util.concurrent.Executor executor = handler::post;
        android.hardware.camera2.params.SessionConfiguration sessionConfig =
            new android.hardware.camera2.params.SessionConfiguration(
                android.hardware.camera2.params.SessionConfiguration.SESSION_REGULAR,
                configs,
                executor,
                stateCallback);
        Log.i(
            TAG,
            "camera2 createCaptureSession(SessionConfiguration, OutputConfiguration x"
                + configs.size()
                + ")");
        device.createCaptureSession(sessionConfig);
      } else {
        device.createCaptureSession(outputs, stateCallback, handler);
      }
    } catch (Throwable t) {
      Log.e(TAG, "createSession2 failed", t);
      setStatus("建会话失败：" + t);
    }
  }

  private void scheduleCapture2() {
    handler.postDelayed(
        new Runnable() {
          @Override
          public void run() {
            if (session == null || device == null || jpegReader == null) {
              return;
            }
            try {
              CaptureRequest.Builder still =
                  device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
              still.addTarget(jpegReader.getSurface());
              session.capture(
                  still.build(),
                  new CameraCaptureSession.CaptureCallback() {
                    @Override
                    public void onCaptureCompleted(
                        CameraCaptureSession s, CaptureRequest r, TotalCaptureResult result) {
                      Log.i(TAG, "camera2 capture completed");
                    }
                  },
                  handler);
            } catch (Throwable t) {
              Log.e(TAG, "capture failed", t);
            }
            handler.postDelayed(this, 3000L);
          }
        },
        1000L);
  }

  // ------------------------------------------------------------------ common

  /** 录像：MediaRecorder 的输出 Surface 也放进会话（和预览同一条请求），5 秒后停止并落盘。 */
  private android.view.Surface prepareRecorder() {
    try {
      java.io.File dir = new java.io.File(getFilesDir(), "clips");
      if (!dir.exists() && !dir.mkdirs()) {
        return null;
      }
      java.io.File out = new java.io.File(dir, "clip1.mp4");
      if (out.exists() && !out.delete()) {
        return null;
      }
      android.media.MediaRecorder r = new android.media.MediaRecorder();
      r.setVideoSource(android.media.MediaRecorder.VideoSource.SURFACE);
      r.setOutputFormat(android.media.MediaRecorder.OutputFormat.MPEG_4);
      r.setVideoEncoder(android.media.MediaRecorder.VideoEncoder.H264);
      r.setVideoSize(1280, 720);
      r.setVideoFrameRate(30);
      r.setOutputFile(out.getAbsolutePath());
      r.prepare();
      recorder = r;
      Log.i(TAG, "recorder prepared -> " + out.getAbsolutePath());
      return r.getSurface();
    } catch (Throwable t) {
      Log.e(TAG, "prepareRecorder failed", t);
      setStatus("录像准备失败：" + t);
      return null;
    }
  }

  private void startRecording() {
    if (recorder == null) {
      return;
    }
    try {
      recorder.start();
      Log.i(TAG, "recorder started");
      setStatus("录像中（5 秒）…");
      handler.postDelayed(this::stopRecording, 5000L);
    } catch (Throwable t) {
      Log.e(TAG, "recorder.start failed", t);
      setStatus("录像启动失败：" + t);
    }
  }

  private void stopRecording() {
    try {
      recorder.stop();
      recorder.reset();
      recorder.release();
      recorder = null;
      java.io.File out = new java.io.File(new java.io.File(getFilesDir(), "clips"), "clip1.mp4");
      Log.i(TAG, "recorder stopped bytes=" + out.length());
      setStatus("录像完成：" + out.length() + " 字节");
    } catch (Throwable t) {
      Log.e(TAG, "recorder.stop failed", t);
      setStatus("录像停止失败：" + t);
    }
  }

  private void closeCamera() {
    try {
      if (session != null) {
        session.close();
        session = null;
      }
      if (device != null) {
        device.close();
        device = null;
      }
      if (jpegReader != null) {
        jpegReader.close();
        jpegReader = null;
      }
      if (dualSurface != null) {
        dualSurface.release();
        dualSurface = null;
      }
      if (dualTexture != null) {
        dualTexture.release();
        dualTexture = null;
      }
      if (camera1 != null) {
        camera1.stopPreview();
        camera1.release();
        camera1 = null;
      }
    } catch (Throwable t) {
      Log.w(TAG, "closeCamera failed", t);
    }
  }

  /** 把拍到的 JPEG 落到私有目录，方便 `adb pull` / `run-as cat` 出来看内容。 */
  private String saveShot(byte[] data, int index) {
    try {
      java.io.File dir = new java.io.File(getFilesDir(), "shots");
      if (!dir.exists() && !dir.mkdirs()) {
        return "";
      }
      java.io.File file = new java.io.File(dir, "shot" + index + ".jpg");
      try (java.io.FileOutputStream out = new java.io.FileOutputStream(file)) {
        out.write(data);
      }
      return file.getAbsolutePath();
    } catch (Throwable t) {
      Log.w(TAG, "saveShot failed", t);
      return "";
    }
  }

  /** 解码拍到的 JPEG 并算平均色：素材是一张纯色图时，`255,0,255` 就说明替换成功。 */
  private static String meanRgb(byte[] data) {
    try {
      android.graphics.Bitmap bitmap =
          android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length);
      if (bitmap == null) {
        return "decode-failed";
      }
      long r = 0;
      long g = 0;
      long b = 0;
      long n = 0;
      for (int y = 0; y < bitmap.getHeight(); y += 8) {
        for (int x = 0; x < bitmap.getWidth(); x += 8) {
          int color = bitmap.getPixel(x, y);
          r += (color >> 16) & 0xFF;
          g += (color >> 8) & 0xFF;
          b += color & 0xFF;
          n++;
        }
      }
      bitmap.recycle();
      return (r / n) + "," + (g / n) + "," + (b / n) + " (" + n + " samples)";
    } catch (Throwable t) {
      return "error:" + t;
    }
  }

  private static String head(byte[] data) {
    int n = Math.min(4, data.length);
    StringBuilder builder = new StringBuilder();
    for (int i = 0; i < n; i++) {
      builder.append(String.format(Locale.US, "%02X ", data[i]));
    }
    return builder.toString().trim();
  }

  private void setStatus(String text) {
    runOnUiThread(() -> status.setText(text));
  }
}
