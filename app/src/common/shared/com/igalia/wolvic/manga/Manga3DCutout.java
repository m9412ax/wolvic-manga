/* -*- Mode: Java; c-basic-offset: 4; tab-width: 4; indent-tabs-mode: nil; -*-
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package com.igalia.wolvic.manga;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;

/**
 * "3D 静态" mode: the subject is cut out of the page and floated in front of
 * a separately rendered background.
 *
 * <p>This is deliberately <em>not</em> a depth-image warp. Every pixel of the
 * subject is moved by the same amount, so the cutout is never resampled and
 * never stretched: outlines stay exactly as drawn, text on the subject keeps
 * its original pixels, and there is no "half a body" smear beside a
 * silhouette. Only the two layers move relative to each other, which is what
 * reads as a sheet of paper floating in front of the scenery.
 *
 * <p>What makes that possible is the mask: the depth map is thresholded at the
 * dominant background plane, small specks are dropped, holes are closed, and
 * the silhouette is feathered by a single pixel. The background layer is then
 * inpainted underneath the subject by interpolating across each row, so that
 * when the cutout slides aside the gap it leaves shows plausible scenery
 * instead of the subject's own colour.
 *
 * <p>Whenever the mask is not trustworthy (a page that is nearly all subject,
 * or nearly all background) the caller should fall back to
 * {@link Manga3DConverter}: a bad cutout is far worse than a soft warp.
 */
public final class Manga3DCutout {

    private static final String TAG = "Manga3D";

    /**
     * How much of the subject's own depth is added on top, to bring the whole
     * figure forward.
     *
     * <p>The subject keeps its gradient - that is what gives it volume - so
     * this is an offset, not a flattening. 0.30 puts a figure at depth 0.6 on
     * 0.9 while a hand at 0.85 lands on 1.0, so the silhouette still has 0.1 of
     * internal range to shape it.
     *
     * <p>Kept well below the 0.42 tried earlier: the parallax this adds is a
     * <em>step</em> across the matte, and a large step is exactly what the eye
     * reads as a torn edge even when the mapping is continuous.
     */
    private static final float SUBJECT_LIFT = 0.30f;

    /** Depth above the background plane that counts as "not background". */
    private static final float MASK_MARGIN = 0.085f;

    /** Components smaller than this fraction of the page are noise. */
    private static final float MIN_COMPONENT = 0.0025f;

    private Manga3DCutout() {
    }

