package com.example.fogvision;

import android.Manifest;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.os.Bundle;
import android.widget.CompoundButton;
import android.widget.ImageView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.core.content.ContextCompat;

import com.google.common.util.concurrent.ListenableFuture;

import java.nio.ByteBuffer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private static final int TARGET_W = 480;
    private static final int TARGET_H = 360;

    private ImageView imageView;
    private Switch fogSwitch;
    private SeekBar strengthBar;
    private TextView statusText;

    private final ExecutorService analysisExecutor = Executors.newSingleThreadExecutor();

    // Read on the analysis thread, written on the UI thread.
    private volatile boolean fogRemovalOn = true;
    private volatile int strengthProgress = 45;

    private DehazeProcessor processor;
    private int processorStrength = -1;

    private int[] argbIn;
    private int[] argbOut;

    private int framesThisSecond = 0;
    private long secondStart = 0L;

    private final ActivityResultLauncher<String> cameraPermission =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted) {
                    startCamera();
                } else {
                    Toast.makeText(this, R.string.camera_denied, Toast.LENGTH_LONG).show();
                    statusText.setText(R.string.camera_denied);
                }
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        imageView = findViewById(R.id.preview_image);
        fogSwitch = findViewById(R.id.fog_switch);
        strengthBar = findViewById(R.id.strength_bar);
        statusText = findViewById(R.id.status_text);

        fogSwitch.setChecked(fogRemovalOn);
        fogSwitch.setOnCheckedChangeListener((CompoundButton b, boolean checked) -> fogRemovalOn = checked);

        strengthBar.setProgress(strengthProgress);
        strengthBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                strengthProgress = p;
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED) {
            startCamera();
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA);
        }
    }

    private void startCamera() {
        ListenableFuture<ProcessCameraProvider> future = ProcessCameraProvider.getInstance(this);
        future.addListener(() -> {
            try {
                ProcessCameraProvider provider = future.get();

                ImageAnalysis analysis = new ImageAnalysis.Builder()
                        .setTargetResolution(new android.util.Size(TARGET_W, TARGET_H))
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                        .build();
                analysis.setAnalyzer(analysisExecutor, this::analyze);

                provider.unbindAll();
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, analysis);
                statusText.setText(R.string.camera_running);
            } catch (Exception e) {
                statusText.setText(getString(R.string.camera_error, e.getMessage()));
            }
        }, ContextCompat.getMainExecutor(this));
    }

    /** Runs on the analysis thread for each camera frame. */
    private void analyze(ImageProxy image) {
        try {
            int w = image.getWidth();
            int h = image.getHeight();
            int n = w * h;
            if (argbIn == null || argbIn.length != n) {
                argbIn = new int[n];
                argbOut = new int[n];
            }

            unpackRgba(image, argbIn, w, h);

            int strength = strengthProgress;
            if (processor == null || strength != processorStrength) {
                DehazeProcessor.Config cfg = new DehazeProcessor.Config();
                cfg.omega = 0.5f + strength / 100f;   // 0.50 .. 1.00
                processor = new DehazeProcessor(cfg);
                processorStrength = strength;
            }

            int[] result;
            if (fogRemovalOn) {
                processor.process(argbIn, argbOut, w, h);
                result = argbOut;
            } else {
                result = argbIn;
            }

            Bitmap bmp = toBitmap(result, w, h, image.getImageInfo().getRotationDegrees());
            runOnUiThread(() -> imageView.setImageBitmap(bmp));
            updateFps();
        } finally {
            image.close();   // must always be closed or the camera stalls
        }
    }

    /** RGBA_8888 planes: byte order R, G, B, A with a possibly padded row stride. */
    private static void unpackRgba(ImageProxy image, int[] out, int w, int h) {
        ImageProxy.PlaneProxy plane = image.getPlanes()[0];
        ByteBuffer buf = plane.getBuffer();
        int rowStride = plane.getRowStride();
        int pixStride = plane.getPixelStride();
        for (int y = 0; y < h; y++) {
            int rowBase = y * rowStride;
            int outBase = y * w;
            for (int x = 0; x < w; x++) {
                int off = rowBase + x * pixStride;
                int r = buf.get(off) & 0xFF;
                int g = buf.get(off + 1) & 0xFF;
                int b = buf.get(off + 2) & 0xFF;
                out[outBase + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        }
    }

    /** A fresh bitmap per frame: the UI thread may still be drawing the previous one. */
    private static Bitmap toBitmap(int[] pixels, int w, int h, int rotation) {
        Bitmap bmp = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888);
        if (rotation == 0) {
            return bmp;
        }
        Matrix m = new Matrix();
        m.postRotate(rotation);
        return Bitmap.createBitmap(bmp, 0, 0, w, h, m, true);
    }

    private void updateFps() {
        long now = System.currentTimeMillis();
        if (secondStart == 0L) secondStart = now;
        framesThisSecond++;
        if (now - secondStart >= 1000L) {
            final int fps = framesThisSecond;
            framesThisSecond = 0;
            secondStart = now;
            runOnUiThread(() -> statusText.setText(getString(
                    fogRemovalOn ? R.string.status_on : R.string.status_off, fps)));
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        analysisExecutor.shutdown();
    }
}
