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
 * <p>Plain depth-image-based rendering: every output pixel is pulled from the
 * source with a horizontal offset proportional to {@code (depth - convergence)},
 * negative in the left eye and positive in the right one, so near content ends
 * up in front of the page (crossed disparity, pop-out).
 *
 * <p>The naive version of that warp smears foreground edges: sampling "through"
 * a near object drags the object's pixels into the background beside it, and
 * because the offset is proportional to depth the smear is as wide as the
 * parallax. On a face that reads as a duplicated half of a body next to the
 * real one. So every sample is depth-checked: when the pixel about to be pulled
 * in belongs to a much nearer object than the pixel being filled, the offset is
 * pulled back towards zero until it lands on content of the same depth. The
 * background then stays put instead of being invaded, and the only stretch left
 * is the small amount a confident foreground sample needs.
 *
 * <p>Sampling is bilinear horizontally and nearest vertically: a depth map is
 * smooth along a scanline but noisy between them, and vertical interpolation
 * costs a third of the frame time for no visible gain.
 */
public final class Manga3DConverter {

    private static final String TAG = "Manga3D";

    /** Fraction of the width over which the parallax is eased back to zero. */
    private static final float EDGE_EASE = 0.08f;

    /**
     * Depth difference over which a sample counts as "a different object".
     * Depth is normalised to 0..1, so this is 5 % of the whole range: large
     * enough to ride over the ramp inside one object, small enough to catch a
     * silhouette.
     */
    private static final float DEPTH_EDGE = 0.05f;

    /** How often a rejected sample may be pulled back towards the pixel being
     *  filled. Each step keeps 45 % of the offset, so four steps reach 4 % -
     *  below one output pixel for any sane strength. */
    private static final int DEPTH_STEPS = 4;

    private Manga3DConverter() {
    }

    /**
     * @param source      flat page (any size, will be scaled to outW x outH)
     * @param depth       inverse depth 0..1 from {@link Manga3DDepth}
     * @param outW        width of each eye image
     * @param outH        height of each eye image
     * @param strength    peak parallax as a fraction of outW (0.006 .. 0.036)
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

        final int dw = depth.width;
        final int dh = depth.height;
        // A per-pixel depth estimate carries noise, and noise in the depth
        // becomes noise in the parallax, which the eye reads as double
        // contours. One 3x3 pass stops that without rounding off real
        // silhouettes.
        final float[] d = blur(depth.data, dw, dh);
        final float invOutW = 1f / Math.max(1, outW - 1);
        final float invOutH = 1f / Math.max(1, outH - 1);
        final float easeSpan = Math.max(1e-4f, EDGE_EASE);
        // Output columns -> depth-map columns.
        final float depthScale = (dw - 1) / (float) Math.max(1, outW - 1);

        Bitmap left = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        Bitmap right = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        final int[] outL = new int[outW * outH];
        final int[] outR = new int[outW * outH];

        for (int y = 0; y < outH; y++) {
            final float v = y * invOutH;
            final float fy = v * (dh - 1);
            final int y0 = (int) fy;
            final int y1 = Math.min(dh - 1, y0 + 1);
            final float ty = fy - y0;
            final int rowA = y0 * dw;
            final int rowB = y1 * dw;
            final int row = y * outW;
            for (int x = 0; x < outW; x++) {
                final int idx = row + x;
                final float u = x * invOutW;
                final float fx = u * (dw - 1);
                final int x0 = (int) fx;
                final int x1 = Math.min(dw - 1, x0 + 1);
                final float tx = fx - x0;
                final float d0 = (d[rowA + x0] * (1 - tx) + d[rowA + x1] * tx) * (1 - ty)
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
                final float dd = (d0 - convergence) * strength * outW * edge;
                if (dd == 0f) {
                    outL[idx] = pixels[idx];
                    outR[idx] = pixels[idx];
                    continue;
                }
                // Left eye pulls from the left, right eye from the right; each
                // offset is guarded on its own because the sample that has to
                // be rejected differs per eye.
                final float ddL = guard(d, dw, dh, fx, fy, depthScale, d0, dd, -1);
                final float ddR = guard(d, dw, dh, fx, fy, depthScale, d0, dd, +1);
                outL[idx] = sampleRow(pixels, row, outW, x - ddL);
                outR[idx] = sampleRow(pixels, row, outW, x + ddR);
            }
        }
        left.setPixels(outL, 0, outW, 0, 0, outW, outH);
        right.setPixels(outR, 0, outW, 0, 0, outW, outH);
        Log.d(TAG, "stereo " + outW + "x" + outH + " in "
                + (System.currentTimeMillis() - start) + " ms");
        return new Bitmap[]{left, right};
    }

    /**
     * Pulls {@code dd} back towards zero while the pixel it points at belongs to
     * a much nearer object than the one being filled.
     *
     * @param fx        depth-map column of the output pixel
     * @param depthScale output columns -> depth-map columns
     * @param sign      -1 when the eye samples to the left, +1 to the right
     */
    private static float guard(float[] d, int dw, int dh, float fx, float fy,
                               float depthScale, float d0, float dd, int sign) {
        float current = dd;
        for (int step = 0; step < DEPTH_STEPS; step++) {
            final float sx = fx + sign * current * depthScale;
            if (sx <= 0f || sx >= dw - 1) {
                return current;
            }
            if (depthNearest(d, dw, dh, sx, fy) <= d0 + DEPTH_EDGE) {
                return current;
            }
            current *= 0.45f;
        }
        return current;
    }

    /** Nearest depth sample; the map is smooth enough that this is invisible
     *  in the guard test and it keeps the inner loop cheap. */
    private static float depthNearest(float[] d, int dw, int dh, float fx, float fy) {
        int x = (int) fx;
        if (x < 0) {
            x = 0;
        } else if (x >= dw) {
            x = dw - 1;
        }
        int y = (int) fy;
        if (y < 0) {
            y = 0;
        } else if (y >= dh) {
            y = dh - 1;
        }
        return d[y * dw + x];
    }

    /** 3x3 binomial blur with clamped borders. */
    private static float[] blur(float[] src, int w, int h) {
        final float[] tmp = new float[src.length];
        final float[] out = new float[src.length];
        for (int y = 0; y < h; y++) {
            final int row = y * w;
            for (int x = 0; x < w; x++) {
                final int l = row + Math.max(0, x - 1);
                final int r = row + Math.min(w - 1, x + 1);
                tmp[row + x] = (src[l] + 2f * src[row + x] + src[r]) * 0.25f;
            }
        }
        for (int y = 0; y < h; y++) {
            final int row = y * w;
            final int up = Math.max(0, y - 1) * w;
            final int dn = Math.min(h - 1, y + 1) * w;
            for (int x = 0; x < w; x++) {
                out[row + x] = (tmp[up + x] + 2f * tmp[row + x] + tmp[dn + x]) * 0.25f;
            }
        }
        return out;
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
        // 10% -> 0.006 (barely there), 50% -> 0.020 (natural), 100% -> 0.036.
        return 0.006f + (p - 10) / 90f * 0.030f;
    }
}
