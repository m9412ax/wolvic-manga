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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

/**
 * Portrait matting for the 3D cut-out, using Robust Video Matting (GPL-3.0).
 *
 * <p>The mask this replaces was a depth threshold, and it could not work: depth
 * says how close a surface is, not whether it is the subject. On a page with a
 * character standing on snow both the person and the snow are the nearest
 * thing in the frame, so the threshold selected the whole lower half of the
 * picture - the silhouette, the hair, the fingers and the weapon all came out
 * wrong, and the "cut-out" was a rectangle of foreground floating in front of
 * a sky.
 *
 * <p>RVM is the network the reference player runs for exactly this. It predicts
 * a soft alpha from the image itself, so hair, fingers and a blade held out
 * sideways stay attached to the matte. The reference ships it converted to MNN
 * with {@code downsample_ratio = 1} and the refiner dropped, i.e. a
 * full-resolution matte; the ONNX release used here is the same network, run
 * the same way. Recurrent states are zero on the first frame, which is what a
 * still page is: RVM degrades gracefully there and the result is still far more
 * accurate than any depth threshold.
 *
 * <p>Everything is optional. A missing model, a failed load or an implausible
 * alpha simply returns {@code null} and the caller keeps its previous path.
 */
public final class Manga3DMatte {

    private static final String TAG = "Manga3D";

    /** Assets path of the ONNX network (~15 MB, fetched at build time). */
    private static final String MODEL_ASSET = "manga3d/rvm.onnx";

    /**
     * Long side of the network input.
     *
     * <p>The reference runs its shipped RVM on a 320x320 region of interest.
     * 768 is the third value tried: 384 lost the feet of a full-length figure,
     * 512 recovered them but its ramps were still wide enough that a hair
     * strand or a blade edge dissolved once the matte was blown up to the
     * composite size. The cost is one inference pass worth of time, spent
     * off-screen while the page is converted ahead of being shown.
     */
    public static final int NET_LONG_SIDE = 1024;

    /** ViT-free network, but every level divides by two: keep the size a
     *  multiple of 16 so the four recurrent states line up. */
    private static final int SIZE_STEP = 16;

    private static OrtEnvironment sEnv;
    private static OrtSession sSession;
    private static boolean sTried;
    private static boolean sFailed;
    private static String sFailure;
    private static String sPhAlpha;

    private Manga3DMatte() {
    }

    /** True when the network is loaded and can be used. */
    public static synchronized boolean isReady() {
        return sSession != null;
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
        sPhAlpha = null;
    }