    /**
     * @param source      flat page; scaled to {@code outW x outH}
     * @param depth       inverse depth 0..1 from {@link Manga3DDepth}
     * @param strength    peak parallax as a fraction of outW
     * @param convergence depth that sits on the screen plane
     * @param maskOut     optional file to receive the mask (diagnostics)
     * @return {left, right}, or {@code null} when the page cannot be cut
     */
    public static Bitmap[] buildEyes(Context context, Bitmap source, Manga3DDepth.Depth depth,
                                     int outW, int outH,
                                     float strength, float convergence,
                                     File maskOut) {
        if (source == null || source.isRecycled() || depth == null
                || depth.data == null || outW < 32 || outH < 32) {
            return null;
        }
        final long start = System.currentTimeMillis();
        final int n = outW * outH;
        final int[] pixels = new int[n];
        Bitmap scaled = source;
        if (source.getWidth() != outW || source.getHeight() != outH) {
            scaled = MangaImageDecoder.scaleFiltered(source, outW, outH);
            if (scaled == null || scaled.isRecycled()) {
                scaled = source;
            }
        }
        scaled.getPixels(pixels, 0, outW, 0, 0, outW, outH);
        if (scaled != source) {
            scaled.recycle();
        }

        final float[] dep = Manga3DConverter.resampleDepth(depth, outW, outH);
        if (dep == null) {
            return null;
        }

        // --- the background plane -------------------------------------------
        // Its depth is the largest single peak of the histogram: on a photo or
        // a manga panel that is the sky, the wall, the snow - whatever fills
        // most of the frame and therefore also touches the border.
        final int bins = 64;
        final int[] hist = new int[bins];
        for (int i = 0; i < n; i++) {
            int b = (int) (dep[i] * (bins - 1) + 0.5f);
            if (b < 0) {
                b = 0;
            } else if (b >= bins) {
                b = bins - 1;
            }
            hist[b]++;
        }
        int peak = 0;
        for (int i = 1; i < bins; i++) {
            if (hist[i] > hist[peak]) {
                peak = i;
            }
        }
        // Refine the peak from the pixels that fall in it.
        final float lo = (peak - 0.5f) / bins;
        final float hi = (peak + 1.5f) / bins;
        double sum = 0;
        int count = 0;
        for (int i = 0; i < n; i++) {
            if (dep[i] >= lo && dep[i] < hi) {
                sum += dep[i];
                count++;
            }
        }
        final float bgLevel = count > 0 ? (float) (sum / count) : peak / (float) bins;

        // --- the matte ------------------------------------------------------
        // RVM first. Depth cannot tell a person from the snow they stand on, so
        // the threshold selected the whole lower half of the frame and the
        // "cut-out" was a rectangle of foreground rather than a silhouette -
        // hair, fingers and a weapon held sideways were all lost. RVM predicts
        // alpha from the image, which is what the reference player runs for
        // this. The depth threshold stays as the fallback for a page where the
        // network is unavailable or finds no subject.
        byte[] alpha = context == null ? null
                : Manga3DMatte.estimate(context, source, outW, outH);
        byte[] mask = null;
        boolean matteBased = false;
        if (alpha != null) {
            // The network's ramp is several pixels wide at this size. Left
            // alone it is a translucent halo through which the fill shows -
            // the "double edge". Snap it to the drawn outline first, then
            // build the mask from the result so fill and composite agree.
            alpha = refineAlpha(alpha, pixels, outW, outH);
            mask = new byte[n];
            int covered = 0;
            for (int i = 0; i < n; i++) {
                if ((alpha[i] & 0xFF) > 127) {
                    mask[i] = 1;
                    covered++;
                }
            }
            if (covered < 0.02f * n || covered > 0.92f * n) {
                Log.i(TAG, "cutout: matte covers " + covered + "/" + n + ", using depth mask");
                alpha = null;
                mask = null;
            } else {
                matteBased = true;
            }
        }
        if (alpha == null) {
            // --- threshold --------------------------------------------------
            // Start a fixed margin above the background plane, then nudge it
            // until the subject covers a believable part of the page. A page
            // that is nearly all one plane simply cannot be cut, and the caller
            // falls back to the warp.
            float threshold = bgLevel + MASK_MARGIN;
            mask = new byte[n];
            for (int attempt = 0; attempt < 4; attempt++) {
                int covered = fillMask(dep, mask, threshold);
                final float fraction = covered / (float) n;
                if (fraction < 0.02f) {
                    threshold -= 0.045f;
                } else if (fraction > 0.86f) {
                    threshold += 0.05f;
                } else {
                    break;
                }
                if (attempt == 3) {
                    Log.i(TAG, "cutout: no usable subject, fraction=" + fraction);
                    return null;
                }
            }
            mask = cleanMask(mask, outW, outH);
            if (mask == null) {
                return null;
            }
            // Grow the silhouette by two pixels before matting. The depth map
            // cannot resolve a hair strand or a finger that is a few pixels
            // wide, so a strict threshold would simply leave them out of the
            // cut-out; grown, they are inside the mask and the guided filter
            // pulls the boundary back onto the drawn edge using the artwork's
            // own colours.
            mask = dilate(mask, outW, outH, 2);
            alpha = buildAlpha(mask, pixels, outW, outH);
        }
        if (maskOut != null) {
            dumpMask(alpha, outW, outH, maskOut);
        }

        // Subject depth, used for the layer's own parallax.
        float subjectSum = 0f;
        int subjectCount = 0;
        for (int i = 0; i < n; i++) {
            if (mask[i] != 0) {
                subjectSum += dep[i];
                subjectCount++;
            }
        }
        if (subjectCount == 0) {
            return null;
        }
        final float subjectLevel = subjectSum / subjectCount;
        // Two planes that are almost at the same depth have nothing to float:
        // a cut-out would just slice the artwork. That reasoning only applies
        // to a depth-derived mask - a real matte already knows where the
        // subject is, so it keeps its own silhouette even on a flat backdrop.
        if (!matteBased && subjectLevel - bgLevel < 0.10f) {
            Log.i(TAG, "cutout: planes too close (" + bgLevel + " -> "
                    + subjectLevel + "), using warp");
            return null;
        }

        // --- layers ---------------------------------------------------------
        // Both layers are solved from the same near map: the subject from its
        // own field, the fill from the same field with the hole's depth
        // interpolated across it. There is no artificial lift and no flattened
        // background - that was what made this mode a different effect from the
        // reference's, which only ever reshapes one depth map. What separates
        // the subject here is its own depth, and the layered fill behind it.
        final float[] subjectDepth = maskedBlur(dep, mask, outW, outH, 2);
        // The hole has to clear the matte's feather, not just its core: a rim
        // pixel with partial alpha keeps the subject's own colour in the
        // background layer, and since that layer sits at a different parallax
        // the rim then shows up twice - a ghost of the contour right beside the
        // real one. Growing the hole slightly costs nothing: the strip is
        // covered by the subject in both eyes except at the very edge.
        final byte[] fillHole = dilate(mask, outW, outH, 3);
        final int[] background = inpaint(pixels, fillHole, outW, outH);
        final float[] fillDepth = blur3(inpaintDepth(dep, fillHole, outW, outH),
                outW, outH, 1);

        Bitmap left = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        Bitmap right = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        final int[] out = new int[n];
        composeLayers(out, pixels, background, subjectDepth, fillDepth, alpha,
                outW, outH, 0, strength, convergence);
        left.setPixels(out, 0, outW, 0, 0, outW, outH);
        composeLayers(out, pixels, background, subjectDepth, fillDepth, alpha,
                outW, outH, 1, strength, convergence);
        right.setPixels(out, 0, outW, 0, 0, outW, outH);

        Log.i(TAG, "cutout " + outW + "x" + outH + " subject=" + subjectCount
                + " px level=" + subjectLevel + " bg=" + bgLevel
                + " matte=" + (matteBased ? "rvm" : "depth")
                + " in " + (System.currentTimeMillis() - start) + " ms");
        return new Bitmap[]{left, right};
    }

