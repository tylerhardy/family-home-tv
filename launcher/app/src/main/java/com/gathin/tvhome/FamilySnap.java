package com.gathin.tvhome;

/** family: plain helpers for the companion's snapshot, kept free of Android so they can be unit tested. */
final class FamilySnap {
    /** Width the snapshot is scaled to: enough to read a title on a phone, about 100 KB as a JPEG. */
    static final int WIDTH = 960;

    private FamilySnap() {}

    /**
     * True when nearly every sampled pixel is black: protected video (Netflix, live TV, HDMI) comes out of a
     * screenshot as black, and the page then says so instead of showing a black box without a word.
     */
    static boolean mostlyBlack(int[] argb) {
        if (argb.length == 0) return true;
        int dark = 0;
        for (int p : argb) {
            int r = (p >> 16) & 0xff, g = (p >> 8) & 0xff, b = p & 0xff;
            if (Math.max(r, Math.max(g, b)) < 20) dark++;
        }
        return dark >= argb.length * 0.97;
    }
}
