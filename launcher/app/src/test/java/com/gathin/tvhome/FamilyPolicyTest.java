package com.gathin.tvhome;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.time.DayOfWeek;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Arrays;

/** family: the free window and the lock rule. */
public class FamilyPolicyTest {
    private static final ZoneId ZONE = ZoneId.of("America/Boise");
    private static final String NETFLIX = "com.netflix.ninja", YOUTUBE = "com.google.android.youtube.tv",
            HOME = "com.gathin.tvhome";

    private static FamilyPolicy policy(String start, String end) {
        return new FamilyPolicy(Collections.singleton(HOME), Collections.singleton(NETFLIX),
                new FamilyPolicy.Window(LocalTime.parse(start), LocalTime.parse(end), ZONE,
                        EnumSet.allOf(DayOfWeek.class)));
    }

    private static ZonedDateTime at(String iso) {
        return ZonedDateTime.parse(iso + "-07:00[America/Boise]");
    }

    @Test
    public void freeAppOpensInsideTheWindowOnly() {
        FamilyPolicy p = policy("06:00", "08:00");
        assertTrue(p.needsPin(NETFLIX, at("2026-12-02T05:59:59")));
        assertFalse(p.needsPin(NETFLIX, at("2026-12-02T06:00:00")));
        assertFalse(p.needsPin(NETFLIX, at("2026-12-02T07:59:59")));
        assertTrue(p.needsPin(NETFLIX, at("2026-12-02T08:00:00")));
    }

    @Test
    public void otherAppsStayLockedInTheWindow() {
        assertTrue(policy("06:00", "08:00").needsPin(YOUTUBE, at("2026-12-02T07:00:00")));
    }

    @Test
    public void alwaysOpenNeverAsks() {
        assertFalse(policy("06:00", "08:00").needsPin(HOME, at("2026-12-02T12:00:00")));
    }

    @Test
    public void windowFollowsDaylightSaving() {
        FamilyPolicy p = policy("06:00", "08:00");
        // 13:30 UTC is 06:30 MST in December and 07:30 MDT in July: inside the window both times.
        assertFalse(p.needsPin(NETFLIX, ZonedDateTime.parse("2026-12-02T13:30:00Z")));
        assertFalse(p.needsPin(NETFLIX, ZonedDateTime.parse("2026-07-02T13:30:00Z")));
        // 14:30 UTC is 07:30 MST but 08:30 MDT.
        assertFalse(p.needsPin(NETFLIX, ZonedDateTime.parse("2026-12-02T14:30:00Z")));
        assertTrue(p.needsPin(NETFLIX, ZonedDateTime.parse("2026-07-02T14:30:00Z")));
    }

    @Test
    public void windowOffWhenStartEqualsEnd() {
        assertTrue(policy("06:00", "06:00").needsPin(NETFLIX, at("2026-12-02T06:30:00")));
    }

    @Test
    public void windowPastMidnightBelongsToItsStartDay() {
        FamilyPolicy.Window w = new FamilyPolicy.Window(LocalTime.parse("22:00"), LocalTime.parse("01:00"), ZONE,
                EnumSet.of(DayOfWeek.FRIDAY));
        assertTrue(w.contains(at("2026-12-04T23:00:00")));    // Friday night
        assertTrue(w.contains(at("2026-12-05T00:30:00")));    // early Saturday, still Friday's window
        assertFalse(w.contains(at("2026-12-05T23:00:00")));   // Saturday night
    }

    @Test
    public void daysLimitTheWindow() {
        FamilyPolicy.Window w = new FamilyPolicy.Window(LocalTime.parse("06:00"), LocalTime.parse("08:00"), ZONE,
                new HashSet<>(Arrays.asList(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)));
        assertFalse(w.contains(at("2026-12-02T07:00:00")));   // Wednesday
        assertTrue(w.contains(at("2026-12-05T07:00:00")));    // Saturday
    }

