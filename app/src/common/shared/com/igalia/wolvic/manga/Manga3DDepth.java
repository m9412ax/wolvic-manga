/* -*- Mode: Java; c-basic-offset: 4; tab-width: 4; indent-tabs-mode: nil; -*-
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package com.igalia.wolvic.manga;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.FloatBuffer;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

/**
 * Monocular depth for the 2D→3D reader mode.
 *
 * <p>Runs Depth-Anything-V2-Small (Apache-2.0) through ONNX Runtime on the
 * CPU. The same network as the reference player's "photo" depth, at two input
 * resolutions: {@link #MODE_FAST} keeps the long side at 392 px for near
 * instant results, {@link #MODE_FINE} uses the model's native 518 px for
 * sharper object edges. The model file lives in {@code assets/manga3d/} and is
 * fetched at build time, so the repository stays small.
 *
 * <p>Depth is returned as normalised <em>inverse</em> depth in 0..1 where 1 is
 * the nearest surface. Normalisation uses the 2nd/98th percentile of the raw
 * output so a single over-exposed highlight cannot flatten the whole page.
 */
public final class Manga3DDepth {

    private static final String TAG = "Manga3D";

    /** Assets path of the ONNX model (int8 quantised, ~25 MB). */
    private static final String MODEL_ASSET = "manga3d/dav2s.onnx";
    /** Fallback if a full precision model was packed instead. */
    private static final String MODEL_ASSET_ALT = "manga3d/dav2s_fp16.onnx";

    public static final int MODE_FAST = 0;
    public static final int MODE_FINE = 1;

    private static final float[] MEAN = {0.485f, 0.456f, 0.406f};
    private static final float[] STD = {0.229f, 0.224f, 0.225f};

    /** Minimum edge of the network's input, always a multiple of 14 (ViT patches). */
    private static final int PATCH = 14;

    private static OrtEnvironment sEnv;
    private static OrtSession sSession;
    private static String sInputName;
    private static boolean sFailed;
    private static String sFailure;

    private Manga3DDepth() {
    }

    /** True once the model has loaded; a failed load is never retried. */
    public static synchronized boolean isReady() {
        return sSession != null;
    }

    public static synchronized boolean isFailed() {
        return sFailed;
    }

    public static synchronized String failureReason() {
        return sFailure;
    }

    public static synchronized void release() {
        try {
            if (sSession != null) {
                sSession.close();
            }
        } catch (Throwable ignored) {
        }
        sSession = null;
        sInputName = null;
    }

    /**
     * Loads the network. Cheap when it is already up, so callers may invoke it
     * from any background thread before {@link #estimate}. Never throws: a
     * missing model simply leaves the 3D mode unavailable.
     */
    public static synchronized boolean prepare(Context context) {
        if (sSession != null) {
            return true;
        }
        if (sFailed) {
            return false;
        }
        long start = System.currentTimeMillis();
        try {
            byte[] model = readAsset(context, MODEL_ASSET);
            if (model == null) {
                model = readAsset(context, MODEL_ASSET_ALT);
            }
            if (model == null) {
                sFailed = true;
                sFailure = "model asset missing";
                Log.w(TAG, "3D model asset missing: " + MODEL_ASSET);
                return false;
            }
            sEnv = OrtEnvironment.getEnvironment();
            OrtSession.SessionOptions options = new OrtSession.SessionOptions();
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
            // Two threads keeps the reader's own decode threads alive: the
            // inference is ~200 ms either way once memory bandwidth saturates.
            options.setIntraOpNumThreads(2);
            options.setInterOpNumThreads(1);
            sSession = sEnv.createSession(model, options);
            sInputName = sSession.getInputNames().iterator().next();
            Log.i(TAG, "3D model ready in " + (System.currentTimeMillis() - start)
                    + " ms, " + (model.length / 1024 / 1024) + " MB");
            return true;
        } catch (Throwable t) {
            sFailed = true;
            sFailure = t.getClass().getSimpleName() + ": " + t.getMessage();
            Log.w(TAG, "3D model failed to load", t);
            if (sSession != null) {
                try {
                    sSession.close();
                } catch (Throwable ignored) {
                }
                sSession = null;
            }
            return false;
        }
    }

