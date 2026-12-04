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
 * shortened until it lands on content of the same depth. The background then
 * stays put instead of being invaded.
 *
 * <p>Two details decide whether that check is invisible or shows up as a dashed
 * outline along every contour:
 *
 * <ul>
 *   <li>the shortened offset has to vary continuously. Rounding it to a handful
 *       of fixed steps leaves a ladder of offset values that the eye reads as
 *       dashes, so the longest safe offset is found by bisection instead;</li>
 *   <li>the offset field is smoothed along the scanline (never across a depth
 *       silhouette), which removes the single-pixel accept/reject decisions the
 *       depth estimate's noise produces.</li>
 * </ul>
 *
 * <p>Colour is sampled with a plain bilinear tap, except across a depth step:
 * averaging a foreground pixel with a background pixel produces a bright seam
 * exactly on the contour, which is the other half of the "dotted line" look. In
 * that case the nearer of the two texels is used unchanged.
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
     * Depth is normalised to 0..1, so this is 4.5 % of the whole range: large
     * enough to ride over the ramp inside one object, small enough to catch a
     * silhouette.
     */
    private static final float DEPTH_EDGE = 0.045f;

    /** Bisection steps used to find the longest safe offset. Five steps leave
     *  the offset accurate to 1/32 of the parallax, far below one pixel. */
    private static final int BISECT_STEPS = 5;

    /** Edge-preserving smoothing passes over the offset field. */
    private static final int SMOOTH_PASSES = 2;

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
            // Step-halving + unsharp instead of a single bilinear tap: the eye
            // is usually a downscale of the page, and plain bilinear drops
            // every other stroke of a glyph (see MangaImageDecoder). The extra
            // edge contrast is what keeps 3D text readable.
            scaled = MangaImageDecoder.scaleFiltered(source, outW, outH);
            if (scaled == null || scaled.isRecycled()) {
                scaled = source;
            }
        }
        final int[] pixels = new int[outW * outH];
        scaled.getPixels(pixels, 0, outW, 0, 0, outW, outH);
        if (scaled != source) {
            scaled.recycle();
        }

        final int dw = depth.width;
        final int dh = depth.height;
        // A per-pixel depth estimate carries noise, and a ViT backbone adds a
        // blocky, 14-px-quantised contour on top of it. Both become blocky
        // parallax, which the eye sees as a *dotted* line following the
        // silhouette. Two binomial passes soften the contour without moving
        // it: the blur is symmetric, so the depth step stays where it was.
        final float[] d = blurDepth(depth.data, dw, dh);
        final float invOutW = 1f / Math.max(1, outW - 1);
        final float invOutH = 1f / Math.max(1, outH - 1);
        final float easeSpan = Math.max(1e-4f, EDGE_EASE);
        // Output columns -> depth-map columns.
        final float depthScale = (dw - 1) / (float) Math.max(1, outW - 1);

        Bitmap left = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        Bitmap right = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        final int[] outL = new int[outW * outH];
        final int[] outR = new int[outW * outH];

        // Per-row scratch: the two offset fields and the sampled depth, all in
        // output columns so the smoothing and the colour tap can index them
        // directly.
        final float[] offL = new float[outW];
        final float[] offR = new float[outW];
        final float[] dRow = new float[outW];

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
                final float u = x * invOutW;
                final float fx = u * (dw - 1);
                final int x0 = (int) fx;
                final int x1 = Math.min(dw - 1, x0 + 1);
                final float tx = fx - x0;
                final float d0 = (d[rowA + x0] * (1 - tx) + d[rowA + x1] * tx) * (1 - ty)
                        + (d[rowB + x0] * (1 - tx) + d[rowB + x1] * tx) * ty;
                dRow[x] = d0;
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
                    offL[x] = 0f;
                    offR[x] = 0f;
                    continue;
                }
                // Left eye samples to the left, right eye to the right; each
                // offset is guarded on its own because the sample that has to
                // be shortened differs per eye.
                offL[x] = guard(fx, fy, dw, dh, d, d0, -dd, depthScale);
                offR[x] = guard(fx, fy, dw, dh, d, d0, dd, depthScale);
            }

            // Smoothing only ever blends neighbours of the same object, so a
            // contour keeps its crisp offset jump while the noise inside one
            // object stops flickering pixel by pixel.
            for (int pass = 0; pass < SMOOTH_PASSES; pass++) {
                smoothOffsets(offL, dRow, outW);
                smoothOffsets(offR, dRow, outW);
            }

            for (int x = 0; x < outW; x++) {
                final int idx = row + x;
                final float l = offL[x];
                final float r = offR[x];
                outL[idx] = l == 0f ? pixels[idx]
                        : sampleRow(pixels, dRow, outW, row, x + l, dRow[x]);
                outR[idx] = r == 0f ? pixels[idx]
                        : sampleRow(pixels, dRow, outW, row, x + r, dRow[x]);
            }
        }
        left.setPixels(outL, 0, outW, 0, 0, outW, outH);
        right.setPixels(outR, 0, outW, 0, 0, outW, outH);
        Log.d(TAG, "stereo " + outW + "x" + outH + " in "
                + (System.currentTimeMillis() - start) + " ms");
        return new Bitmap[]{left, right};
    }

    /**
     * Longest offset, in output pixels, whose sample still lands on content of
     * the same depth as the pixel being filled.
     *
     * <p>Zero is always safe (it is the pixel itself), so a bisection between
     * zero and the full parallax always converges - and unlike the old
     * "multiply by 0.45 a few times" it returns every value in between, which
     * is what keeps the contour smooth instead of dashed.
     *
     * @param fx         depth-map column of the output pixel
     * @param depthScale output columns -> depth-map columns
     * @param sample     offset as applied to the *sample* position (already
     *                   signed for this eye)
     */
    private static float guard(float fx, float fy, int dw, int dh, float[] d,
                               float d0, float sample, float depthScale) {
        final float mag = Math.abs(sample);
        if (mag < 0.5f) {
            return sample;
        }
        final float dir = sample < 0f ? -1f : 1f;
        if (isSafe(d, dw, dh, fx + sample * depthScale, fy, d0)) {
            return sample;
        }
        float lo = 0f;
        float hi = mag;
        for (int step = 0; step < BISECT_STEPS; step++) {
            final float mid = 0.5f * (lo + hi);
            if (isSafe(d, dw, dh, fx + dir * mid * depthScale, fy, d0)) {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        return dir * lo;
    }

    /** True when the depth under the sample point is not ahead of the pixel
     *  being filled by more than one silhouette step. */
    private static boolean isSafe(float[] d, int dw, int dh, float sx, float fy,
                                  float d0) {
        if (sx <= 0f || sx >= dw - 1) {
            // The tap is clamped to the border: nothing can be invaded.
            return true;
        }
        return depthBilinear(d, dw, dh, sx, fy) <= d0 + DEPTH_EDGE;
    }

    /** 3-tap smoothing of one offset field, skipping neighbours that belong to
     *  a different depth plane so silhouettes keep their step. */
    private static void smoothOffsets(float[] off, float[] depthRow, int n) {
        final float limit = DEPTH_EDGE * 2f;
        float prev = off[0];
        for (int x = 0; x < n; x++) {
            final float cur = off[x];
            float sum = cur * 2f;
            float weight = 2f;
            if (x > 0 && Math.abs(depthRow[x - 1] - depthRow[x]) <= limit) {
                sum += prev;
                weight += 1f;
            }
            if (x < n - 1 && Math.abs(depthRow[x + 1] - depthRow[x]) <= limit) {
                sum += off[x + 1];
                weight += 1f;
            }
            off[x] = sum / weight;
            prev = cur;
        }
    }

    /** Bilinear depth read, clamped at the borders. */
    private static float depthBilinear(float[] d, int dw, int dh, float fx, float fy) {
        int x0 = (int) fx;
        int y0 = (int) fy;
        if (x0 < 0) {
            x0 = 0;
        } else if (x0 > dw - 2) {
            x0 = Math.max(0, dw - 2);
        }
        if (y0 < 0) {
            y0 = 0;
        } else if (y0 > dh - 2) {
            y0 = Math.max(0, dh - 2);
        }
        final int x1 = Math.min(dw - 1, x0 + 1);
        final int y1 = Math.min(dh - 1, y0 + 1);
        final float tx = Math.max(0f, Math.min(1f, fx - x0));
        final float ty = Math.max(0f, Math.min(1f, fy - y0));
        final int r0 = y0 * dw;
        final int r1 = y1 * dw;
        return (d[r0 + x0] * (1 - tx) + d[r0 + x1] * tx) * (1 - ty)
                + (d[r1 + x0] * (1 - tx) + d[r1 + x1] * tx) * ty;
    }

    /** Two binomial 3x3 passes with clamped borders. */
    private static float[] blurDepth(float[] src, int w, int h) {
        return blurOnce(blurOnce(src, w, h), w, h);
    }

    private static float[] blurOnce(float[] src, int w, int h) {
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

    /**
     * Horizontal bilinear tap inside one row, clamped at the borders.
     *
     * <p>[depthRow] holds the depth of every output pixel of this row. When the
     * two texels around the tap sit on different objects their average is a
     * colour that exists nowhere in the artwork - a light seam right on the
     * contour, which at half-width compositing reads as a dotted line. In that
     * case the nearer texel is returned unchanged.
     */
    private static int sampleRow(int[] pixels, float[] depthRow, int width,
                                 int row, float sx, float d0) {
        if (sx <= 0f) {
            return pixels[row];
        }
        if (sx >= width - 1) {
            return pixels[row + width - 1];
        }
        final int x0 = (int) sx;
        final float t = sx - x0;
        final int c0 = pixels[row + x0];
        if (t <= 0.001f) {
            return c0;
        }
        final int c1 = pixels[row + x0 + 1];
        if (Math.abs(depthRow[x0] - d0) > DEPTH_EDGE
                || Math.abs(depthRow[x0 + 1] - d0) > DEPTH_EDGE) {
            // Mixed foreground/background: keep the sharper of the two.
            return Math.abs(depthRow[x0] - d0) <= Math.abs(depthRow[x0 + 1] - d0)
                    ? c0 : c1;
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
        // 10% -> 0.004 (barely there), 55% -> 0.024 (natural), 100% -> 0.045.
        // The top used to be 0.036, only 1.7x the default, which on a page with
        // a narrow depth range was hard to tell apart from the middle of the
        // slider; the extra headroom is what makes the control readable.
        return 0.004f + (p - 10) / 90f * 0.041f;
    }
}
