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
import java.util.HashMap;
import java.util.Map;

/** family: the free window and the lock rule. */
public class FamilyPolicyTest {
    private static final ZoneId ZONE = ZoneId.of("America/Ciudad_Juarez");
    private static final String NETFLIX = "com.netflix.ninja", YOUTUBE = "com.google.android.youtube.tv",
            HOME = "com.gathin.tvhome";

    private static FamilyPolicy policy(String start, String end) {
        return new FamilyPolicy(Collections.singleton(HOME), Collections.singleton(NETFLIX),
                new FamilyPolicy.Window(LocalTime.parse(start), LocalTime.parse(end), ZONE,
                        EnumSet.allOf(DayOfWeek.class)));
    }

    private static ZonedDateTime at(String iso) {
        return ZonedDateTime.parse(iso + "-07:00[America/Ciudad_Juarez]");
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

    // Bedtime and daily limits ----------------------------------------------------------------------------------

    private static final String KIDS = "org.example.kids";

    /** Netflix free 16:00-18:00, kids always open, bedtime 20:30-07:00, a daily limit on kids. */
    private static FamilyPolicy evening(int kidsLimit, long kidsUsedSeconds, String bedStart, String bedEnd) {
        Map<String, Integer> limits = new HashMap<>();
        if (kidsLimit > 0) limits.put(KIDS, kidsLimit);
        Map<String, Long> used = new HashMap<>();
        used.put(KIDS, kidsUsedSeconds);
        return new FamilyPolicy(Collections.singleton(HOME), Collections.singleton(KIDS), Collections.singleton(NETFLIX),
                new FamilyPolicy.Window(LocalTime.parse("16:00"), LocalTime.parse("18:00"), ZONE, EnumSet.allOf(DayOfWeek.class)),
                null, false,
                new FamilyPolicy.Window(LocalTime.parse(bedStart), LocalTime.parse(bedEnd), ZONE, EnumSet.allOf(DayOfWeek.class)),
                limits, used);
    }

    @Test
    public void bedtimeLocksEverythingButTheSystem() {
        FamilyPolicy p = evening(0, 0, "20:30", "07:00");
        assertFalse(p.needsPin(KIDS, at("2026-12-02T20:29:59")));
        assertTrue(p.needsPin(KIDS, at("2026-12-02T20:30:00")));
        assertTrue(p.needsPin(KIDS, at("2026-12-03T06:59:59")));
        assertFalse(p.needsPin(KIDS, at("2026-12-03T07:00:00")));
        assertFalse(p.needsPin(HOME, at("2026-12-02T23:00:00")));
        assertEquals("bedtime", p.reason(KIDS, at("2026-12-02T23:00:00")));
    }

    @Test
    public void bedtimeBeatsFreeTime() {
        FamilyPolicy p = evening(0, 0, "17:00", "07:00");
        assertFalse(p.needsPin(NETFLIX, at("2026-12-02T16:59:00")));
        assertTrue(p.needsPin(NETFLIX, at("2026-12-02T17:00:00")));
        assertFalse(p.freeOnlyByWindow(NETFLIX, at("2026-12-02T17:30:00")));
    }

    @Test
    public void noBedtimeWhenTheHoursAreEqual() {
        FamilyPolicy p = evening(0, 0, "00:00", "00:00");
        assertFalse(p.needsPin(KIDS, at("2026-12-02T23:00:00")));
        assertEquals(-1, p.bedtimeMinutesAway(at("2026-12-02T23:00:00")));
    }

    @Test
    public void bedtimeWarnsWithinTheHour() {
        FamilyPolicy p = evening(0, 0, "20:30", "07:00");
        assertEquals(-1, p.bedtimeMinutesAway(at("2026-12-02T19:29:00")));
        assertEquals(60, p.bedtimeMinutesAway(at("2026-12-02T19:30:00")));
        assertEquals(5, p.bedtimeMinutesAway(at("2026-12-02T20:25:00")));
        assertEquals(1, p.bedtimeMinutesAway(at("2026-12-02T20:29:30")));
        assertEquals(-1, p.bedtimeMinutesAway(at("2026-12-02T21:00:00")));   // under way
    }

    @Test
    public void skippedBedtimeNeitherLocksNorWarns() {
        FamilyPolicy.Window bed = new FamilyPolicy.Window(LocalTime.parse("20:30"), LocalTime.parse("07:00"), ZONE,
                EnumSet.allOf(DayOfWeek.class), true, java.time.LocalDate.parse("2026-12-02"));
        assertFalse(bed.contains(at("2026-12-02T22:00:00")));
        assertFalse(bed.contains(at("2026-12-03T06:00:00")));   // the skipped night runs into the morning
        assertEquals(-1, bed.minutesUntilStart(at("2026-12-02T20:25:00")));
        assertTrue(bed.contains(at("2026-12-03T21:00:00")));
    }

    @Test
    public void dailyLimitLocksAnOpenAppOnceUsed() {
        assertFalse(evening(60, 59 * 60 + 59, "00:00", "00:00").needsPin(KIDS, at("2026-12-02T12:00:00")));
        FamilyPolicy over = evening(60, 60 * 60, "00:00", "00:00");
        assertTrue(over.needsPin(KIDS, at("2026-12-02T12:00:00")));
        assertEquals("limit", over.reason(KIDS, at("2026-12-02T12:00:00")));
    }

    @Test
    public void dailyLimitCountsDown() {
        FamilyPolicy p = evening(30, 25 * 60, "00:00", "00:00");
        assertEquals(5 * 60, p.limitSecondsLeft(KIDS));
        assertEquals(-1, p.limitSecondsLeft(NETFLIX));
        assertFalse(p.overLimit(NETFLIX));
    }

    @Test
    public void lockNowStillSaysLocked() {
        FamilyPolicy p = new FamilyPolicy(Collections.singleton(HOME), Collections.singleton(KIDS),
                Collections.emptySet(), null, null, true);
        assertEquals("locked", p.reason(KIDS, at("2026-12-02T12:00:00")));
        assertEquals(null, p.reason(HOME, at("2026-12-02T12:00:00")));
    }

    @Test
    public void aPinOverACoverReopensOrdinaryAppsOnly() {
        String own = "com.gathin.tvhome", tv = "com.tcl.tv";
        assertTrue(FamilyPolicy.reopensAfterPin("com.example.video", own, tv));
        assertFalse(FamilyPolicy.reopensAfterPin(own, own, tv));
        assertFalse(FamilyPolicy.reopensAfterPin(tv, own, tv));
        assertFalse(FamilyPolicy.reopensAfterPin(null, own, tv));
    }

    private static FamilyPolicy.Window daily(String start, String end) {
        return new FamilyPolicy.Window(LocalTime.parse(start), LocalTime.parse(end), ZONE, EnumSet.allOf(DayOfWeek.class));
    }

    @Test
    public void weekendFreeTimeHasItsOwnHours() {
        FamilyPolicy.Window w = daily("06:00", "08:00").withAlt(LocalTime.of(8, 0), LocalTime.of(11, 0), FamilyPolicy.WEEKEND_DAYS);
        assertFalse(w.contains(at("2026-12-05T07:00:00")));   // Saturday
        assertTrue(w.contains(at("2026-12-05T09:00:00")));
        assertTrue(w.contains(at("2026-12-07T07:00:00")));    // Monday
        assertFalse(w.contains(at("2026-12-07T09:00:00")));
        assertEquals(120, w.minutesLeft(at("2026-12-05T09:00:00")));
    }

    @Test
    public void weekendBedtimeFollowsTheNightItStarts() {
        FamilyPolicy.Window b = daily("20:30", "07:00").withAlt(LocalTime.of(22, 0), LocalTime.of(8, 0), FamilyPolicy.WEEKEND_NIGHTS);
        assertFalse(b.contains(at("2026-12-04T21:00:00")));   // Friday night, later bedtime
        assertTrue(b.contains(at("2026-12-04T22:30:00")));
        assertTrue(b.contains(at("2026-12-05T07:30:00")));    // Saturday morning: Friday's night runs to 08:00
        assertTrue(b.contains(at("2026-12-06T07:30:00")));    // Sunday morning
        assertTrue(b.contains(at("2026-12-06T21:00:00")));    // Sunday is a school night
        assertFalse(b.contains(at("2026-12-07T07:30:00")));   // Monday morning: Sunday's night ended at 07:00
        assertEquals(10, b.minutesUntilStart(at("2026-12-04T21:50:00")));
        assertEquals(java.time.LocalDate.of(2026, 12, 4), b.nextStartDate(at("2026-12-04T21:00:00")));
    }

    @Test
    public void equalWeekendHoursMeanNoneThen() {
        FamilyPolicy.Window w = daily("06:00", "08:00").withAlt(LocalTime.MIDNIGHT, LocalTime.MIDNIGHT, FamilyPolicy.WEEKEND_DAYS);
        assertFalse(w.contains(at("2026-12-05T07:00:00")));
        assertTrue(w.contains(at("2026-12-04T07:00:00")));
        assertEquals(java.time.LocalDate.of(2026, 12, 7), w.nextStartDate(at("2026-12-05T07:00:00")));
    }

    @Test
    public void timeLeftReadsShort() {
        assertEquals(0, FamilyPolicy.minutesLeft(0));
        assertEquals(1, FamilyPolicy.minutesLeft(1));
        assertEquals(25, FamilyPolicy.minutesLeft(25 * 60));
        assertEquals(60, FamilyPolicy.minutesLeft(3600));
        assertEquals(70, FamilyPolicy.minutesLeft(70 * 60));
    }

    @Test
    public void windDownDarkensOverTheLastFiveMinutes() {
        assertEquals(0f, FamilyPolicy.windDownAlpha(-1), 0f);
        assertEquals(0f, FamilyPolicy.windDownAlpha(6), 0f);
        assertEquals(0.15f, FamilyPolicy.windDownAlpha(5), 0.001f);
        assertEquals(0.55f, FamilyPolicy.windDownAlpha(1), 0.001f);
        assertEquals(0f, FamilyPolicy.windDownAlpha(0), 0f);
    }

    @Test
    public void pinScreenSaysWhenAFreeAppOpens() {
        FamilyPolicy p = policy("15:00", "18:00");
        FamilyPolicy.Opens before = p.opens(NETFLIX, at("2026-12-02T10:00:00"));
        assertEquals("pin", before.why);
        assertEquals(java.time.LocalDateTime.parse("2026-12-02T15:00:00"), before.at);
        // After today's free time, the next is tomorrow's.
        assertEquals(java.time.LocalDateTime.parse("2026-12-03T15:00:00"), p.opens(NETFLIX, at("2026-12-02T19:00:00")).at);
        // An app that is never free has nothing to wait for; one that is open now has no PIN screen.
        assertEquals(null, p.opens(YOUTUBE, at("2026-12-02T10:00:00")).at);
        assertEquals(null, p.opens(NETFLIX, at("2026-12-02T16:00:00")));
    }

    @Test
    public void pinScreenSaysWhenBedtimeEnds() {
        FamilyPolicy.Window bed = new FamilyPolicy.Window(LocalTime.parse("20:30"), LocalTime.parse("07:00"), ZONE,
                EnumSet.allOf(DayOfWeek.class));
        FamilyPolicy p = new FamilyPolicy(Collections.singleton(HOME), Collections.emptySet(), Collections.singleton(NETFLIX),
                new FamilyPolicy.Window(LocalTime.parse("15:00"), LocalTime.parse("18:00"), ZONE, EnumSet.allOf(DayOfWeek.class)),
                null, false, bed, Collections.emptyMap(), Collections.emptyMap());
        FamilyPolicy.Opens o = p.opens(NETFLIX, at("2026-12-02T21:00:00"));
        assertEquals("bedtime", o.why);
        assertEquals(java.time.LocalDateTime.parse("2026-12-03T07:00:00"), o.at);
    }

    @Test
    public void skippedFreeTimeIsNotPromised() {
        FamilyPolicy.Window w = new FamilyPolicy.Window(LocalTime.parse("15:00"), LocalTime.parse("18:00"), ZONE,
                EnumSet.allOf(DayOfWeek.class), true, java.time.LocalDate.parse("2026-12-02"));
        FamilyPolicy p = new FamilyPolicy(Collections.singleton(HOME), Collections.singleton(NETFLIX), w);
        assertEquals(java.time.LocalDateTime.parse("2026-12-03T15:00:00"), p.opens(NETFLIX, at("2026-12-02T10:00:00")).at);
    }

    @Test
    public void pinScreenWhenTextNamesTheDay() {
        ZonedDateTime now = at("2026-12-02T10:00:00");   // a Wednesday
        assertEquals(0, FamilyPinActivity.whenDays(java.time.LocalDateTime.parse("2026-12-02T15:00:00"), now));
        assertEquals(1, FamilyPinActivity.whenDays(java.time.LocalDateTime.parse("2026-12-03T07:00:00"), now));
        assertEquals(3, FamilyPinActivity.whenDays(java.time.LocalDateTime.parse("2026-12-05T15:00:00"), now));
    }

    @Test
    public void pageHashOfANewPinVerifiesHere() {
        // server.py pin_hash("2468", bytes(range(16))); the same vector is in companion/test_server.py.
        String fromPage = "20000:AAECAwQFBgcICQoLDA0ODw==:h0MGIi0q5Yg6v8canuFhgJi3oz+VBM6j4iE3OcidUnU=";
        assertTrue(FamilyPin.validHash(fromPage));
        assertTrue(FamilyPin.verify("2468", fromPage));
        assertFalse(FamilyPin.verify("2469", fromPage));
        assertTrue(FamilyPin.validHash(FamilyPin.hash("1234")));
        assertFalse(FamilyPin.validHash("1:AAECAwQFBgcICQoLDA0ODw==:h0MGIi0q5Yg6v8canuFhgJi3oz+VBM6j4iE3OcidUnU="));
        assertFalse(FamilyPin.validHash("20000:AAEC:h0MGIi0q5Yg6v8canuFhgJi3oz+VBM6j4iE3OcidUnU="));
        assertFalse(FamilyPin.validHash("20000:AAECAwQFBgcICQoLDA0ODw=="));
        assertFalse(FamilyPin.validHash(null));
    }

    @Test
    public void weeklyRestartRunsOnceEarlySundayWithTheScreenOff() {
        ZoneId z = ZoneId.of("Pacific/Honolulu");
        ZonedDateTime sun3 = ZonedDateTime.of(2026, 12, 13, 3, 5, 0, 0, z);
        long day = 24 * 3_600_000L;
        assertEquals(FamilyPolicy.WeeklyRestart.RESTART, FamilyPolicy.weeklyRestart(sun3, "", false, 7 * day));
        assertEquals(FamilyPolicy.WeeklyRestart.WAIT, FamilyPolicy.weeklyRestart(sun3, "2026-12-13", false, 7 * day));
        assertEquals(FamilyPolicy.WeeklyRestart.WAIT, FamilyPolicy.weeklyRestart(sun3, "", true, 7 * day));
        assertEquals(FamilyPolicy.WeeklyRestart.SKIP, FamilyPolicy.weeklyRestart(sun3, "", false, 3_600_000L));
        assertEquals(FamilyPolicy.WeeklyRestart.WAIT, FamilyPolicy.weeklyRestart(sun3.withHour(4), "", false, 7 * day));
        assertEquals(FamilyPolicy.WeeklyRestart.WAIT, FamilyPolicy.weeklyRestart(sun3.withHour(2), "", false, 7 * day));
        assertEquals(FamilyPolicy.WeeklyRestart.WAIT, FamilyPolicy.weeklyRestart(sun3.minusDays(1), "", false, 7 * day));
        assertEquals(FamilyPolicy.WeeklyRestart.RESTART, FamilyPolicy.weeklyRestart(sun3.withMinute(59), "2026-12-06", false, 7 * day));
        // Nightly: any day at 3, once a day, and still not within 12 h of a restart.
        assertEquals(FamilyPolicy.WeeklyRestart.RESTART, FamilyPolicy.weeklyRestart(sun3.minusDays(1), "2026-12-11", false, day, true));
        assertEquals(FamilyPolicy.WeeklyRestart.WAIT, FamilyPolicy.weeklyRestart(sun3.minusDays(1), sun3.minusDays(1).toLocalDate().toString(), false, day, true));
        assertEquals(FamilyPolicy.WeeklyRestart.WAIT, FamilyPolicy.weeklyRestart(sun3.minusDays(1).withHour(2), "", false, day, true));
        assertEquals(FamilyPolicy.WeeklyRestart.SKIP, FamilyPolicy.weeklyRestart(sun3.minusDays(1), "", false, 3_600_000L, true));
    }

    @Test
    public void bedOffCyclesThroughItsChoices() {
        assertEquals(15, FamilyPolicy.nextBedOff(0));
        assertEquals(30, FamilyPolicy.nextBedOff(15));
        assertEquals(60, FamilyPolicy.nextBedOff(30));
        assertEquals(0, FamilyPolicy.nextBedOff(60));
        assertEquals(15, FamilyPolicy.nextBedOff(45));
    }

    @Test
    public void leftAndRightHoldAtTheEndsOkGoesRound() {
        int[] c = {0, 15, 30, 60};
        assertEquals(30, FamilyParentActivity.step(c, 15, 1));
        assertEquals(0, FamilyParentActivity.step(c, 15, -1));
        assertEquals(0, FamilyParentActivity.step(c, 0, -1));
        assertEquals(60, FamilyParentActivity.step(c, 60, 1));
        assertEquals(0, FamilyParentActivity.step(c, 45, 1));
        assertEquals(0, FamilyParentActivity.cycle(c, 60));
        assertEquals(15, FamilyParentActivity.cycle(c, 0));
    }

    @Test
    public void defaultAvatarMatchesThePage() {
        // index.html: sum of the id's char codes, modulo the list; "a1" is 97 + 49 = 146, 146 % 8 = 2.
        assertEquals("\uD83E\uDD81", FamilyStore.avatarFor("a1"));
        assertEquals(8, FamilyStore.AVATARS.length);
    }

    @Test
    public void updateVersionCodesFollowTheReleaseRule() {
        assertEquals(110200, FamilyUpdate.codeOf("v1.2.0"));
        assertEquals(110300, FamilyUpdate.codeOf("1.3.0"));
        assertEquals(120000, FamilyUpdate.codeOf("v2.0.0"));
        assertEquals(-1, FamilyUpdate.codeOf("v1.2"));
        assertEquals(-1, FamilyUpdate.codeOf("v1.100.0"));
        assertEquals(-1, FamilyUpdate.codeOf(null));
        assertEquals("00ff10", FamilyUpdate.hex(new byte[]{0, -1, 16}));
    }

    @Test
    public void volumeCapFollowsTheStepInForceAndWrapsPastMidnight() {
        int[][] steps = {{6 * 60, 50}, {17 * 60, 60}};
        assertEquals(40, FamilyPolicy.volumeCap(40, new int[0][], LocalTime.of(12, 0)));
        assertEquals(0, FamilyPolicy.volumeCap(0, null, LocalTime.of(12, 0)));
        assertEquals(50, FamilyPolicy.volumeCap(40, steps, LocalTime.of(6, 0)));
        assertEquals(50, FamilyPolicy.volumeCap(40, steps, LocalTime.of(16, 59)));
        assertEquals(60, FamilyPolicy.volumeCap(40, steps, LocalTime.of(17, 0)));
        assertEquals(60, FamilyPolicy.volumeCap(40, steps, LocalTime.of(23, 30)));
        assertEquals(60, FamilyPolicy.volumeCap(40, steps, LocalTime.of(5, 59)));   // the evening step runs past midnight
        assertEquals(30, FamilyPolicy.volumeCap(40, new int[][]{{20 * 60, 30}}, LocalTime.of(9, 0)));
    }

    @Test
    public void volumeStepStartChangesOncePerStepAndCrossesMidnight() {
        int[][] steps = {{6 * 60, 50, 0}, {17 * 60, 60, 1}};
        java.time.LocalDateTime d = java.time.LocalDateTime.of(2026, 12, 7, 0, 0);
        assertEquals("2026-12-07@360", FamilyPolicy.volumeStepStart(steps, d.withHour(6)));
        assertEquals("2026-12-07@360", FamilyPolicy.volumeStepStart(steps, d.withHour(16).withMinute(59)));
        assertEquals("2026-12-07@1020", FamilyPolicy.volumeStepStart(steps, d.withHour(17)));
        assertEquals("2026-12-07@1020", FamilyPolicy.volumeStepStart(steps, d.withHour(23)));
        assertEquals("2026-12-06@1020", FamilyPolicy.volumeStepStart(steps, d.withHour(5)));   // yesterday evening's step
        assertEquals(1, FamilyPolicy.volumeStep(steps, LocalTime.of(5, 0)));
        assertEquals(null, FamilyPolicy.volumeStepStart(new int[0][], d));
    }

    @Test
    public void sourceLabelNamesWhatTheTvAppShows() {
        assertEquals("AirPlay", FamilyPolicy.sourceLabel("com.mediatek.AirplayAPK/.AirPlayTvInputService"));
        assertEquals("TCL Channel", FamilyPolicy.sourceLabel("com.tcl.channelplus/com.tcl.iptv.service.InputService"));
        assertEquals("Live TV", FamilyPolicy.sourceLabel("com.tcl.tvinput/.TunerInputService/HW2"));
        assertEquals("HDMI 1", FamilyPolicy.sourceLabel("com.tcl.tvinput/.TvPassThroughService/HW15"));
        assertEquals("HDMI 4", FamilyPolicy.sourceLabel("com.tcl.tvinput/.TvPassThroughService/HW18"));
        assertEquals(null, FamilyPolicy.sourceLabel(""));
        assertEquals(null, FamilyPolicy.sourceLabel("com.example/.Other"));
    }
}