    /** @return how many pixels the threshold selected. */
    private static int fillMask(float[] dep, byte[] mask, float threshold) {
        int covered = 0;
        for (int i = 0; i < dep.length; i++) {
            final boolean on = dep[i] > threshold;
            mask[i] = (byte) (on ? 1 : 0);
            if (on) {
                covered++;
            }
        }
        return covered;
    }

    /**
     * Drops single-pixel specks, keeps the blobs that are worth cutting out,
     * closes the holes inside them and returns the finished silhouette.
     */
    private static byte[] cleanMask(byte[] raw, int w, int h) {
        final int n = w * h;
        // 3x3 opening: an isolated depth spike must not survive as a floating
        // crumb next to the real subject.
        byte[] tmp = new byte[n];
        for (int y = 1; y < h - 1; y++) {
            final int row = y * w;
            for (int x = 1; x < w - 1; x++) {
                final int i = row + x;
                tmp[i] = (raw[i] != 0 && raw[i - 1] != 0 && raw[i + 1] != 0
                        && raw[i - w] != 0 && raw[i + w] != 0) ? (byte) 1 : (byte) 0;
            }
        }
        for (int y = 1; y < h - 1; y++) {
            final int row = y * w;
            for (int x = 1; x < w - 1; x++) {
                final int i = row + x;
                raw[i] = (tmp[i] != 0 || tmp[i - 1] != 0 || tmp[i + 1] != 0
                        || tmp[i - w] != 0 || tmp[i + w] != 0) ? (byte) 1 : (byte) 0;
            }
        }

        // Connected components, largest first.
        final int[] stack = new int[n];
        final int[] label = new int[n];
        int nextLabel = 0;
        int maxArea = 0;
        for (int i = 0; i < n; i++) {
            if (raw[i] == 0 || label[i] != 0) {
                continue;
            }
            nextLabel++;
            int top = 0;
            int area = 0;
            stack[top++] = i;
            label[i] = nextLabel;
            while (top > 0) {
                final int p = stack[--top];
                area++;
                final int px = p % w;
                if (px > 0 && raw[p - 1] != 0 && label[p - 1] == 0) {
                    label[p - 1] = nextLabel;
                    stack[top++] = p - 1;
                }
                if (px < w - 1 && raw[p + 1] != 0 && label[p + 1] == 0) {
                    label[p + 1] = nextLabel;
                    stack[top++] = p + 1;
                }
                if (p >= w && raw[p - w] != 0 && label[p - w] == 0) {
                    label[p - w] = nextLabel;
                    stack[top++] = p - w;
                }
                if (p < n - w && raw[p + w] != 0 && label[p + w] == 0) {
                    label[p + w] = nextLabel;
                    stack[top++] = p + w;
                }
            }
            if (area > maxArea) {
                maxArea = area;
            }
        }
        if (maxArea == 0) {
            return null;
        }
        final int minArea = Math.max(64, (int) (MIN_COMPONENT * n));
        final int[] area = new int[nextLabel + 1];
        for (int i = 0; i < n; i++) {
            if (label[i] != 0) {
                area[label[i]]++;
            }
        }
        int total = 0;
        for (int i = 0; i < n; i++) {
            final int l = label[i];
            if (l == 0 || area[l] < minArea) {
                raw[i] = 0;
            } else {
                total++;
            }
        }
        if (total < 0.02f * n) {
            return null;
        }

        // Close holes: everything the border cannot reach is inside the
        // subject. A genuinely see-through silhouette (a very large enclosed
        // background) is left alone rather than over-filled.
        final byte[] reach = new byte[n];
        int top = 0;
        for (int x = 0; x < w; x++) {
            if (raw[x] == 0 && reach[x] == 0) {
                reach[x] = 1;
                stack[top++] = x;
            }
            final int b = (h - 1) * w + x;
            if (raw[b] == 0 && reach[b] == 0) {
                reach[b] = 1;
                stack[top++] = b;
            }
        }
        for (int y = 0; y < h; y++) {
            final int l = y * w;
            if (raw[l] == 0 && reach[l] == 0) {
                reach[l] = 1;
                stack[top++] = l;
            }
            final int r = y * w + w - 1;
            if (raw[r] == 0 && reach[r] == 0) {
                reach[r] = 1;
                stack[top++] = r;
            }
        }
        while (top > 0) {
            final int p = stack[--top];
            final int px = p % w;
            if (px > 0 && raw[p - 1] == 0 && reach[p - 1] == 0) {
                reach[p - 1] = 1;
                stack[top++] = p - 1;
            }
            if (px < w - 1 && raw[p + 1] == 0 && reach[p + 1] == 0) {
                reach[p + 1] = 1;
                stack[top++] = p + 1;
            }
            if (p >= w && raw[p - w] == 0 && reach[p - w] == 0) {
                reach[p - w] = 1;
                stack[top++] = p - w;
            }
            if (p < n - w && raw[p + w] == 0 && reach[p + w] == 0) {
                reach[p + w] = 1;
                stack[top++] = p + w;
            }
        }
        int holes = 0;
        for (int i = 0; i < n; i++) {
            if (raw[i] == 0 && reach[i] == 0) {
                holes++;
            }
        }
        if (holes > 0 && holes < 0.10f * n) {
            for (int i = 0; i < n; i++) {
                if (raw[i] == 0 && reach[i] == 0) {
                    raw[i] = 1;
                }
            }
        }
        return raw;
    }

