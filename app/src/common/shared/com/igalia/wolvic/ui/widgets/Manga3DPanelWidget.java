/* -*- Mode: Java; c-basic-offset: 4; tab-width: 4; indent-tabs-mode: nil; -*-
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package com.igalia.wolvic.ui.widgets;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.igalia.wolvic.R;
import com.igalia.wolvic.manga.MangaSettings;

/**
 * The 2D-to-3D control panel.
 *
 * <p>It has to be its own widget. While stereo is on, the reader surface is
 * cropped in half per eye (left half to the left eye, right half to the right),
 * so a panel drawn inside that surface would be torn down the middle - the left
 * eye sees its right half stretched across the page, the right eye its left
 * half - and every button would be drawn somewhere else than where it is hit.
 * On a separate quad the buttons stay where they are painted and remain
 * clickable while the page is being viewed in 3D.
 *
 * <p>It is a top-level widget standing ~0.8 m in front of the page, NOT a child
 * of the reader. As a child it inherited the reader's quad for hit testing: the
 * pointer ray kept landing on the page behind it, so every tap turned a page
 * instead of pressing a button, and the panel could not be made big enough to
 * aim at. Standing on its own it is unambiguously the first thing the ray hits.
 */
public class Manga3DPanelWidget extends UIWidget {

    private static final String TAG = "Manga3D";

    /** How far in front of the page plane the panel floats, in placement units
     *  (1/360 m). 1.44 m in front of a page that sits ~3.9 m away puts the
     *  panel at about the distance of the control bar, which is where sizes and
     *  text sizes have to be compared to be comfortable. */
    private static final float FORWARD_UNITS = 520f;

    /** Panel width as a fraction of the reader's width. The page is a couple of
     *  metres across; anything below ~0.8 of it reads as a small dialog floating
     *  in the middle of the artwork and is uncomfortable to aim at. */
    private static final float WIDTH_RATIO = 0.90f;
    private static final float MIN_WIDTH = 1.90f;
    private static final float MAX_WIDTH = 2.30f;

    /**
     * Texture width in pixels.
     *
     * <p>Wolvic's default {@code textureScale} is displayDpi/100, which on this
     * device (560 dpi) is 5.6: a 700 dp panel then asks for a 13720 x 17640
     * swapchain. That allocation fails, the compositor keeps an untextured
     * layer and the panel shows as a black rectangle ("Widget not found" in the
     * log afterwards).
     *
     * <p>1900 px across a 2.15 m panel is about twice the pixels the panel
     * actually covers in the eye, so the text stays sharp without asking for a
     * buffer the compositor cannot allocate.
     */
    private static final float TEXTURE_TARGET_PX = 1900f;

    /**
     * {@code WidgetPlacement.width} is in dp, not in pixels: the view is laid
     * out at {@code width * density} and the layout XML is inflated with the
     * same density. Handing it a value that has already been multiplied by the
     * density makes the panel's content 3.5x smaller than the panel itself -
     * which is what "there is something there but it is far too small" looked
     * like on this device.
     */
    private static final int PANEL_DP_WIDTH = 900;
    private static final int PANEL_DP_HEIGHT = 600;

    private MangaSettings mSettings;
    private MangaReaderWidget mReader;
    private boolean mAdded;

    private TextView mStatus;
    private TextView mStrength;
    private Button mToggle;
    private Button mStatic;
    private Button mSpatial;
    private Button mMinus;
    private Button mPlus;

    public Manga3DPanelWidget(Context aContext) {
        super(aContext);
        mSettings = MangaSettings.get(aContext);
        buildView();
    }

    private void buildView() {
        setBackgroundColor(0x00000000);
        LayoutInflater.from(getContext()).inflate(R.layout.manga_3d_panel, this, true);

        mStatus = findViewById(R.id.threeDStatus);
        mStrength = findViewById(R.id.threeDStrength);
        mToggle = findViewById(R.id.threeDToggle);
        mStatic = findViewById(R.id.threeDModeStatic);
        mSpatial = findViewById(R.id.threeDModeSpatial);
        mMinus = findViewById(R.id.threeDMinus);
        mPlus = findViewById(R.id.threeDPlus);
        View close = findViewById(R.id.threeDClose);

        // Swallow taps on the card so a stray press never reaches the page.
        View card = findViewById(R.id.threeDCard);
        if (card != null) {
            card.setOnClickListener(v -> { });
        }
        mToggle.setOnClickListener(v -> {
            mSettings.put(MangaSettings.READER_3D_ENABLED,
                    !mSettings.bool(MangaSettings.READER_3D_ENABLED));
            applyChange();
        });
        mStatic.setOnClickListener(v -> setMode(MangaSettings.MODE_STATIC));
        mSpatial.setOnClickListener(v -> setMode(MangaSettings.MODE_SPATIAL));
        // Ten-percent steps: five was too fine to see across the parallax range.
        mMinus.setOnClickListener(v -> stepStrength(-10));
        mPlus.setOnClickListener(v -> stepStrength(10));
        close.setOnClickListener(v -> close());
    }

    private void setMode(int aMode) {
        if (mSettings.integer(MangaSettings.READER_3D_MODE) != aMode) {
            mSettings.put(MangaSettings.READER_3D_MODE, aMode);
            applyChange();
        }
    }

    private void stepStrength(int aDelta) {
        int next = mSettings.integer(MangaSettings.READER_3D_STRENGTH) + aDelta;
        next = Math.max(10, Math.min(100, next));
        mSettings.put(MangaSettings.READER_3D_STRENGTH, next);
        applyChange();
    }

