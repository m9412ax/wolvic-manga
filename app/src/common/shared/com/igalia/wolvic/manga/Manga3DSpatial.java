/* -*- Mode: Java; c-basic-offset: 4; tab-width: 20; indent-tabs-mode: nil; -*-
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package com.igalia.wolvic.manga;

import android.graphics.Bitmap;
import android.util.Log;

/**
 * "Spatial stereo": the page as a surface with real depth, seen through the
 * panel as a window.
 *
 * <p>This is the mode the reference player implements with a displaced mesh and
 * a per-frame render from the actual eye positions. A mesh needs the GPU; what
 * matters for the picture is the projection, and that can be done per pixel:
 * for every pixel of the panel, find the point of the displaced surface whose
 * ray from the eye passes through it, and take that point's colour.
 *
 * <p>The geometry is the reference's, in panel widths:
 *
 * <pre>
 *   z      = (near - convergence) * Z_RANGE * gain
 *   S.xy   = image.xy * (1 - z / REF_Z)          // reprojected from the calibration eye
 *   out.xy = E.xy + (S.xy - E.xy) * E.z / (E.z - z)
 * </pre>
 *
 * <p>{@code S.xy} is scaled towards the calibration eye so that from that eye
 * the page looks exactly like the flat artwork; {@code out} is where the point
 * lands on the panel for the eye that is actually looking. Both eyes get their
 * own {@code E}, and {@code E} is read from the head pose, so the parallax
 * changes as the reader moves - which is the whole difference from the static
 * mode, where the two pictures are fixed and only the eye separation matters.
 */
public final class Manga3DSpatial {

    private static final String TAG = "Manga3D";

    /** Average interpupillary distance, metres. */
    private static final float IPD = 0.063f;

    /**
     * Depth per unit of near value, as a fraction of the calibration distance.
     *
     * <p>Relative on purpose. The reader's panel is about two metres wide and
     * the reader sits a little over half a panel width from it, so a depth
     * range expressed in panel widths put the nearest part of the page almost
     * half way to the eye - which is not a picture any more. The reference
     * expresses the same thing as display_scale.z over reference_eye.z.
     */
    private static final float Z_RANGE = 0.30f;

    /** The surface may not come closer than this fraction of the eye distance. */
    private static final float MAX_NEAR = 0.40f;
    private static final float MAX_FAR = 0.45f;

    /** Fixed-point steps, as in the reference's photo path. */
    private static final int ITERATIONS = 4;

    /** Parallax fraction the static mode uses at 50 %; spatial is scaled to match. */
    private static final float REFERENCE_PARALLAX = 0.0175f;

    private Manga3DSpatial() {
    }