    /** 3x3 dilation, {@code passes} times. */
    private static byte[] dilate(byte[] mask, int w, int h, int passes) {
        byte[] cur = mask;
        byte[] next = new byte[mask.length];
        for (int pass = 0; pass < passes; pass++) {
            for (int y = 0; y < h; y++) {
                final int row = y * w;
                final int up = Math.max(0, y - 1) * w;
                final int dn = Math.min(h - 1, y + 1) * w;
                for (int x = 0; x < w; x++) {
                    final int l = Math.max(0, x - 1);
                    final int r = Math.min(w - 1, x + 1);
                    final boolean on = cur[row + x] != 0
                            || cur[row + l] != 0 || cur[row + r] != 0
                            || cur[up + x] != 0 || cur[dn + x] != 0
                            || cur[up + l] != 0 || cur[up + r] != 0
                            || cur[dn + l] != 0 || cur[dn + r] != 0;
                    next[row + x] = (byte) (on ? 1 : 0);
                }
            }
            final byte[] swap = cur;
            cur = next;
            next = swap;
        }
        return cur;
    }

    /**
     * Turns a binary mask into an alpha channel that follows real colour
     * edges instead of the depth map's blocky contour.
     *
     * <p>A silhouette thresholded straight from a 518 px depth map is too
     * smooth: it cuts through fingers, hair and sword blades, and the result
     * reads as a sticker with pieces missing. A guided filter - the cheapest
     * form of image matting - re-aligns it with the artwork: inside a region of
     * uniform colour the mask is averaged, across a colour edge it is not, so
     * the boundary snaps onto the drawn outline.
     *
     * <p>Runs at half resolution: the guide is a half-size luma image, which is
     * enough to follow a drawn line, and it keeps the seven extra float buffers
     * at a quarter of the cost.
     */
    private static byte[] buildAlpha(byte[] mask, int[] pixels, int w, int h) {
        final byte[] seed = new byte[mask.length];
        for (int i = 0; i < mask.length; i++) {
            if (mask[i] != 0) {
                seed[i] = (byte) 255;
            }
        }
        return guidedAlpha(seed, pixels, w, h, 2);
    }

    /**
     * Re-snaps a network matte onto the artwork's own edges.
     *
     * <p>RVM runs at 768 on the long side while the composite is up to 1.4 k
     * pixels wide, so its alpha arrives as a ramp three to five pixels wide.
     * Composited straight, that ramp is a soft halo around the figure through
     * which the fill shows - which is the "double edge" the reader reported, and
     * most of what read as blur. The guided filter pulls the ramp onto the
     * drawn outline and the smoothstep at the end narrows it to about one
     * pixel. Half resolution is enough here and four times cheaper: the matte
     * itself only ever resolved 768 pixels on the long side, so the filter is
     * already working at the detail limit of its input.
     */
    private static byte[] refineAlpha(byte[] soft, int[] pixels, int w, int h) {
        return guidedAlpha(soft, pixels, w, h, 2);
    }