    private void applyChange() {
        refresh();
        if (mReader != null) {
            mReader.on3dPrefsChanged();
        }
    }

    /** Mirrors the three preferences into the labels and the button states. */
    private void refresh() {
        final boolean on = mSettings.bool(MangaSettings.READER_3D_ENABLED);
        final int mode = mSettings.integer(MangaSettings.READER_3D_MODE);
        final int pct = mSettings.integer(MangaSettings.READER_3D_STRENGTH);
        mToggle.setText(on ? "关闭 3D" : "开启 3D");
        mStrength.setText(pct + "%");
        // The active mode greys out so the pair reads as a choice.
        mStatic.setEnabled(!on || mode != MangaSettings.MODE_STATIC);
        mSpatial.setEnabled(!on || mode != MangaSettings.MODE_SPATIAL);
        mStatus.setText(on
                ? "已开启 · " + (mode == MangaSettings.MODE_SPATIAL ? "空间立体" : "3D 静态")
                        + " · " + pct + "%"
                : "已关闭");
    }

    /** Tray button entry point: first press opens, second press closes. */
    public void toggle(@NonNull MangaReaderWidget aReader) {
        if (mReader == aReader && getPlacement().visible) {
            close();
        } else {
            open(aReader);
        }
    }

    public void open(@NonNull MangaReaderWidget aReader) {
        mReader = aReader;
        refresh();
        attachTo(aReader);
    }

    public void close() {
        WidgetPlacement p = getPlacement();
        if (!p.visible) {
            return;
        }
        p.visible = false;
        if (mAdded && mWidgetManager != null) {
            mWidgetManager.updateWidget(this);
        }
    }

    /** Drops the panel without forgetting the reader, used when the reader
     *  itself is going away. */
    public void detach() {
        close();
        mReader = null;
    }

    public boolean isOpen() {
        return getPlacement().visible;
    }

    /** Re-applies the offset after the reader surface grew or shrank. */
    public void reposition() {
        if (mReader != null && getPlacement().visible) {
            attachTo(mReader);
        }
    }

    @Nullable
    public MangaReaderWidget getReader() {
        return mReader;
    }

    /** Places the panel in world space, in front of the reader. */
    private void attachTo(MangaReaderWidget aReader) {
        WidgetPlacement t = aReader.getPlacement();
        WidgetPlacement p = getPlacement();
        final float readerWorldWidth = t.worldWidth;
        final float readerAspect = (float) t.height / (float) Math.max(1, t.width);
        final float readerWorldHeight = readerWorldWidth * readerAspect;

        // Big enough to hit with a controller ray from a normal viewing
        // distance, but never wider than the page it floats in front of.
        float panelWorldWidth = Math.max(MIN_WIDTH,
                Math.min(MAX_WIDTH, readerWorldWidth * WIDTH_RATIO));
        float panelAspect = (float) p.height / (float) Math.max(1, p.width);
        float panelWorldHeight = panelWorldWidth * panelAspect;
        p.worldWidth = panelWorldWidth;
        // Derive the texture from the physical size instead of the display DPI:
        // see TEXTURE_TARGET_PX for what the default does to this panel.
        final float viewPx = p.width * Math.max(0.5f, p.density);
        p.textureScale = Math.max(0.1f, Math.min(1.5f, TEXTURE_TARGET_PX / viewPx));

        // Absolute placement: the reader is a top-level widget too, so its
        // translation is already a world position.
        p.parentHandle = -1;
        p.parentAnchorX = 0.5f;
        p.parentAnchorY = 0.5f;
        p.translationX = t.translationX;
        // Bottom-aligned inside the page with a small margin, so the top of the
        // artwork stays visible while the controls are being used.
        float overhang = (readerWorldHeight - panelWorldHeight) * 0.5f - 0.10f;
        p.translationY = t.translationY - Math.max(0f, overhang) * 360f;
        p.translationZ = t.translationZ + FORWARD_UNITS;
        p.visible = true;

        if (!mAdded) {
            mAdded = true;
            mWidgetManager.addWidget(this);
        } else {
            mWidgetManager.updateWidget(this);
        }
    }

    @Override
    protected void initializeWidgetPlacement(WidgetPlacement aPlacement) {
        aPlacement.width = PANEL_DP_WIDTH;
        aPlacement.height = PANEL_DP_HEIGHT;
        aPlacement.worldWidth = 2.15f;
        aPlacement.anchorX = 0.5f;
        aPlacement.anchorY = 0.5f;
        aPlacement.parentAnchorX = 0.5f;
        aPlacement.parentAnchorY = 0.5f;
        aPlacement.parentHandle = -1;
        aPlacement.translationX = 0f;
        aPlacement.translationY = 0f;
        aPlacement.translationZ = 0f;
        aPlacement.cylinder = false;
        aPlacement.visible = false;
        // Text on a plain quad is filtered from a rebuilt mip chain; a
        // composition layer with a footprint-matched texture stays sharp (see
        // MangaPanelScale for the reasoning). The size is capped here as well
        // because attachTo() has not run yet.
        aPlacement.layer = true;
        aPlacement.mipmap = false;
        final float viewPx = aPlacement.width * Math.max(0.5f, aPlacement.density);
        aPlacement.textureScale =
                Math.max(0.1f, Math.min(1.5f, TEXTURE_TARGET_PX / viewPx));
    }

}
