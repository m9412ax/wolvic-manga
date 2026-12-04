/* -*- Mode: Java; c-basic-offset: 4; tab-width: 4; indent-tabs-mode: nil; -*-
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package com.igalia.wolvic.manga;

import android.graphics.Bitmap;
import android.util.Log;

/**
 * Turns one flat page plus its depth map into the two eye images the reader
 * paints side by side.
 *
 * <p>This is a plain depth-image-based rendering pass: every output pixel is
 * pulled from the source with a horizontal offset proportional to
 * {@code (depth - convergence)}. Because it is a <em>backward</em> warp a
 * foreground edge smears into the occluded strip behind it instead of leaving
 * a hole, which is exactly the "stretch edges" behaviour of the reference
 * converter. The offset fades to zero over the outer 8 % of the width so
 * nothing is ever cut off by the frame and the edges stop smearing.
 *
 * <p>Sampling is bilinear horizontally and nearest vertically: a depth map is
 * smooth along a scanline but can be noisy between them, and the vertical
 * interpolation costs a third of the frame time for no visible gain.
 */
public final class Manga3DConverter {

    private static final String TAG = "Manga3D";

    /** Fraction of the width over which the parallax is eased back to zero. */
    private static final float EDGE_EASE = 0.08f;

    private Manga3DConverter() {
    }

    /**
     * @param source      flat page (any size, will be scaled to outW x outH)
     * @param depth       inverse depth 0..1 from {@link Manga3DDepth}
     * @param outW        width of each eye image
     * @param outH        height of each eye image
     * @param strength    peak parallax as a fraction of outW (0.01 .. 0.04)
     * @param convergence depth that sits exactly on the screen plane (0..1)
     * @return {left, right}, or {@code null} when the input is unusable
     */
    public static Bitmap[] buildEyes(Bitmap source, Manga3DDepth.Depth depth,
                                     int outW, int outH,
                                     float strength, float convergence) {
        if (source == null || source.isRecycled() || depth == null
                || depth.data == null || outW < 16 || outH < 16) {
            return null;
        }
        long start = System.currentTimeMillis();
        Bitmap scaled = source;
        if (source.getWidth() != outW || source.getHeight() != outH) {
            scaled = Bitmap.createScaledBitmap(source, outW, outH, true);
        }
        final int[] pixels = new int[outW * outH];
        scaled.getPixels(pixels, 0, outW, 0, 0, outW, outH);
        if (scaled != source) {
            scaled.recycle();
        }

        // Per-pixel parallax in output columns. Computed once and reused by
        // both eyes; the depth map is much smaller than the page so this pass
        // is cheap even with bilinear depth sampling.
        final float[] disp = new float[outW * outH];
        final float[] d = depth.data;
        final int dw = depth.width;
        final int dh = depth.height;
        final float invOutW = 1f / Math.max(1, outW - 1);
        final float invOutH = 1f / Math.max(1, outH - 1);
        final float easeSpan = Math.max(1e-4f, EDGE_EASE);
        for (int y = 0; y < outH; y++) {
            final float v = y * invOutH;
            final float fy = v * (dh - 1);
            final int y0 = (int) fy;
            final int y1 = Math.min(dh - 1, y0 + 1);
            final float ty = fy - y0;
            final int rowA = y0 * dw;
            final int rowB = y1 * dw;
            final int outRow = y * outW;
            for (int x = 0; x < outW; x++) {
                final float u = x * invOutW;
                final float fx = u * (dw - 1);
                final int x0 = (int) fx;
                final int x1 = Math.min(dw - 1, x0 + 1);
                final float tx = fx - x0;
                float dv = (d[rowA + x0] * (1 - tx) + d[rowA + x1] * tx) * (1 - ty)
                        + (d[rowB + x0] * (1 - tx) + d[rowB + x1] * tx) * ty;
                // Ease the offset back to the screen plane at both edges: a
                // hard cut-off there would slice protruding objects in half.
                float edge = Math.min(u / easeSpan, (1f - u) / easeSpan);
                if (edge > 1f) {
                    edge = 1f;
                }
                if (edge < 0f) {
                    edge = 0f;
                }
                edge = edge * edge * (3f - 2f * edge);
                disp[outRow + x] = (dv - convergence) * strength * outW * edge;
            }
        }

        Bitmap left = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        Bitmap right = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        final int[] outL = new int[outW * outH];
        final int[] outR = new int[outW * outH];

        for (int y = 0; y < outH; y++) {
            final int row = y * outW;
            for (int x = 0; x < outW; x++) {
                final int idx = row + x;
                final float dd = disp[idx];
                // Positive disparity pushes the near plane out of the screen:
                // the left eye reads the page shifted right, the right eye
                // shifted left, which is the cross-eyed (pop-out) pairing.
                outL[idx] = sampleRow(pixels, row, outW, x + dd);
                outR[idx] = sampleRow(pixels, row, outW, x - dd);
            }
        }
        left.setPixels(outL, 0, outW, 0, 0, outW, outH);
        right.setPixels(outR, 0, outW, 0, 0, outW, outH);
        Log.d(TAG, "stereo " + outW + "x" + outH + " in "
                + (System.currentTimeMillis() - start) + " ms");
        return new Bitmap[]{left, right};
    }

    /** Horizontal bilinear tap inside one row, clamped at the borders. */
    private static int sampleRow(int[] pixels, int row, int width, float sx) {
        if (sx <= 0f) {
            return pixels[row];
        }
        if (sx >= width - 1) {
            return pixels[row + width - 1];
        }
        final int x0 = (int) sx;
        final float t = sx - x0;
        final int c0 = pixels[row + x0];
        final int c1 = pixels[row + x0 + 1];
        if (t <= 0.001f) {
            return c0;
        }
        final int a0 = (c0 >>> 24) & 0xFF;
        final int a1 = (c1 >>> 24) & 0xFF;
        final int r0 = (c0 >> 16) & 0xFF;
        final int r1 = (c1 >> 16) & 0xFF;
        final int g0 = (c0 >> 8) & 0xFF;
        final int g1 = (c1 >> 8) & 0xFF;
        final int b0 = c0 & 0xFF;
        final int b1 = c1 & 0xFF;
        final int a = (int) (a0 + (a1 - a0) * t + 0.5f);
        final int r = (int) (r0 + (r1 - r0) * t + 0.5f);
        final int g = (int) (g0 + (g1 - g0) * t + 0.5f);
        final int b = (int) (b0 + (b1 - b0) * t + 0.5f);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    /** Maps the 10..100 setting onto a safe parallax range. */
    public static float strengthFromPercent(int percent) {
        int p = Math.max(10, Math.min(100, percent));
        // 10% -> 0.006 (barely there), 50% -> 0.021 (natural), 100% -> 0.040.
        return 0.006f + (p - 10) / 90f * 0.034f;
    }
}