    private static byte[] readAsset(Context context, String name) {
        try (InputStream in = context.getAssets().open(name);
             ByteArrayOutputStream out = new ByteArrayOutputStream(24 * 1024 * 1024)) {
            byte[] buffer = new byte[256 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    /** Result of one inference: a small depth map plus its own dimensions. */
    public static final class Depth {
        public final float[] data;
        public final int width;
        public final int height;

        Depth(float[] aData, int aWidth, int aHeight) {
            data = aData;
            width = aWidth;
            height = aHeight;
        }
    }

    /**
     * Estimates depth for {@code source}. Returns {@code null} when the model is
     * unavailable or inference fails; callers fall back to plain 2D.
     *
     * @param mode {@link #MODE_FAST} or {@link #MODE_FINE}
     */
    public static Depth estimate(Context context, Bitmap source, int mode) {
        if (source == null || source.isRecycled() || !prepare(context)) {
            return null;
        }
        final int longSide = mode == MODE_FINE ? 518 : 392;
        int srcW = source.getWidth();
        int srcH = source.getHeight();
        if (srcW <= 0 || srcH <= 0) {
            return null;
        }
        float scale = longSide / (float) Math.max(srcW, srcH);
        int netW = Math.max(PATCH, Math.round(srcW * scale / PATCH) * PATCH);
        int netH = Math.max(PATCH, Math.round(srcH * scale / PATCH) * PATCH);

        Bitmap scaled = source;
        if (srcW != netW || srcH != netH) {
            scaled = Bitmap.createScaledBitmap(source, netW, netH, true);
        }
        final int w = netW;
        final int h = netH;
        int[] pixels = new int[w * h];
        scaled.getPixels(pixels, 0, w, 0, 0, w, h);
        if (scaled != source) {
            scaled.recycle();
        }

        float[] input = new float[3 * w * h];
        final int plane = w * h;
        for (int i = 0; i < plane; i++) {
            int c = pixels[i];
            float r = ((c >> 16) & 0xFF) / 255f;
            float g = ((c >> 8) & 0xFF) / 255f;
            float b = (c & 0xFF) / 255f;
            input[i] = (r - MEAN[0]) / STD[0];
            input[plane + i] = (g - MEAN[1]) / STD[1];
            input[2 * plane + i] = (b - MEAN[2]) / STD[2];
        }

        long start = System.currentTimeMillis();
        try (OnnxTensor tensor = OnnxTensor.createTensor(sEnv,
                FloatBuffer.wrap(input), new long[]{1, 3, h, w});
             OrtSession.Result result = sSession.run(
                     java.util.Collections.singletonMap(sInputName, tensor))) {
            Object value = result.get(0).getValue();
            // The model hands back a nested array whose rank differs between
            // exports ([1,1,H,W], [1,H,W] and even [H,W] all occur), so the
            // shape is read from the value itself instead of being assumed.
            // Taking `value[0][0]` blindly used to keep a single scanline and
            // then index it as a full H*W tensor.
            float[] raw = flatten(value);
            int[] shape = shapeOf(value);
            if (shape == null && raw != null && raw.length == w * h) {
                // Flat buffer: fall back to the tensor we fed in.
                shape = new int[]{h, w};
            }
            if (raw == null || shape == null || raw.length != shape[0] * shape[1]) {
                Log.w(TAG, "unexpected depth output "
                        + (value == null ? "null" : value.getClass().getSimpleName())
                        + " values=" + (raw == null ? -1 : raw.length)
                        + " shape=" + java.util.Arrays.toString(shape));
                return null;
            }
            float[] normalised = normalise(raw);
            Log.d(TAG, "depth " + shape[1] + "x" + shape[0] + " mode=" + mode + " in "
                    + (System.currentTimeMillis() - start) + " ms");
            return new Depth(normalised, shape[1], shape[0]);
        } catch (Throwable t) {
            Log.w(TAG, "depth inference failed", t);
            return null;
        }
    }

    /** Values of a nested float array, in row-major order. */
    private static int countValues(Object aValue) {
        if (aValue instanceof float[]) {
            return ((float[]) aValue).length;
        }
        if (aValue instanceof Object[]) {
            int total = 0;
            for (Object child : (Object[]) aValue) {
                total += countValues(child);
            }
            return total;
        }
        return aValue instanceof Number ? 1 : 0;
    }

    private static void fillValues(Object aValue, float[] aOut, int[] aPos) {
        if (aValue instanceof float[]) {
            float[] row = (float[]) aValue;
            System.arraycopy(row, 0, aOut, aPos[0], row.length);
            aPos[0] += row.length;
        } else if (aValue instanceof Object[]) {
            for (Object child : (Object[]) aValue) {
                fillValues(child, aOut, aPos);
            }
        } else if (aValue instanceof Number) {
            aOut[aPos[0]++] = ((Number) aValue).floatValue();
        }
    }

    /** Row-major copy of any nesting depth; {@code null} when unreadable. */
    private static float[] flatten(Object aValue) {
        final int count = countValues(aValue);
        if (count <= 0) {
            return null;
        }
        float[] out = new float[count];
        fillValues(aValue, out, new int[]{0});
        return out;
    }

    /**
     * {height, width} of the tensor, dropping batch/channel axes of size 1.
     * Returns {@code null} for a flat buffer, where the shape is unknowable.
     */
    private static int[] shapeOf(Object aValue) {
        java.util.ArrayList<Integer> dims = new java.util.ArrayList<>(4);
        Object probe = aValue;
        while (probe instanceof Object[]) {
            Object[] array = (Object[]) probe;
            if (array.length == 0) {
                return null;
            }
            dims.add(array.length);
            probe = array[0];
        }
        if (probe instanceof float[]) {
            dims.add(((float[]) probe).length);
        } else if (probe instanceof Number) {
            dims.add(1);
        } else {
            return null;
        }
        int i = 0;
        while (i < dims.size() - 2 && dims.get(i) == 1) {
            i++;
        }
        final int rank = dims.size() - i;
        if (rank < 2) {
            return null;
        }
        return new int[]{dims.get(i + rank - 2), dims.get(i + rank - 1)};
    }

    /**
     * Percentile stretch to 0..1. The percentiles come from a sparse sample:
     * sorting a full 500x500 tensor costs more than the inference on this SoC,
     * and depth histograms are smooth enough that 4096 taps give the same
     * numbers to within a fraction of a percent.
     */
    private static float[] normalise(float[] raw) {
        final int n = raw.length;
        final int samples = Math.min(n, 4096);
        float[] sample = new float[samples];
        final int step = Math.max(1, n / samples);
        for (int i = 0, j = 0; i < n && j < samples; i += step, j++) {
            sample[j] = raw[i];
        }
        java.util.Arrays.sort(sample, 0, samples);
        float lo = sample[(int) (samples * 0.02f)];
        float hi = sample[Math.min(samples - 1, (int) (samples * 0.98f))];
        float range = Math.max(hi - lo, 1e-5f);
        float[] out = new float[n];
        for (int i = 0; i < n; i++) {
            float v = (raw[i] - lo) / range;
            out[i] = v < 0f ? 0f : (v > 1f ? 1f : v);
        }
        return out;
    }

    /** Unused helper kept for diagnostics: average depth of a region. */
    public static float meanDepth(Depth depth) {
        if (depth == null) {
            return 0f;
        }
        double sum = 0;
        for (float v : depth.data) {
            sum += v;
        }
        return (float) (sum / depth.data.length);
    }

    /** Maps a mode index onto a human readable label (settings page). */
    public static String modeLabel(int mode) {
        return mode == MODE_FINE ? "精细" : "流畅";
    }

    /** Exposed for tests: true when ONNX Runtime classes resolved. */
    public static boolean runtimeAvailable() {
        try {
            Class.forName("ai.onnxruntime.OrtEnvironment");
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