    @Test
    public void minutesLeftRoundsUpForWarnings() {
        FamilyPolicy.Window w = policy("06:00", "08:00").window;
        assertEquals(15, w.minutesLeft(at("2026-12-02T07:45:00")));
        assertEquals(1, w.minutesLeft(at("2026-12-02T07:59:01")));
        assertEquals(-1, w.minutesLeft(at("2026-12-02T08:00:00")));
    }

    private static FamilyPolicy.Window window(boolean on, String skip) {
        return new FamilyPolicy.Window(LocalTime.parse("06:00"), LocalTime.parse("08:00"), ZONE,
                EnumSet.allOf(DayOfWeek.class), on, skip == null ? null : java.time.LocalDate.parse(skip));
    }

    @Test
    public void switchedOffOpensNothing() {
        assertFalse(window(false, null).contains(at("2026-12-02T07:00:00")));
        assertTrue(window(true, null).contains(at("2026-12-02T07:00:00")));
    }

    @Test
    public void skipTakesOneMorningOnly() {
        FamilyPolicy.Window w = window(true, "2026-12-03");
        assertTrue(w.contains(at("2026-12-02T07:00:00")));
        assertFalse(w.contains(at("2026-12-03T07:00:00")));
        assertTrue(w.contains(at("2026-12-04T07:00:00")));
        assertEquals(-1, w.minutesLeft(at("2026-12-03T07:50:00")));
    }

    @Test
    public void nextFreeTimeIsTodayUntilItEnds() {
        FamilyPolicy.Window w = window(true, null);
        assertEquals("2026-12-02", w.nextStartDate(at("2026-12-02T05:00:00")).toString());
        assertEquals("2026-12-02", w.nextStartDate(at("2026-12-02T07:30:00")).toString());
        assertEquals("2026-12-03", w.nextStartDate(at("2026-12-02T08:00:00")).toString());
    }

    @Test
    public void skipPastMidnightNamesItsStartDay() {
        FamilyPolicy.Window w = new FamilyPolicy.Window(LocalTime.parse("22:00"), LocalTime.parse("01:00"), ZONE,
                EnumSet.allOf(DayOfWeek.class), true, java.time.LocalDate.parse("2026-12-04"));
        assertFalse(w.contains(at("2026-12-05T00:30:00")));   // Friday's window, skipped
        assertTrue(w.contains(at("2026-12-05T22:30:00")));    // Saturday's
        assertEquals("2026-12-04", w.nextStartDate(at("2026-12-05T00:30:00")).toString());
    }

    @Test
    public void openAppNeverAsksAndGetsNoEndOfWindowWarning() {
        String kids = "org.example.kids";
        FamilyPolicy p = new FamilyPolicy(new HashSet<>(Arrays.asList(HOME, kids)), new HashSet<>(Arrays.asList(NETFLIX, kids)),
                policy("06:00", "08:00").window);
        assertFalse(p.needsPin(kids, at("2026-12-02T12:00:00")));
        assertFalse(p.needsPin(kids, at("2026-12-02T07:00:00")));
        assertFalse(p.freeOnlyByWindow(kids, at("2026-12-02T07:00:00")));   // no warnings, no 08:00 cover
        assertTrue(p.freeOnlyByWindow(NETFLIX, at("2026-12-02T07:00:00")));
    }

    @Test
    public void looksChangeTheLookButNotTheFamilySetup() {
        assertTrue(FamilyLooks.lookMaySet("wallpaper_rotation_minutes"));
        assertTrue(FamilyLooks.lookMaySet("dock_glass"));
        assertFalse(FamilyLooks.lookMaySet("dock_apps"));
        assertFalse(FamilyLooks.lookMaySet("app_keys"));
        assertFalse(FamilyLooks.lookMaySet("launch_actions"));
        assertTrue(FamilyLooks.lookMaySet("columns"));   // the layout is the look's
        assertFalse(FamilyLooks.lookMaySet("hidden_apps"));
        assertTrue(FamilyLooks.lookMaySet("wallpaper_captions"));
        assertTrue(FamilyLooks.lookMaySet("tile_menu"));
        assertEquals("Ambient glass", FamilyLooks.label("ambient-glass"));
    }

