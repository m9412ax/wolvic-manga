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
 * <p>The geometry follows the reference player's two shaders
 * ({@code photo.gdshader} for photographs, {@code video_rvm_pair.gdshader} for
 * the matted path). Both do the same thing, and it is the opposite of the
 * naive depth warp:
 *
 * <p>A forward warp moves every source pixel to where its own parallax puts it.
 * Near content then slides over far content, and the pixels it uncovers have to
 * be invented - that invention is the smear beside a silhouette, and on a face
 * it reads as a duplicated half of a body. The reference does the inverse: for
 * every <em>output</em> pixel it solves which source point would have landed
 * there, and samples that one. The mapping
 *
 * <pre>  f(s) = s + side * (near(s) - convergence) * k</pre>
 *
 * <p>is monotone in {@code s} (the slope is {@code 1 + dn/ds * k}, and
 * {@code k} is a couple of percent of the width), so the solve is a bracketed
 * search: the source of a near sample can only be within
 * {@code [shown - (1-conv)k, shown + conv*k]} of the output column. The
 * reference bisects that bracket six times and then takes one fixed-point step,
 * which is exact wherever the depth is locally constant. Nothing is invented,
 * near content compresses its neighbour instead of covering it, and no edge is
 * ever sampled from two objects.
 *
 * <p>Everything is per eye and per pixel: each eye gets a complete, physically
 * consistent picture, so the two images the compositor hands out cannot beat
 * against each other. That is why this path shows no ghosting at strengths that
 * would tear a forward warp apart.
 *
 * <p>Calibration is the reference's own: a full near-to-far sweep spans
 * {@link #BASE_PARALLAX} of the image width, and the depth that stays on the
 * screen plane is {@link #CONVERGENCE}. Both are taken from the shaders, so the
 * "50 %" position of the slider means what it means in the reference player.
 */
public final class Manga3DConverter {

    private static final String TAG = "Manga3D";

    /**
     * Full-scale parallax as a fraction of the eye width (near 0 -> 1).
     * Straight from {@code photo.gdshader}, where the per-pixel shift is
     * {@code (near - 0.35) * 0.0175 * depth_strength}, and from
     * {@code video_rvm_pair.gdshader}, where the same number is
     * {@code depth_shift * 0.5} with {@code depth_shift = 0.035}.
     */
    public static final float BASE_PARALLAX = 0.0175f;

    /** Depth that sits exactly on the screen plane (both reference shaders). */
    public static final float CONVERGENCE = 0.35f;

    /**
     * The parallax is eased to zero over this fraction of the width. The
     * reference simply discards outside the picture; the reader draws a page
     * that ends, and a hard jump there slices whatever touches the border.
     */
    private static final float EDGE_EASE = 0.03f;

    /** Half-width of the smooth band around the convergence plane over which
     *  the foreground gain ramps (see {@link #foregroundGain}). */
    private static final float FG_BAND = 0.18f;

    /** How much of the requested foreground gain is taken back from the far
     *  half. Full symmetry would push the background off the screen. */
    private static final float FG_FAR_LOSS = 0.85f;

    private Manga3DConverter() {
    }

    /**
     * @param source      flat page (any size, will be scaled to outW x outH)
     * @param depth       inverse depth 0..1 from {@link Manga3DDepth}
     * @param outW        width of each eye image
     * @param outH        height of each eye image
     * @param strength    full-scale parallax as a fraction of outW
     *                    ({@link #BASE_PARALLAX} at 50 %)
     * @param convergence depth that sits exactly on the screen plane
     * @return {left, right}, or {@code null} when the input is unusable
     */
    public static Bitmap[] buildEyes(Bitmap source, Manga3DDepth.Depth depth,
                                     int outW, int outH,
                                     float strength, float convergence) {
        if (source == null || source.isRecycled() || depth == null
                || depth.data == null || outW < 16 || outH < 16) {
            return null;
        }
        final long start = System.currentTimeMillis();
        Bitmap scaled = source;
        if (source.getWidth() != outW || source.getHeight() != outH) {
            // Step-halving + unsharp instead of a single bilinear tap: the eye
            // is usually a downscale of the page, and plain bilinear drops
            // every other stroke of a glyph. The extra edge contrast is what
            // keeps 3D text readable.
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
        final float[] near = resampleDepth(depth, outW, outH);
        if (near == null) {
            return null;
        }
        stretchDepth(near);

        Bitmap left = composeEye(pixels, near, null, outW, outH, 0, strength, convergence);
        Bitmap right = composeEye(pixels, near, null, outW, outH, 1, strength, convergence);
        if (left == null || right == null) {
            return null;
        }
        Log.d(TAG, "reproject " + outW + "x" + outH + " k=" + strength
                + " conv=" + convergence + " in "
                + (System.currentTimeMillis() - start) + " ms");
        return new Bitmap[]{left, right};
    }

    /**
     * Renders both eyes from an already sampled page and depth field, with the
     * foreground/background depth split of {@link #foregroundGain}.
     *
     * <p>{@link Manga3DCutout} uses this instead of solving a separate field for
     * the subject: the two modes then differ only in how depth is distributed,
     * never in where a displacement field begins or ends.
     *
     * @param foreground 0 = even depth, 0.45 = subject stands out and the
     *                   scenery flattens (the reference's default direction)
     */
    static Bitmap[] composeEyes(int[] pixels, float[] near, int outW, int outH,
                                float strength, float convergence, float foreground) {
        final int n = outW * outH;
        if (pixels.length < n || near.length < n) {
            return null;
        }
        final int[] dst = new int[n];
        Bitmap left = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        if (!composeInto(dst, pixels, near, null, outW, outH, 0,
                strength, convergence, foreground, null)) {
            left.recycle();
            return null;
        }
        left.setPixels(dst, 0, outW, 0, 0, outW, outH);
        Bitmap right = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        if (!composeInto(dst, pixels, near, null, outW, outH, 1,
                strength, convergence, foreground, null)) {
            left.recycle();
            right.recycle();
            return null;
        }
        right.setPixels(dst, 0, outW, 0, 0, outW, outH);
        return new Bitmap[]{left, right};
    }

    /**
     * Renders one eye. Shared with {@link Manga3DCutout}, which hands in a
     * per-layer depth field instead of the raw one.
     *
     * @param eye 0 = left, 1 = right
     */
    static Bitmap composeEye(int[] pixels, float[] near, float[] alpha,
                             int outW, int outH, int eye,
                             float strength, float convergence) {
        final float[] out = new float[1];
        final int[] dst = new int[outW * outH];
        if (!composeInto(dst, pixels, near, alpha, outW, outH, eye, strength, convergence, out)) {
            return null;
        }
        Bitmap bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        bmp.setPixels(dst, 0, outW, 0, 0, outW, outH);
        return bmp;
    }

    /**
     * The whole per-eye pass, into a caller-owned buffer.
     *
     * <p>One row at a time: the near field of the row is copied once, then each
     * output column solves its own source column. The solve is the reference's
     * bracketed bisection - it assumes nothing about the depth being smooth, so
     * a step in the depth map is handled as a step. An earlier version built a
     * monotone display table and inverted it, which is faster but wrong: at a
     * silhouette the table keeps the farther plane's display position, so a
     * thin near object (a finger, a blade, a hair strand) collapses into a
     * single column. Bisecting locally never has that failure mode.
     */
    static boolean composeInto(int[] dst, int[] pixels, float[] near, float[] alpha,
                               int outW, int outH, int eye,
                               float strength, float convergence, float[] stats) {
        return composeInto(dst, pixels, near, alpha, outW, outH, eye,
                strength, convergence, 0f, stats);
    }

    /**
     * The same pass with a foreground/background depth split.
     *
     * <p>{@code foreground} reallocates depth between near and far instead of
     * moving any layer: the reference player's "3D foreground scale", described
     * as <em>people and nearby things get more depth and the background
     * flattens</em>. A subject then separates from its surroundings because its
     * parallax is larger, not because it was cut out and shifted - which is why
     * this cannot produce a seam at the silhouette.
     *
     * <p>Solving two different displacement fields (one for the cut-out, one
     * for the fill) was what produced the torn, stretched edges: at the matte
     * boundary the two fields disagree, and the contour rocks between them by
     * the difference of their parallax. One field, one mapping, no seam.
     */
    static boolean composeInto(int[] dst, int[] pixels, float[] near, float[] alpha,
                               int outW, int outH, int eye,
                               float strength, float convergence, float foreground,
                               float[] stats) {
        final int n = outW * outH;
        if (pixels.length < n || near.length < n) {
            return false;
        }
        // Left eye: near content moves right, in front of the screen (the
        // reference's `side = view == 0 ? 1 : -1`).
        final float side = eye == 0 ? 1f : -1f;
        final float conv = convergence;
        final float invW = 1f / Math.max(1, outW - 1);
        final float[] nearRow = new float[outW];
        float peak = 0f;
        final boolean shape = foreground != 0f;

        for (int y = 0; y < outH; y++) {
            final int row = y * outW;
            System.arraycopy(near, row, nearRow, 0, outW);
            if (shape) {
                for (int i = 0; i < outW; i++) {
                    final float t = nearRow[i] - conv;
                    nearRow[i] = conv + t * foregroundGain(t, foreground);
                }
            }
            for (int x = 0; x < outW; x++) {
                final float u = x * invW;
                final float ease = edgeEase(u);
                final float p = solve(nearRow, outW, u, side, strength * ease, conv);
                final float mag = Math.abs(p - u);
                if (mag > peak) {
                    peak = mag;
                }
                final float col = p * (outW - 1);
                // Less than half a pixel of parallax: hand over the original
                // texel untouched. Anything on the screen plane - the paper,
                // lettering, panel borders - then keeps its exact pixels
                // instead of passing through a bilinear tap, which is the
                // difference between "3D text" and "3D text that looks soft".
                // The reference gets the same result analytically by pinning
                // whole text regions to the convergence depth; here it costs
                // one comparison.
                if (Math.abs(col - x) < 0.5f) {
                    dst[row + x] = pixels[row + x];
                } else {
                    dst[row + x] = sampleRow(pixels, row, outW, col);
                }
            }
        }
        if (stats != null && stats.length > 0) {
            stats[0] = peak;
        }
        return true;
    }

    /**
     * Gain applied to {@code (near - convergence)} to reallocate depth.
     *
     * <p>The reference's "3D foreground scale" moves the split one way: near
     * content gains depth, far content loses it. Positive: a subject stands out
     * and the scenery flattens. The transition is smoothstepped over
     * {@link #FG_BAND} either side of the convergence plane, so the gain - and
     * therefore the displacement - is continuous. A hard split here would put a
     * visible crease on everything that happens to sit at that depth.
     */
    static float foregroundGain(float t, float foreground) {
        final float w = smoothstep(-FG_BAND, FG_BAND, t);
        final float far = 1f - foreground * FG_FAR_LOSS;
        final float nearGain = 1f + foreground;
        return far + (nearGain - far) * w;
    }

    private static float smoothstep(float a, float b, float x) {
        float t = (x - a) / (b - a);
        if (t < 0f) {
            t = 0f;
        } else if (t > 1f) {
            t = 1f;
        }
        return t * t * (3f - 2f * t);
    }

    /** 0 at the page border, 1 inside: the parallax is eased to the screen
     *  plane so the edge of the page is continuous (see EDGE_EASE). */
    /**
     * Local contrast, the reference player's {@code sharpen_rgb}.
     *
     * <p>It is applied to the finished eye image, after the reprojection, which
     * is where the reference applies it too. Three reasons it is here and not
     * somewhere earlier: the reprojection resamples, the layer is composited
     * once more by the panel, and the panel is then sampled again by the
     * compositor - each of those softens, and none of them is undone by
     * anything else in the pipeline.
     *
     * <p>Verbatim from the reference: the detail term is clamped to +/-0.04
     * before it is added, and the result is clamped to the range of the five
     * samples, so the filter cannot ring or brighten an edge into a halo. Its
     * two presets are 0.2 and 0.6.
     *
     * @param strength 0 disables; the reference's presets are 0.2 and 0.6
     */
    public static void sharpen(Bitmap image, float strength) {
        if (image == null || image.isRecycled() || strength <= 0f) {
            return;
        }
        final int w = image.getWidth();
        final int h = image.getHeight();
        if (w < 3 || h < 3) {
            return;
        }
        final int[] px = new int[w * h];
        image.getPixels(px, 0, w, 0, 0, w, h);
        final int[] out = px.clone();
        final float cap = 0.04f * 255f;
        for (int y = 1; y < h - 1; y++) {
            final int row = y * w;
            for (int x = 1; x < w - 1; x++) {
                final int i = row + x;
                final int c = px[i];
                final int n = px[i - w];
                final int s = px[i + w];
                final int e = px[i + 1];
                final int wv = px[i - 1];
                // Masked, not shifted: an opaque pixel has its alpha byte set,
                // so an arithmetic shift sign-extends and hands the channel a
                // negative value. That is what turned the edges red and green.
                int r = sharpenChannel((c >> 16) & 0xFF, (n >> 16) & 0xFF,
                        (s >> 16) & 0xFF, (e >> 16) & 0xFF, (wv >> 16) & 0xFF,
                        strength, cap);
                int g = sharpenChannel((c >> 8) & 0xFF, (n >> 8) & 0xFF,
                        (s >> 8) & 0xFF, (e >> 8) & 0xFF, (wv >> 8) & 0xFF,
                        strength, cap);
                int b = sharpenChannel(c & 0xFF, n & 0xFF, s & 0xFF, e & 0xFF,
                        wv & 0xFF, strength, cap);
                out[i] = (c & 0xFF000000) | (r << 16) | (g << 8) | b;
            }
        }
        image.setPixels(out, 0, w, 0, 0, w, h);
    }

    private static int sharpenChannel(int c, int n, int s, int e, int wv,
                                      float strength, float cap) {
        final int lo = Math.min(c, Math.min(Math.min(n, s), Math.min(e, wv)));
        final int hi = Math.max(c, Math.max(Math.max(n, s), Math.max(e, wv)));
        float d = (c - (n + s + e + wv) * 0.25f) * strength;
        if (d > cap) {
            d = cap;
        } else if (d < -cap) {
            d = -cap;
        }
        int v = (int) (c + d + 0.5f);
        if (v < lo) {
            v = lo;
        } else if (v > hi) {
            v = hi;
        }
        return v & 0xFF;
    }

    static float edgeEase(float u) {
        float e = Math.min(u / EDGE_EASE, (1f - u) / EDGE_EASE);
        if (e > 1f) {
            e = 1f;
        } else if (e < 0f) {
            e = 0f;
        }
        return e * e * (3f - 2f * e);
    }

    /**
     * Source position {@code s} in 0..1 whose own parallax lands on {@code u}.
     *
     * <p>Straight from the reference's {@code depth_parallax()}: the candidate
     * can only sit within {@code [u - (1-conv)k, u + conv*k]}, five bisection
     * steps pin it, and one fixed-point step finishes exactly wherever the
     * depth is locally constant - which is every flat region, so a page's
     * artwork is reproduced without any resampling error there.
     */
    static float solve(float[] nearRow, int w, float u, float side,
                       float k, float conv) {
        if (k <= 0f) {
            return u;
        }
        final float a = u - side * (1f - conv) * k;
        final float b = u + side * conv * k;
        float lo = Math.min(a, b);
        float hi = Math.max(a, b);
        float p = u;
        for (int i = 0; i < 5; i++) {
            p = 0.5f * (lo + hi);
            final float n = nearAt(nearRow, w, p);
            if (p + side * (n - conv) * k > u) {
                hi = p;
            } else {
                lo = p;
            }
        }
        p = 0.5f * (lo + hi);
        p = u - side * (nearAt(nearRow, w, p) - conv) * k;
        if (p < 0f) {
            return 0f;
        }
        return p > 1f ? 1f : p;
    }

    /** Linear read of one row of the near field, clamped at both ends. */
    static float nearAt(float[] nearRow, int w, float p) {
        final float f = p * (w - 1);
        if (f <= 0f) {
            return nearRow[0];
        }
        if (f >= w - 1) {
            return nearRow[w - 1];
        }
        final int i = (int) f;
        final float t = f - i;
        return nearRow[i] * (1f - t) + nearRow[i + 1] * t;
    }

    /**
     * Horizontal bilinear tap inside one row, clamped at the borders.
     *
     * <p>The reference samples its texture the same way. Unlike a forward warp
     * there is no second object to blend in: the inverse mapping already chose
     * the one source point that belongs at this output pixel.
     */
    static int sampleRow(int[] pixels, int row, int width, float sx) {
        if (sx <= 0f) {
            return pixels[row];
        }
        if (sx >= width - 1) {
            return pixels[row + width - 1];
        }
        final int x0 = (int) sx;
        final float t = sx - x0;
        final int c0 = pixels[row + x0];
        if (t <= 0.002f) {
            return c0;
        }
        final int c1 = pixels[row + x0 + 1];
        if (t >= 0.998f) {
            return c1;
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

    /**
     * Stretches the page's own depth range onto the full 0..1 scale.
     *
     * <p>DA2 is trained on photographs and returns a compressed range for line
     * art: a typical manga page comes back using the middle third of the
     * scale, so {@link #BASE_PARALLAX} is only ever applied to a third of its
     * nominal swing and the warp reads as a gentle nudge. Mapping the 2nd to
     * the 98th percentile onto 0.04..0.96 spends the whole budget on the depth
     * the page actually has, which is what separates this mode from the
     * cut-out: here the scenery recedes and the figure sits inside it, instead
     * of the figure alone leaving the page.
     */
    static void stretchDepth(float[] d) {
        final int n = d.length;
        if (n == 0) {
            return;
        }
        final int[] hist = new int[256];
        for (int i = 0; i < n; i++) {
            float v = d[i];
            if (v < 0f) {
                v = 0f;
            } else if (v > 1f) {
                v = 1f;
            }
            hist[(int) (v * 255f)]++;
        }
        final int loCut = Math.max(1, (int) (n * 0.02f));
        final int hiCut = Math.max(1, (int) (n * 0.02f));
        int acc = 0;
        int loBin = 0;
        for (int b = 0; b < 256; b++) {
            acc += hist[b];
            if (acc >= loCut) {
                loBin = b;
                break;
            }
        }
        acc = 0;
        int hiBin = 255;
        for (int b = 255; b >= 0; b--) {
            acc += hist[b];
            if (acc >= hiCut) {
                hiBin = b;
                break;
            }
        }
        if (hiBin - loBin < 8) {
            return;
        }
        final float lo = loBin / 255f;
        final float hi = hiBin / 255f;
        final float k = 0.92f / (hi - lo);
        for (int i = 0; i < n; i++) {
            float v = 0.04f + (d[i] - lo) * k;
            if (v < 0f) {
                v = 0f;
            } else if (v > 1f) {
                v = 1f;
            }
            d[i] = v;
        }
    }

    /**
     * Bilinear depth resample to the eye size, clamped at the borders.
     *
     * <p>One binomial pass along each axis afterwards: a ViT depth backbone
     * quantises its overview to 14-pixel patches, and that blockiness becomes
     * blocky parallax, which the eye reads as a dotted line following every
     * silhouette. The blur is symmetric, so the contour stays where it was.
     */
    static float[] resampleDepth(Manga3DDepth.Depth depth, int w, int h) {
        final int dw = depth.width;
        final int dh = depth.height;
        if (dw < 2 || dh < 2) {
            return null;
        }
        final float[] src = depth.data;
        final float[] out = new float[w * h];
        final float sx = (dw - 1) / (float) Math.max(1, w - 1);
        final float sy = (dh - 1) / (float) Math.max(1, h - 1);
        for (int y = 0; y < h; y++) {
            final float fy = y * sy;
            int y0 = (int) fy;
            if (y0 > dh - 2) {
                y0 = dh - 2;
            }
            final int y1 = y0 + 1;
            final float ty = Math.max(0f, Math.min(1f, fy - y0));
            final int rowA = y0 * dw;
            final int rowB = y1 * dw;
            final int row = y * w;
            for (int x = 0; x < w; x++) {
                final float fx = x * sx;
                int x0 = (int) fx;
                if (x0 > dw - 2) {
                    x0 = dw - 2;
                }
                final int x1 = x0 + 1;
                final float tx = Math.max(0f, Math.min(1f, fx - x0));
                final float a = src[rowA + x0] * (1 - tx) + src[rowA + x1] * tx;
                final float b = src[rowB + x0] * (1 - tx) + src[rowB + x1] * tx;
                out[row + x] = a * (1 - ty) + b * ty;
            }
        }
        if (w >= 3) {
            final float[] tmp = new float[out.length];
            for (int y = 0; y < h; y++) {
                final int row = y * w;
                for (int x = 0; x < w; x++) {
                    final int l = row + Math.max(0, x - 1);
                    final int r = row + Math.min(w - 1, x + 1);
                    tmp[row + x] = (out[l] + 2f * out[row + x] + out[r]) * 0.25f;
                }
                System.arraycopy(tmp, row, out, row, w);
            }
        }
        return out;
    }

    /** Maps the 10..100 setting onto the parallax range.
     *
     * <p>50 % is the reference player's own calibration
     * ({@link #BASE_PARALLAX}), so the default position of the slider means the
     * same thing here. The reference exposes no upper end, but its shaders
     * multiply the calibrated shift by a plain {@code depth_strength}, so twice
     * that figure at 100 % is the natural extension. Because each eye is solved
     * independently, the doubled range still shows no ghosting - it only reads
     * as a deeper stage.
     */
    public static float strengthFromPercent(int percent) {
        int p = Math.max(10, Math.min(100, percent));
        return BASE_PARALLAX * (p / 50f);
    }
}