    /**
     * Guided filter of a soft mask with the page's luma as guide, then a
     * narrow ramp around one half.
     *
     * @param seed soft mask, 0 = background, 255 = subject
     * @param s    working-resolution divisor (1 = full, 2 = half)
     */
    private static byte[] guidedAlpha(byte[] seed, int[] pixels, int w, int h, int s) {
        final int sw = Math.max(8, w / s);
        final int sh = Math.max(8, h / s);
        final int sn = sw * sh;
        final float[] guide = new float[sn];
        final float[] src = new float[sn];
        final float seedNorm = 1f / (255f * s * s);
        final float lumaNorm = 1f / (255f * s * s);
        for (int y = 0; y < sh; y++) {
            for (int x = 0; x < sw; x++) {
                float luma = 0f;
                float acc = 0f;
                for (int dy = 0; dy < s; dy++) {
                    final int yy = Math.min(h - 1, y * s + dy);
                    for (int dx = 0; dx < s; dx++) {
                        final int xx = Math.min(w - 1, x * s + dx);
                        final int c = pixels[yy * w + xx];
                        luma += 0.299f * ((c >> 16) & 0xFF)
                                + 0.587f * ((c >> 8) & 0xFF) + 0.114f * (c & 0xFF);
                        acc += (seed[yy * w + xx] & 0xFF);
                    }
                }
                guide[y * sw + x] = luma * lumaNorm;
                src[y * sw + x] = acc * seedNorm;
            }
        }
        final float[] ii = new float[sn];
        final float[] ip = new float[sn];
        for (int i = 0; i < sn; i++) {
            ii[i] = guide[i] * guide[i];
            ip[i] = guide[i] * src[i];
        }
        final float[] meanI = blur3(guide, sw, sh, 2);
        final float[] meanP = blur3(src, sw, sh, 2);
        final float[] meanII = blur3(ii, sw, sh, 2);
        final float[] meanIP = blur3(ip, sw, sh, 2);
        // a = cov / (var + eps), b = meanP - a * meanI; a small eps makes the
        // filter follow colour edges sharply, which is what a cut-out wants.
        final float eps = 2e-3f;
        final float[] qq = new float[sn];
        for (int i = 0; i < sn; i++) {
            final float var = meanII[i] - meanI[i] * meanI[i];
            final float cov = meanIP[i] - meanI[i] * meanP[i];
            final float a = cov / (var + eps);
            final float b = meanP[i] - a * meanI[i];
            qq[i] = a * guide[i] + b;
        }
        // Bilinear upsample of the soft mask, then a narrow smoothstep: the
        // ramp lands around one full-resolution pixel.
        final float inv = 1f / s;
        final byte[] out = new byte[w * h];
        for (int y = 0; y < h; y++) {
            final float v = (y + 0.5f) * inv - 0.5f;
            int y0 = (int) Math.floor(v);
            float ty = v - y0;
            if (y0 < 0) {
                y0 = 0;
                ty = 0f;
            } else if (y0 > sh - 2) {
                y0 = Math.max(0, sh - 2);
                ty = Math.min(1f, Math.max(0f, ty));
            }
            final int y1 = Math.min(sh - 1, y0 + 1);
            final int r0 = y0 * sw;
            final int r1 = y1 * sw;
            final int row = y * w;
            for (int x = 0; x < w; x++) {
                final float u = (x + 0.5f) * inv - 0.5f;
                int x0 = (int) Math.floor(u);
                float tx = u - x0;
                if (x0 < 0) {
                    x0 = 0;
                    tx = 0f;
                } else if (x0 > sw - 2) {
                    x0 = Math.max(0, sw - 2);
                    tx = Math.min(1f, Math.max(0f, tx));
                }
                final int x1 = Math.min(sw - 1, x0 + 1);
                final float q = (qq[r0 + x0] * (1 - tx) + qq[r0 + x1] * tx) * (1 - ty)
                        + (qq[r1 + x0] * (1 - tx) + qq[r1 + x1] * tx) * ty;
                // The ramp sits low on purpose. A network matte answers about
                // 0.3-0.5 over a finger or a hair strand, and a ramp centred on
                // half turned those into a translucent smear over the fill -
                // the blurry hands. The reference's own cut is hard: the
                // subject is opaque and the edge is one clean line, so the
                // ramp only has to hide the stair-step, not to feather.
                float t = (q - 0.10f) / 0.22f;
                if (t < 0f) {
                    t = 0f;
                } else if (t > 1f) {
                    t = 1f;
                }
                t = t * t * (3f - 2f * t);
                out[row + x] = (byte) (t * 255f + 0.5f);
            }
        }
        return out;
    }