    /** Loads the network once; never throws, a failure just disables matting. */
    public static synchronized boolean prepare(Context context) {
        if (sSession != null) {
            return true;
        }
        if (sFailed) {
            return false;
        }
        if (context == null) {
            return false;
        }
        sTried = true;
        final long start = System.currentTimeMillis();
        try {
            byte[] model = readAsset(context, MODEL_ASSET);
            if (model == null) {
                sFailed = true;
                sFailure = "model asset missing";
                Log.w(TAG, "matte model missing: " + MODEL_ASSET);
                return false;
            }
            sEnv = OrtEnvironment.getEnvironment();
            OrtSession.SessionOptions options = new OrtSession.SessionOptions();
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
            options.setIntraOpNumThreads(2);
            options.setInterOpNumThreads(1);
            sSession = sEnv.createSession(model, options);
            sPhAlpha = pickAlphaOutput(sSession);
            Log.i(TAG, "matte ready in " + (System.currentTimeMillis() - start)
                    + " ms, " + (model.length / 1024 / 1024) + " MB, alpha=" + sPhAlpha
                    + ", inputs=" + sSession.getInputNames());
            return true;
        } catch (Throwable t) {
            sFailed = true;
            sFailure = t.getClass().getSimpleName() + ": " + t.getMessage();
            Log.w(TAG, "matte model failed to load", t);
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
             ByteArrayOutputStream out = new ByteArrayOutputStream(16 * 1024 * 1024)) {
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

    /** The alpha output, by name when the export kept it. */
    private static String pickAlphaOutput(OrtSession session) {
        try {
            for (String name : session.getOutputNames()) {
                String l = name.toLowerCase(java.util.Locale.ROOT);
                if (l.contains("pha") || l.equals("alpha")) {
                    return name;
                }
            }
            // Export renamed it: the matte is the only single-channel output.
            for (String name : session.getOutputNames()) {
                ai.onnxruntime.NodeInfo info = session.getOutputInfo().get(name);
                if (info != null && info.getInfo() instanceof ai.onnxruntime.TensorInfo) {
                    long[] shape = ((ai.onnxruntime.TensorInfo) info.getInfo()).getShape();
                    if (shape != null && shape.length == 4 && shape[1] == 1) {
                        return name;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "matte output lookup failed", t);
        }
        return null;
    }

    /**
     * Soft alpha for the subject of {@code source}, at {@code outW x outH}.
     *
     * @return 0..255 per pixel, or {@code null} when the network is unavailable
     *         or the result cannot be a subject matte
     */
    public static byte[] estimate(Context context, Bitmap source, int outW, int outH) {
        if (source == null || source.isRecycled() || outW < 16 || outH < 16) {
            return null;
        }
        if (!prepare(context)) {
            return null;
        }
        final int srcW = source.getWidth();
        final int srcH = source.getHeight();
        if (srcW <= 0 || srcH <= 0) {
            return null;
        }
        final float scale = NET_LONG_SIDE / (float) Math.max(srcW, srcH);
        final int netW = Math.max(SIZE_STEP, Math.round(srcW * scale / SIZE_STEP) * SIZE_STEP);
        final int netH = Math.max(SIZE_STEP, Math.round(srcH * scale / SIZE_STEP) * SIZE_STEP);

        Bitmap scaled = source;
        if (srcW != netW || srcH != netH) {
            scaled = Bitmap.createScaledBitmap(source, netW, netH, true);
        }
        final int w = netW;
        final int h = netH;
        final int[] pixels = new int[w * h];
        scaled.getPixels(pixels, 0, w, 0, 0, w, h);
        if (scaled != source) {
            scaled.recycle();
        }

        final long start = System.currentTimeMillis();
        final List<OnnxTensor> owned = new ArrayList<>();
        try {
            final int plane = w * h;
            final float[] src = new float[3 * plane];
            for (int i = 0; i < plane; i++) {
                final int c = pixels[i];
                src[i] = ((c >> 16) & 0xFF) / 255f;
                src[plane + i] = ((c >> 8) & 0xFF) / 255f;
                src[2 * plane + i] = (c & 0xFF) / 255f;
            }
            final Map<String, OnnxTensor> inputs = new HashMap<>();
            for (String name : sSession.getInputNames()) {
                OnnxTensor tensor = buildInput(name, src, w, h, plane);
                if (tensor != null) {
                    owned.add(tensor);
                    inputs.put(name, tensor);
                }
            }
            if (!inputs.containsKey("src")) {
                // Nothing was recognised as the image: the export is not RVM.
                Log.w(TAG, "matte: no image input among " + sSession.getInputNames());
                return null;
            }
            try (OrtSession.Result result = sSession.run(inputs)) {
                if (sPhAlpha == null) {
                    sPhAlpha = pickAlphaOutput(sSession);
                    if (sPhAlpha == null) {
                        return null;
                    }
                }
                ai.onnxruntime.OnnxValue picked = null;
                for (Map.Entry<String, ai.onnxruntime.OnnxValue> entry : result) {
                    if (entry.getKey().equals(sPhAlpha)) {
                        picked = entry.getValue();
                        break;
                    }
                }
                if (!(picked instanceof OnnxTensor)) {
                    Log.w(TAG, "matte: alpha output " + sPhAlpha + " not found");
                    return null;
                }
                Object raw = ((OnnxTensor) picked).getValue();
                float[] flat = flatten(raw);
                if (flat == null || flat.length != plane) {
                    Log.w(TAG, "matte: unexpected alpha size "
                            + (flat == null ? -1 : flat.length) + " for " + plane);
                    return null;
                }
                final float coverageCheck = coverage(flat);
                if (coverageCheck < 0.02f || coverageCheck > 0.92f) {
                    // The whole page (or nothing) reads as subject: the caller's
                    // own path is more meaningful than this matte.
                    Log.i(TAG, "matte: implausible coverage " + coverageCheck);
                    return null;
                }
                byte[] alpha = resampleAlpha(flat, w, h, outW, outH);
                Log.d(TAG, "matte " + w + "x" + h + " coverage=" + coverageCheck
                        + " in " + (System.currentTimeMillis() - start) + " ms");
                return alpha;
            }
        } catch (Throwable t) {
            Log.w(TAG, "matte inference failed", t);
            return null;
        } finally {
            for (OnnxTensor tensor : owned) {
                try {
                    tensor.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * Builds one input tensor from its role in the name.
     *
     * <p>RVM takes the frame plus four recurrent states; the export may also
     * expose {@code downsample_ratio} as a tensor. The reference runs the
     * network at ratio 1 (full resolution, refiner dropped), so that is what is
     * passed when the input exists at all.
     */
    private static OnnxTensor buildInput(String name, float[] src, int w, int h, int plane)
            throws Exception {
        final String l = name.toLowerCase(java.util.Locale.ROOT);
        if (l.contains("ratio") || l.contains("downsample")) {
            return OnnxTensor.createTensor(sEnv, FloatBuffer.wrap(new float[]{1f}),
                    new long[]{1});
        }
        if (l.contains("r1")) {
            return zeros(channelsFor(l, 16), w / 2, h / 2);
        }
        if (l.contains("r2")) {
            return zeros(channelsFor(l, 20), w / 4, h / 4);
        }
        if (l.contains("r3")) {
            return zeros(channelsFor(l, 40), w / 8, h / 8);
        }
        if (l.contains("r4")) {
            return zeros(channelsFor(l, 64), w / 16, h / 16);
        }
        if (l.equals("src") || l.contains("image") || l.contains("frame")) {
            return OnnxTensor.createTensor(sEnv, FloatBuffer.wrap(src),
                    new long[]{1, 3, h, w});
        }
        return null;
    }

    /** State channel count from the name suffix, else the canonical one. */
    private static int channelsFor(String lowerName, int fallback) {
        // Export names look like r1i / r2i / r3i / r4i; some carry the depth.
        for (int i = 0; i < lowerName.length(); i++) {
            if (Character.isDigit(lowerName.charAt(i))) {
                int j = i;
                while (j < lowerName.length() && Character.isDigit(lowerName.charAt(j))) {
                    j++;
                }
                try {
                    int v = Integer.parseInt(lowerName.substring(i, j));
                    if (v >= 8 && v <= 128) {
                        return v;
                    }
                } catch (NumberFormatException ignored) {
                }
                break;
            }
        }
        return fallback;
    }

    private static OnnxTensor zeros(int channels, int w, int h) throws Exception {
        return OnnxTensor.createTensor(sEnv,
                FloatBuffer.wrap(new float[Math.max(1, channels * w * h)]),
                new long[]{1, channels, h, w});
    }

    private static float coverage(float[] alpha) {
        final int n = alpha.length;
        final int step = Math.max(1, n / 8192);
        int hi = 0;
        int seen = 0;
        for (int i = 0; i < n; i += step) {
            if (alpha[i] > 0.5f) {
                hi++;
            }
            seen++;
        }
        return seen == 0 ? 0f : hi / (float) seen;
    }

    /** Bilinear alpha resample to the eye size, clamped at the borders. */
    private static byte[] resampleAlpha(float[] src, int sw, int sh, int dw, int dh) {
        final byte[] out = new byte[dw * dh];
        final float sx = sw / (float) Math.max(1, dw);
        final float sy = sh / (float) Math.max(1, dh);
        for (int y = 0; y < dh; y++) {
            float fy = (y + 0.5f) * sy - 0.5f;
            if (fy < 0f) {
                fy = 0f;
            } else if (fy > sh - 1) {
                fy = sh - 1;
            }
            int y0 = (int) fy;
            final int y1 = Math.min(sh - 1, y0 + 1);
            final float ty = fy - y0;
            final int rowA = y0 * sw;
            final int rowB = y1 * sw;
            final int row = y * dw;
            for (int x = 0; x < dw; x++) {
                float fx = (x + 0.5f) * sx - 0.5f;
                if (fx < 0f) {
                    fx = 0f;
                } else if (fx > sw - 1) {
                    fx = sw - 1;
                }
                final int x0 = (int) fx;
                final int x1 = Math.min(sw - 1, x0 + 1);
                final float tx = fx - x0;
                final float a = src[rowA + x0] * (1 - tx) + src[rowA + x1] * tx;
                final float b = src[rowB + x0] * (1 - tx) + src[rowB + x1] * tx;
                float v = a * (1 - ty) + b * ty;
                if (v < 0f) {
                    v = 0f;
                } else if (v > 1f) {
                    v = 1f;
                }
                out[row + x] = (byte) (v * 255f + 0.5f);
            }
        }
        return out;
    }

    private static float[] flatten(Object value) {
        if (value instanceof float[]) {
            return (float[]) value;
        }
        if (value instanceof Object[]) {
            int total = 0;
            Object[] outer = (Object[]) value;
            for (Object o : outer) {
                if (o instanceof float[]) {
                    total += ((float[]) o).length;
                } else if (o instanceof Object[]) {
                    total += countNested((Object[]) o);
                }
            }
            float[] out = new float[total];
            int pos = 0;
            for (Object o : outer) {
                int n = copyInto(o, out, pos);
                pos += n;
            }
            return out;
        }
        return null;
    }

    private static int countNested(Object[] array) {
        int total = 0;
        for (Object o : array) {
            if (o instanceof float[]) {
                total += ((float[]) o).length;
            } else if (o instanceof Object[]) {
                total += countNested((Object[]) o);
            }
        }
        return total;
    }

    private static int copyInto(Object value, float[] out, int pos) {
        if (value instanceof float[]) {
            float[] row = (float[]) value;
            System.arraycopy(row, 0, out, pos, row.length);
            return row.length;
        }
        if (value instanceof Object[]) {
            int done = 0;
            for (Object o : (Object[]) value) {
                done += copyInto(o, out, pos + done);
            }
            return done;
        }
        return 0;
    }
}