    @Test
    public void pinHashVerifiesAndRejects() {
        String stored = FamilyPin.hash("4321");
        assertTrue(FamilyPin.verify("4321", stored));
        assertFalse(FamilyPin.verify("4322", stored));
        assertFalse(FamilyPin.verify("4321", "garbage"));
        assertFalse(stored.contains("4321"));
    }

    @Test
    public void pinFormat() {
        assertTrue(FamilyPin.validFormat("0000"));
        assertFalse(FamilyPin.validFormat("123"));
        assertFalse(FamilyPin.validFormat("12a4"));
        assertFalse(FamilyPin.validFormat("123456789"));
    }

    @Test
    public void lockoutLastsSixtySeconds() {
        assertEquals(0, FamilyPin.lockoutLeft(0, 1_000));
        assertEquals(60_000, FamilyPin.lockoutLeft(1_000, 1_000));
        assertEquals(1, FamilyPin.lockoutLeft(1_000, 60_999));
        assertEquals(0, FamilyPin.lockoutLeft(1_000, 61_000));
        assertEquals(0, FamilyPin.lockoutLeft(100_000, 1_000));   // a clock that went backwards doesn't lock forever
    }

    @Test
    public void freeTimeNowOpensFreeAppsUntilItEnds() {
        FamilyPolicy.Window morning = new FamilyPolicy.Window(LocalTime.of(6, 0), LocalTime.of(8, 0), ZONE,
                EnumSet.allOf(DayOfWeek.class));
        ZonedDateTime evening = at("2026-12-04T17:00");
        java.time.Instant until = evening.plusMinutes(30).toInstant();
        FamilyPolicy p = new FamilyPolicy(Collections.singleton("android"), Collections.emptySet(),
                Collections.singleton(NETFLIX), morning, until, false);
        assertFalse(p.needsPin(NETFLIX, evening));
        assertTrue(p.needsPin(YOUTUBE, evening));                          // not a Free app
        assertEquals(30, p.freeMinutesLeft(evening));
        assertEquals(1, p.freeMinutesLeft(evening.plusMinutes(29).plusSeconds(1)));
        assertTrue(p.needsPin(NETFLIX, evening.plusMinutes(30)));          // ended
        assertTrue(p.freeOnlyByWindow(NETFLIX, evening));                  // so the end warnings apply
    }

    @Test
    public void lockNowLocksOpenAppsButNotTheSystem() {
        FamilyPolicy.Window morning = new FamilyPolicy.Window(LocalTime.of(6, 0), LocalTime.of(8, 0), ZONE,
                EnumSet.allOf(DayOfWeek.class));
        ZonedDateTime inWindow = at("2026-12-04T07:00");
        String kids = "org.example.kids";
        FamilyPolicy p = new FamilyPolicy(Collections.singleton("android"), Collections.singleton(kids),
                Collections.singleton(NETFLIX), morning, inWindow.plusHours(1).toInstant(), true);
        assertTrue(p.needsPin(kids, inWindow));
        assertTrue(p.needsPin(NETFLIX, inWindow));
        assertFalse(p.needsPin("android", inWindow));
        assertFalse(p.freeOnlyByWindow(NETFLIX, inWindow));
        FamilyPolicy unlocked = new FamilyPolicy(Collections.singleton("android"), Collections.singleton(kids),
                Collections.singleton(NETFLIX), morning, null, false);
        assertFalse(unlocked.needsPin(kids, at("2026-12-04T21:00")));
    }

    @Test
    public void lockoutsGrowToFiveMinutes() {
        assertEquals(0, FamilyPin.lockoutMs(0));
        assertEquals(60_000, FamilyPin.lockoutMs(1));
        assertEquals(120_000, FamilyPin.lockoutMs(2));
        assertEquals(240_000, FamilyPin.lockoutMs(3));
        assertEquals(300_000, FamilyPin.lockoutMs(4));
        assertEquals(300_000, FamilyPin.lockoutMs(40));
        assertEquals(1, FamilyPin.lockoutLeft(1, 240_000, 240_000));
        assertEquals(0, FamilyPin.lockoutLeft(1, 240_000, 240_001));
    }
}