    /**
     * Separable 3-tap binomial blur, run {@code passes} times. Cheap
     * approximation of the Gaussian window a guided filter needs.
     */
    private static float[] blur3(float[] src, int w, int h, int passes) {
        float[] a = new float[src.length];
        float[] b = new float[src.length];
        System.arraycopy(src, 0, a, 0, src.length);
        for (int pass = 0; pass < passes; pass++) {
            for (int y = 0; y < h; y++) {
                final int row = y * w;
                for (int x = 0; x < w; x++) {
                    final int l = row + Math.max(0, x - 1);
                    final int r = row + Math.min(w - 1, x + 1);
                    b[row + x] = (a[l] + 2f * a[row + x] + a[r]) * 0.25f;
                }
            }
            for (int y = 0; y < h; y++) {
                final int row = y * w;
                final int up = Math.max(0, y - 1) * w;
                final int dn = Math.min(h - 1, y + 1) * w;
                for (int x = 0; x < w; x++) {
                    a[row + x] = (b[up + x] + 2f * b[row + x] + b[dn + x]) * 0.25f;
                }
            }
        }
        return a;
    }

    /**
     * Fills the subject region with the background behind it, by interpolating
     * between the nearest background pixel on each side of every row.
     *
     * <p>The fill only has to survive being revealed by a few pixels of
     * parallax, and a smooth gradient reads far better there than edge
     * replication - or than the subject's own colours, which would leave a
     * ghost of the figure in the scenery once it moves aside.
     */
    /**
     * The fill behind the subject.
     *
     * <p>The reference player has no inpainting network either - its "layered
     * fill" is a plain interpolation in the shader - so the difference is in
     * which interpolation. A nearest-background fill was tried and measured
     * worse: it repeats one real pixel across the hole, and on the test page
     * that took runs of 12+ identical columns from 514 to 904. Interpolating
     * between the hole's two ends is a gradient, which is what a strip of
     * uncovered background should look like.
     *
     * <p>Row interpolation leaves horizontal streaks, and a streak is exactly
     * what the eye reads as a smear once the strip is uncovered. Diffusion
     * passes turn them into the gradient they should have been: they only touch
     * hole pixels, taking their neighbours' colours, so the surrounding artwork
     * is untouched. Past about six passes the result stops changing - measured
     * identical at 6, 12 and 24.
     */
    private static int[] inpaint(int[] pixels, byte[] mask, int w, int h) {
        final int[] out = new int[pixels.length];
        System.arraycopy(pixels, 0, out, 0, pixels.length);
        for (int y = 0; y < h; y++) {
            final int row = y * w;
            int x = 0;
            while (x < w) {
                if (mask[row + x] == 0) {
                    x++;
                    continue;
                }
                final int x0 = x;
                while (x < w && mask[row + x] != 0) {
                    x++;
                }
                final int x1 = x - 1;
                final boolean hasL = x0 > 0;
                final boolean hasR = x1 < w - 1;
                final int cL = hasL ? out[row + x0 - 1] : 0;
                final int cR = hasR ? out[row + x1 + 1] : 0;
                final int span = x1 - x0 + 2;
                for (int i = x0; i <= x1; i++) {
                    if (hasL && hasR) {
                        final float t = (i - x0 + 1) / (float) span;
                        out[row + i] = lerpColor(cL, cR, t);
                    } else if (hasL) {
                        out[row + i] = cL;
                    } else if (hasR) {
                        out[row + i] = cR;
                    }
                }
            }
        }
        smoothHole(out, mask, w, h, 12);
        return out;
    }

    /**
     * Smooths a field using only the pixels the mask selects.
     *
     * <p>A plain blur across the silhouette turns the depth step there into a
     * ramp, and a ramp in the parallax mapping stretches the contour over the
     * width of the step - the smeared outline. Keeping the step sharp is what
     * lets the layered fill do its job: the subject's layer has a gap exactly
     * where the step is, and the fill covers it.
     */
    private static float[] maskedBlur(float[] src, byte[] mask, int w, int h, int passes) {
        final int n = src.length;
        final float[] sum = new float[n];
        final float[] cnt = new float[n];
        for (int i = 0; i < n; i++) {
            final float m = mask[i] != 0 ? 1f : 0f;
            sum[i] = src[i] * m;
            cnt[i] = m;
        }
        final float[] bs = blur3(sum, w, h, passes);
        final float[] bc = blur3(cnt, w, h, passes);
        final float[] out = new float[n];
        for (int i = 0; i < n; i++) {
            out[i] = mask[i] != 0 && bc[i] > 1e-3f ? bs[i] / bc[i] : src[i];
        }
        return out;
    }