    /**
     * @param pose 13 floats: head position, right, up, forward in the widget's
     *             own frame (metres), then the widget's world width
     * @return the two eye images, or null when the pose is unusable
     */
    public static Bitmap[] buildEyes(Bitmap source, Manga3DDepth.Depth depth,
                                     int outW, int outH, float[] pose,
                                     float strength, float convergence,
                                     float refZ) {
        if (source == null || source.isRecycled() || depth == null || pose == null
                || pose.length < 13 || outW < 16 || outH < 16) {
            return null;
        }
        final float panelW = pose[12];
        if (panelW < 0.05f) {
            Log.i(TAG, "spatial: no panel width");
            return null;
        }
        final long start = System.currentTimeMillis();
        Bitmap scaled = source;
        if (source.getWidth() != outW || source.getHeight() != outH) {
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
        final float[] near = Manga3DConverter.resampleDepth(depth, outW, outH);
        if (near == null) {
            return null;
        }
        // A mesh stretches across a depth step; a per-pixel solve instead
        // converges onto the step and repeats one column across the gap. Smooth
        // the field so the mapping stays continuous and the step becomes the
        // same stretch a mesh would give.
        smooth(near, outW, outH, 2);

        // Eyes in panel widths, in the panel's frame (x right, y up, z out).
        //
        // The eye distance is the magnitude of the head's z. An earlier version
        // flipped its sign on the head's forward axis, to guess which way the
        // panel faced; the logs show that axis crossing zero as the reader
        // turns, which flipped the projection and tore the picture. The reader
        // is always in front of the panel, so the distance needs no sign.
        final float inv = 1f / panelW;
        final float hx = pose[0] * inv;
        final float hy = pose[1] * inv;
        final float hz = Math.abs(pose[2]) * inv;
        float rx = pose[3];
        float ry = pose[4];
        float rz = pose[5];
        final float rl = (float) Math.sqrt(rx * rx + ry * ry + rz * rz);
        if (rl > 1e-5f) {
            rx /= rl;
            ry /= rl;
            rz /= rl;
        } else {
            rx = 1f;
            ry = 0f;
            rz = 0f;
        }
        final float half = IPD * 0.5f * inv;
        final float gain = Math.max(0f, strength) / REFERENCE_PARALLAX;

        Bitmap left = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        Bitmap right = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        final int[] out = new int[outW * outH];
        compose(out, pixels, near, outW, outH, hx - rx * half, hy - ry * half,
                hz - rz * half, gain, convergence, refZ);
        left.setPixels(out, 0, outW, 0, 0, outW, outH);
        compose(out, pixels, near, outW, outH, hx + rx * half, hy + ry * half,
                hz + rz * half, gain, convergence, refZ);
        right.setPixels(out, 0, outW, 0, 0, outW, outH);

        Log.i(TAG, "spatial " + outW + "x" + outH + " eyeZ=" + hz
                + " refZ=" + refZ + " gain=" + gain
                + " in " + (System.currentTimeMillis() - start) + " ms");
        return new Bitmap[]{left, right};
    }

    /**
     * Rasterises the displaced surface for one eye.
     *
     * <p>The reference draws this as a mesh: every vertex is moved to where the
     * current eye sees it, and the triangles between vertices are filled. A
     * mesh stretches across a depth step, which is the correct geometry - the
     * page behaves like a sheet. Asking the inverse question per pixel instead
     * ("which surface point is behind this panel pixel") has no answer at a
     * depth step, so the fixed-point iteration converges onto the step and one
     * column gets repeated across the whole run: the same streaks the static
     * mode had.
     *
     * <p>So this walks the surface forward. Each source row computes where its
     * columns land, and those columns are rasterised left to right with a depth
     * test, filling the runs a neighbour opened up. The vertical displacement
     * is taken once per row: over one row of a page it changes by far less than
     * a pixel, and taking it per pixel would only cost a full 2D rasteriser.
     */
    private static void compose(int[] dst, int[] pixels, float[] near, int w, int h,
                                float ex, float ey, float ez, float gain, float conv,
                                float refZ) {
        final float invW = 1f / Math.max(1, w - 1);
        final float invH = 1f / Math.max(1, h - 1);
        final float zScale = Z_RANGE * refZ * gain;
        // An eye behind the surface would invert the projection; keep it in front.
        final float eyeZ = Math.max(0.15f, ez);
        final float[] ox = new float[w];
        final float[] zz = new float[w];
        final float[] zbuf = new float[w * h];
        final boolean[] hit = new boolean[w * h];
        final boolean[] rowHit = new boolean[h];
        java.util.Arrays.fill(dst, 0);
        java.util.Arrays.fill(zbuf, -1e9f);

        for (int sy = 0; sy < h; sy++) {
            final float qy = 0.5f - sy * invH;
            final int srcRow = sy * w;
            // One vertical target per source row, from its middle column.
            final float zc = clampZ((near[srcRow + (w >> 1)] - conv) * zScale, eyeZ);
            final float k1c = Math.max(0.2f, 1f - zc / refZ);
            final float fc = eyeZ / (eyeZ - zc);
            final int oy = Math.round((0.5f - (ey + (qy * k1c - ey) * fc)) * (h - 1));
            if (oy < 0 || oy >= h) {
                continue;
            }
            for (int sx = 0; sx < w; sx++) {
                final float z = clampZ((near[srcRow + sx] - conv) * zScale, eyeZ);
                final float k1 = Math.max(0.2f, 1f - z / refZ);
                final float f = eyeZ / (eyeZ - z);
                final float qx = sx * invW - 0.5f;
                ox[sx] = (ex + (qx * k1 - ex) * f + 0.5f) * (w - 1);
                zz[sx] = z;
            }
            final int row = oy * w;
            rowHit[oy] = true;
            for (int sx = 0; sx < w; sx++) {
                final int own = Math.round(ox[sx]);
                final int c0 = pixels[srcRow + sx];
                final float d0 = zz[sx];
                splat(dst, hit, zbuf, row, own, c0, d0, w);
                if (sx + 1 >= w) {
                    break;
                }
                final float from = ox[sx];
                final float span = ox[sx + 1] - from;
                if (Math.abs(span) < 1e-3f) {
                    continue;
                }
                final int c1 = pixels[srcRow + sx + 1];
                final float d1 = zz[sx + 1];
                final int lo = (int) Math.ceil(Math.min(from, from + span));
                final int hi = (int) Math.floor(Math.max(from, from + span));
                for (int o = lo; o <= hi; o++) {
                    if (o == own) {
                        continue;
                    }
                    // Interpolated along the span, the way a mesh triangle is.
                    // This surface is one sheet, so a depth step stretches it -
                    // that is the correct geometry, and it has to be a gradient,
                    // not the nearest column repeated across the run.
                    final float t = (o - from) / span;
                    splat(dst, hit, zbuf, row, o, lerp(c0, c1, t),
                            d0 + (d1 - d0) * t, w);
                }
            }
        }
        // Rows no source row landed on. A source row maps to exactly one target
        // row, so wherever the surface stretches vertically a target row is
        // simply left empty - and empty was black, which is the thin dark line
        // across the page. Fill it from the nearest row that was reached.
        int lastRow = -1;
        for (int y = 0; y < h; y++) {
            if (rowHit[y]) {
                lastRow = y;
            } else if (lastRow >= 0) {
                System.arraycopy(dst, lastRow * w, dst, y * w, w);
                java.util.Arrays.fill(hit, y * w, y * w + w, true);
                rowHit[y] = true;
            }
        }
        int nextRow = -1;
        for (int y = h - 1; y >= 0; y--) {
            if (rowHit[y]) {
                nextRow = y;
            } else if (nextRow >= 0 && !rowHit[y]) {
                System.arraycopy(dst, nextRow * w, dst, y * w, w);
                java.util.Arrays.fill(hit, y * w, y * w + w, true);
            }
        }
        // Panel pixels the surface never reached, at the borders where the
        // reprojection pulled the page inwards. Reuse the nearest covered column
        // of the same row rather than leaving a black frame.
        for (int y = 0; y < h; y++) {
            final int row = y * w;
            int last = -1;
            for (int x = 0; x < w; x++) {
                if (hit[row + x]) {
                    last = x;
                } else if (last >= 0) {
                    dst[row + x] = dst[row + last];
                }
            }
            int next = -1;
            for (int x = w - 1; x >= 0; x--) {
                if (hit[row + x]) {
                    next = x;
                } else if (next >= 0 && dst[row + x] == 0) {
                    dst[row + x] = dst[row + next];
                }
            }
        }
    }

    private static float clampZ(float z, float eyeZ) {
        if (z > MAX_NEAR * eyeZ) {
            return MAX_NEAR * eyeZ;
        }
        return z < -MAX_FAR * eyeZ ? -MAX_FAR * eyeZ : z;
    }

    /** Writes one surface point to one panel pixel, unless a nearer one is there. */
    private static void splat(int[] dst, boolean[] hit, float[] zbuf, int row,
                              int o, int color, float z, int w) {
        if (o < 0 || o >= w || z < zbuf[row + o]) {
            return;
        }
        zbuf[row + o] = z;
        dst[row + o] = color;
        hit[row + o] = true;
    }

    /** Separable 3-tap binomial blur, in place. */
    private static void smooth(float[] a, int w, int h, int passes) {
        final float[] b = new float[a.length];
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
                final int down = Math.min(h - 1, y + 1) * w;
                for (int x = 0; x < w; x++) {
                    a[row + x] = (b[up + x] + 2f * b[row + x] + b[down + x]) * 0.25f;
                }
            }
        }
    }

    private static float nearAt(float[] near, int w, int h, float u, float v) {
        float fx = u * (w - 1);
        float fy = v * (h - 1);
        if (fx < 0f) {
            fx = 0f;
        } else if (fx > w - 1) {
            fx = w - 1;
        }
        if (fy < 0f) {
            fy = 0f;
        } else if (fy > h - 1) {
            fy = h - 1;
        }
        int x0 = (int) fx;
        int y0 = (int) fy;
        if (x0 > w - 2) {
            x0 = Math.max(0, w - 2);
        }
        if (y0 > h - 2) {
            y0 = Math.max(0, h - 2);
        }
        final float tx = fx - x0;
        final float ty = fy - y0;
        final int r0 = y0 * w;
        final int r1 = Math.min(h - 1, y0 + 1) * w;
        final float a = near[r0 + x0] * (1 - tx) + near[r0 + x0 + 1] * tx;
        final float b = near[r1 + x0] * (1 - tx) + near[r1 + x0 + 1] * tx;
        return a * (1 - ty) + b * ty;
    }

    private static int sample2D(int[] px, int w, int h, float u, float v) {
        float fx = u * (w - 1);
        float fy = v * (h - 1);
        if (fx < 0f) {
            fx = 0f;
        } else if (fx > w - 1) {
            fx = w - 1;
        }
        if (fy < 0f) {
            fy = 0f;
        } else if (fy > h - 1) {
            fy = h - 1;
        }
        int x0 = (int) fx;
        int y0 = (int) fy;
        if (x0 > w - 2) {
            x0 = Math.max(0, w - 2);
        }
        if (y0 > h - 2) {
            y0 = Math.max(0, h - 2);
        }
        final float tx = fx - x0;
        final float ty = fy - y0;
        final int r0 = y0 * w;
        final int r1 = Math.min(h - 1, y0 + 1) * w;
        final int c00 = px[r0 + x0];
        final int c10 = px[r0 + x0 + 1];
        final int c01 = px[r1 + x0];
        final int c11 = px[r1 + x0 + 1];
        final int top = lerp(c00, c10, tx);
        final int bottom = lerp(c01, c11, tx);
        return lerp(top, bottom, ty);
    }

    private static int lerp(int a, int b, float t) {
        if (t <= 0.004f) {
            return a;
        }
        if (t >= 0.996f) {
            return b;
        }
        final int ar = (a >> 16) & 0xFF, ag = (a >> 8) & 0xFF, ab = a & 0xFF;
        final int br = (b >> 16) & 0xFF, bg = (b >> 8) & 0xFF, bb = b & 0xFF;
        final int r = (int) (ar + (br - ar) * t + 0.5f);
        final int g = (int) (ag + (bg - ag) * t + 0.5f);
        final int bl = (int) (ab + (bb - ab) * t + 0.5f);
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }
}
