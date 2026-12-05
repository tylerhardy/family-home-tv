package com.gathin.tvhome;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;

import org.junit.Test;

public class FamilySnapTest {
    @Test
    public void protectedVideoReadsAsBlack() {
        int[] px = new int[1000];
        Arrays.fill(px, 0xFF000000);
        for (int i = 0; i < 20; i++) px[i] = 0xFFFFFFFF;   // a subtitle or a clock over the black
        assertTrue(FamilySnap.mostlyBlack(px));
    }

    @Test
    public void aDarkSceneIsNotProtected() {
        int[] px = new int[1000];
        Arrays.fill(px, 0xFF000000);
        for (int i = 0; i < 100; i++) px[i] = 0xFF303848;   // a night scene still has some light in it
        assertFalse(FamilySnap.mostlyBlack(px));
    }

    @Test
    public void homeIsNotBlack() {
        int[] px = new int[1000];
        Arrays.fill(px, 0xFF2C6BE0);
        assertFalse(FamilySnap.mostlyBlack(px));
    }
}