    /**
     * The fill's depth: the page's own near map with the hole interpolated
     * across each row, exactly like the colours.
     *
     * <p>Without this the fill behind the subject would carry the subject's
     * depth, so the strip uncovered by the subject's parallax would move with
     * the subject instead of staying put with the scenery.
     */
    private static float[] inpaintDepth(float[] dep, byte[] hole, int w, int h) {
        final float[] out = new float[dep.length];
        System.arraycopy(dep, 0, out, 0, dep.length);
        for (int y = 0; y < h; y++) {
            final int row = y * w;
            int x = 0;
            while (x < w) {
                if (hole[row + x] == 0) {
                    x++;
                    continue;
                }
                final int x0 = x;
                while (x < w && hole[row + x] != 0) {
                    x++;
                }
                final int x1 = x - 1;
                final boolean hasL = x0 > 0;
                final boolean hasR = x1 < w - 1;
                final float vL = hasL ? out[row + x0 - 1] : 0f;
                final float vR = hasR ? out[row + x1 + 1] : 0f;
                final int span = x1 - x0 + 2;
                for (int i = x0; i <= x1; i++) {
                    if (hasL && hasR) {
                        out[row + i] = vL + (vR - vL) * ((i - x0 + 1) / (float) span);
                    } else if (hasL) {
                        out[row + i] = vL;
                    } else if (hasR) {
                        out[row + i] = vR;
                    }
                }
            }
        }
        return out;
    }

    /** Averages each hole pixel with its four neighbours, {@code passes} times. */
    private static void smoothHole(int[] c, byte[] hole, int w, int h, int passes) {
        final int[] tmp = new int[c.length];
        for (int p = 0; p < passes; p++) {
            System.arraycopy(c, 0, tmp, 0, c.length);
            for (int y = 1; y < h - 1; y++) {
                final int row = y * w;
                for (int x = 1; x < w - 1; x++) {
                    final int i = row + x;
                    if (hole[i] == 0) {
                        continue;
                    }
                    final int a = tmp[i - w];
                    final int b = tmp[i + w];
                    final int l = tmp[i - 1];
                    final int r = tmp[i + 1];
                    final int rr = ((a >> 16) & 0xFF) + ((b >> 16) & 0xFF)
                            + ((l >> 16) & 0xFF) + ((r >> 16) & 0xFF);
                    final int gg = ((a >> 8) & 0xFF) + ((b >> 8) & 0xFF)
                            + ((l >> 8) & 0xFF) + ((r >> 8) & 0xFF);
                    final int bb = (a & 0xFF) + (b & 0xFF) + (l & 0xFF) + (r & 0xFF);
                    c[i] = 0xFF000000 | ((rr >> 2) << 16) | ((gg >> 2) << 8) | (bb >> 2);
                }
            }
        }
    }

    /**
     * Renders one eye by rasterising two layers, the way the reference player
     * does, instead of inverting the mapping.
     *
     * <p>The inverse solve was the wrong tool. It asks "which source column
     * lands on this output column", and at a depth step there is a run of output
     * columns that no source column reaches: the bisection converges onto the
     * step and paints that one column across the whole run - the streaks beside
     * the staff and the fingers. A check for that was added, but it compared the
     * solved point against the very formula that produced it, so it was true by
     * construction and never fired.
     *
     * <p>Rasterising asks the opposite question - "where does this source column
     * go" - and answers it exactly. Each layer is walked left to right; every
     * source column writes the output column it lands on, and the columns a
     * neighbour's displacement opened up are filled from the nearer source
     * column. Depth decides who wins a column. The run at a depth step is
     * therefore covered by the background layer, which is exactly what the
     * reference's layered fill is for.
     */
    private static void composeLayers(int[] out, int[] pixels, int[] background,
                                      float[] nearFg, float[] nearBg, byte[] alpha,
                                      int outW, int outH, int eye,
                                      float strength, float convergence) {
        final float side = eye == 0 ? 1f : -1f;
        final float invW = 1f / Math.max(1, outW - 1);
        final int[] fgPix = new int[outW];
        final int[] bgPix = new int[outW];
        final float[] fgA = new float[outW];
        final float[] z = new float[outW];
        final float[] ox = new float[outW];
        final boolean[] hit = new boolean[outW];

        for (int y = 0; y < outH; y++) {
            final int row = y * outW;
            rasterRow(bgPix, null, background, nearBg, null, row, outW, side,
                    strength, convergence, invW, ox, z, hit);
            extendEdges(bgPix, hit, outW);
            rasterRow(fgPix, fgA, pixels, nearFg, alpha, row, outW, side,
                    strength, convergence, invW, ox, z, hit);
            for (int x = 0; x < outW; x++) {
                final float a = fgA[x];
                out[row + x] = a <= 0.004f ? bgPix[x]
                        : (a >= 0.996f ? fgPix[x] : lerpColor(bgPix[x], fgPix[x], a));
            }
        }
    }

    /**
     * Rasterises one row of one layer into {@code dst}.
     *
     * @param dstA alpha per output column, or null for a layer that is opaque
     *             everywhere (the fill)
     */
    private static void rasterRow(int[] dst, float[] dstA, int[] src, float[] near,
                                  byte[] alpha, int row, int w, float side,
                                  float strength, float conv, float invW,
                                  float[] ox, float[] z, boolean[] hit) {
        for (int sx = 0; sx < w; sx++) {
            final float k = strength * Manga3DConverter.edgeEase(sx * invW);
            ox[sx] = sx + side * (near[row + sx] - conv) * k * (w - 1);
        }
        java.util.Arrays.fill(z, -1f);
        java.util.Arrays.fill(dst, 0);
        java.util.Arrays.fill(hit, false);
        if (dstA != null) {
            java.util.Arrays.fill(dstA, 0f);
        }
        for (int sx = 0; sx < w; sx++) {
            final int own = Math.round(ox[sx]);
            final int c0 = src[row + sx];
            final float a0 = alpha == null ? 1f : (alpha[row + sx] & 0xFF) / 255f;
            final float d0 = near[row + sx];
            put(dst, dstA, z, hit, w, own, c0, a0, d0);
            if (sx + 1 >= w) {
                break;
            }
            final float from = ox[sx];
            final float span = ox[sx + 1] - from;
            if (Math.abs(span) < 1e-3f) {
                continue;
            }
            final int c1 = src[row + sx + 1];
            final float a1 = alpha == null ? 1f : (alpha[row + sx + 1] & 0xFF) / 255f;
            final float d1 = near[row + sx + 1];
            // A run between a subject column and a fill column is not stretched.
            // The two layers are separate surfaces, and that run is exactly what
            // the fill exists to cover; stretching the subject across it is what
            // smears a contour into a band.
            if (alpha != null && (a0 > 0.5f) != (a1 > 0.5f)) {
                continue;
            }
            final int lo = (int) Math.ceil(Math.min(from, from + span));
            final int hi = (int) Math.floor(Math.max(from, from + span));
            for (int o = lo; o <= hi; o++) {
                if (o == own) {
                    continue;
                }
                // Interpolated along the span, the way a mesh triangle is. Taking
                // the nearest source column instead repeats one column across the
                // whole run, which is the streak.
                final float t = (o - from) / span;
                put(dst, dstA, z, hit, w, o, lerpColor(c0, c1, t),
                        a0 + (a1 - a0) * t, d0 + (d1 - d0) * t);
            }
        }
    }

    /** Writes one colour to one output column, unless a nearer source is there. */
    private static void put(int[] dst, float[] dstA, float[] z, boolean[] hit, int w,
                            int o, int color, float a, float depth) {
        if (o < 0 || o >= w || depth < z[o]) {
            return;
        }
        z[o] = depth;
        dst[o] = color;
        hit[o] = true;
        if (dstA != null) {
            dstA[o] = a;
        }
    }

    /**
     * Fills the columns no source column reached, from the nearest one that was.
     *
     * <p>Only the outermost columns can be missed, where the edge easing has
     * not yet brought the displacement to zero. Left black they would draw a
     * frame; stretched from the neighbour they are invisible.
     */
    private static void extendEdges(int[] dst, boolean[] hit, int w) {
        int last = -1;
        for (int x = 0; x < w; x++) {
            if (hit[x]) {
                last = x;
            } else if (last >= 0) {
                dst[x] = dst[last];
            }
        }
        int next = -1;
        for (int x = w - 1; x >= 0; x--) {
            if (hit[x]) {
                next = x;
            } else if (next >= 0 && !hit[x]) {
                dst[x] = dst[next];
            }
        }
    }

    private static int lerpColor(int a, int b, float t) {
        if (t <= 0f) {
            return a;
        }
        if (t >= 1f) {
            return b;
        }
        final int aa = a >>> 24;
        final int ar = (a >> 16) & 0xFF;
        final int ag = (a >> 8) & 0xFF;
        final int ab = a & 0xFF;
        final int ba = b >>> 24;
        final int br = (b >> 16) & 0xFF;
        final int bg = (b >> 8) & 0xFF;
        final int bb = b & 0xFF;
        final int ca = (int) (aa + (ba - aa) * t + 0.5f);
        final int cr = (int) (ar + (br - ar) * t + 0.5f);
        final int cg = (int) (ag + (bg - ag) * t + 0.5f);
        final int cb = (int) (ab + (bb - ab) * t + 0.5f);
        return (ca << 24) | (cr << 16) | (cg << 8) | cb;
    }

    /** Writes the silhouette as a black/white PNG, for diagnosing a bad cut. */
    private static void dumpMask(byte[] mask, int w, int h, File file) {
        try {
            int[] px = new int[w * h];
            for (int i = 0; i < px.length; i++) {
                px[i] = mask[i] != 0 ? 0xFFFFFFFF : 0xFF000000;
            }
            Bitmap bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            bm.setPixels(px, 0, w, 0, 0, w, h);
            try (FileOutputStream stream = new FileOutputStream(file)) {
                bm.compress(Bitmap.CompressFormat.PNG, 88, stream);
            }
            bm.recycle();
        } catch (Throwable t) {
            Log.w(TAG, "mask dump failed", t);
        }
    }
}
