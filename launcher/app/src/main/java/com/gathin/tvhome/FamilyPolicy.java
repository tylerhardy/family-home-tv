package com.gathin.tvhome;

import java.time.Instant;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * family: the lock rules, free of Android classes so they can be unit-tested.
 *
 * Everything is locked unless it is always open, or it is a free-window app and the clock is inside the
 * window. Bedtime locks everything as Lock now does, and an app with a daily limit locks once today's use reaches
 * it, even an always-open one. An unlock with the PIN is for one app and one visit (FamilyUnlocks), so it is not held here.
 */
final class FamilyPolicy {

    /** Weekend free time runs on these days; weekend bedtime on the nights before them. */
    static final Set<DayOfWeek> WEEKEND_DAYS = Collections.unmodifiableSet(
            java.util.EnumSet.of(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY));
    static final Set<DayOfWeek> WEEKEND_NIGHTS = Collections.unmodifiableSet(
            java.util.EnumSet.of(DayOfWeek.FRIDAY, DayOfWeek.SATURDAY));

    /**
     * Daily window in a fixed zone, end exclusive. A window whose end is before its start runs past midnight. It can
     * have other hours on some days (weekends), chosen by the day an occurrence starts on; equal hours on those
     * days mean none then.
     */
    static final class Window {
        final LocalTime start, end;
        final ZoneId zone;
        final Set<DayOfWeek> days;
        /** The parent's switch: off keeps the times but opens nothing. */
        final boolean enabled;
        /** One occurrence skipped, named by the date it starts on; null for none. */
        final LocalDate skip;
        /** Other hours on altDays; null for the same hours every day. */
        final LocalTime altStart, altEnd;
        final Set<DayOfWeek> altDays;

        Window(LocalTime start, LocalTime end, ZoneId zone, Set<DayOfWeek> days) {
            this(start, end, zone, days, true, null);
        }

        Window(LocalTime start, LocalTime end, ZoneId zone, Set<DayOfWeek> days, boolean enabled, LocalDate skip) {
            this(start, end, zone, days, enabled, skip, null, null, Collections.emptySet());
        }

        Window(LocalTime start, LocalTime end, ZoneId zone, Set<DayOfWeek> days, boolean enabled, LocalDate skip,
               LocalTime altStart, LocalTime altEnd, Set<DayOfWeek> altDays) {
            this.start = start;
            this.end = end;
            this.zone = zone;
            this.days = Collections.unmodifiableSet(new HashSet<>(days));
            this.enabled = enabled;
            this.skip = skip;
            boolean alt = altStart != null && altEnd != null && altDays != null && !altDays.isEmpty();
            this.altStart = alt ? altStart : null;
            this.altEnd = alt ? altEnd : null;
            this.altDays = alt ? Collections.unmodifiableSet(new HashSet<>(altDays)) : Collections.emptySet();
        }

        /** The same window with other hours on these days; null hours for none. */
        Window withAlt(LocalTime s, LocalTime e, Set<DayOfWeek> on) {
            return new Window(start, end, zone, days, enabled, skip, s, e, on);
        }

        boolean hasAlt() {
            return altStart != null;
        }

        /** The hours of the occurrence that starts on this date. */
        LocalTime startOn(LocalDate d) {
            return altDays.contains(d.getDayOfWeek()) ? altStart : start;
        }

        LocalTime endOn(LocalDate d) {
            return altDays.contains(d.getDayOfWeek()) ? altEnd : end;
        }

        /** An occurrence starts on this date. */
        private boolean runsOn(LocalDate d) {
            return days.contains(d.getDayOfWeek()) && !startOn(d).equals(endOn(d));
        }

        /** When the occurrence that starts on this date closes. */
        private LocalDateTime closeOf(LocalDate d) {
            LocalTime s = startOn(d), e = endOn(d);
            return s.isBefore(e) ? d.atTime(e) : d.plusDays(1).atTime(e);
        }

        /** Whether the instant falls inside the window. Days name the day the window starts on. */
        boolean contains(ZonedDateTime when) {
            if (!enabled) return false;
            LocalDate from = startDateAt(when);
            return from != null && !from.equals(skip);
        }

        /** The start date of the occurrence the instant falls in (ignoring the switch and the skip), or null. */
        private LocalDate startDateAt(ZonedDateTime when) {
            LocalDateTime now = when.withZoneSameInstant(zone).toLocalDateTime();
            LocalDate d = now.toLocalDate();
            for (LocalDate c : new LocalDate[]{d, d.minusDays(1)}) {
                if (!runsOn(c)) continue;
                if (!now.isBefore(c.atTime(startOn(c))) && now.isBefore(closeOf(c))) return c;
            }
            return null;
        }

        /** When the occurrence under way ends, or null outside one. */
        LocalDateTime endsAt(ZonedDateTime when) {
            if (!contains(when)) return null;
            return closeOf(startDateAt(when));
        }

        /** When the next occurrence starts, after this instant (a skipped day and a switched-off window count), or null. */
        LocalDateTime nextStartAt(ZonedDateTime when) {
            if (!enabled || days.isEmpty()) return null;
            LocalDateTime now = when.withZoneSameInstant(zone).toLocalDateTime();
            for (int i = 0; i <= 7; i++) {
                LocalDate d = now.toLocalDate().plusDays(i);
                if (!runsOn(d) || d.equals(skip)) continue;
                LocalDateTime start = d.atTime(startOn(d));
                if (start.isAfter(now)) return start;
            }
            return null;
        }

        /** The start date of the occurrence under way or the next one to come, for "skip the next free time". */
        LocalDate nextStartDate(ZonedDateTime when) {
            if (days.isEmpty()) return null;
            LocalDateTime now = when.withZoneSameInstant(zone).toLocalDateTime();
            LocalDate today = now.toLocalDate();
            for (int i = -1; i <= 7; i++) {
                LocalDate d = today.plusDays(i);
                if (runsOn(d) && closeOf(d).isAfter(now)) return d;
            }
            return null;
        }

        /**
         * Minutes until the next occurrence starts, rounded up, when it starts within the hour; -1 otherwise, inside
         * one, or for a skipped or switched-off window. For the warnings before bedtime.
         */
        long minutesUntilStart(ZonedDateTime when) {
            if (!enabled || contains(when)) return -1;
            ZonedDateTime local = when.withZoneSameInstant(zone);
            for (int i = 0; i <= 1; i++) {
                LocalDate d = local.toLocalDate().plusDays(i);
                if (!runsOn(d) || d.equals(skip)) continue;
                ZonedDateTime at = d.atTime(startOn(d)).atZone(zone);
                if (!at.isAfter(local)) continue;
                long seconds = java.time.Duration.between(local, at).getSeconds();
                return seconds <= 3600 ? (seconds + 59) / 60 : -1;
            }
            return -1;
        }

        /** Minutes until the window closes, or -1 when outside it. Rounded up, so 07:59:01 gives 1. */
        long minutesLeft(ZonedDateTime when) {
            if (!contains(when)) return -1;
            ZonedDateTime local = when.withZoneSameInstant(zone);
            ZonedDateTime close = closeOf(startDateAt(when)).atZone(zone);
            long seconds = java.time.Duration.between(local, close).getSeconds();
            return (seconds + 59) / 60;
        }
    }

    /** The system's overlays and helpers: never locked, not even by Lock now. */
    final Set<String> alwaysOpen;
    /** Apps the parent made always open: no PIN, except while the TV is locked. */
    final Set<String> openApps;
    final Set<String> freeApps;
    final Window window;
    /** A free time started on the spot ("Free time now"), running until this instant; null for none. */
    final Instant bonusUntil;
    /** Lock now: everything but the system's overlays needs the PIN until the parent unlocks. */
    final boolean locked;
    /** Bedtime: a daily window in which everything needs the PIN, as with Lock now; null for none. */
    final Window bedtime;
    /** Daily limits in minutes, by package. */
    final Map<String, Integer> limits;
    /** Today's use in seconds, by package. */
    final Map<String, Long> used;

    FamilyPolicy(Set<String> alwaysOpen, Set<String> freeApps, Window window) {
        this(alwaysOpen, Collections.emptySet(), freeApps, window, null, false);
    }

    FamilyPolicy(Set<String> alwaysOpen, Set<String> openApps, Set<String> freeApps, Window window,
                 Instant bonusUntil, boolean locked) {
        this(alwaysOpen, openApps, freeApps, window, bonusUntil, locked, null, Collections.emptyMap(),
                Collections.emptyMap());
    }

    FamilyPolicy(Set<String> alwaysOpen, Set<String> openApps, Set<String> freeApps, Window window,
                 Instant bonusUntil, boolean locked, Window bedtime, Map<String, Integer> limits,
                 Map<String, Long> used) {
        this.bedtime = bedtime;
        this.limits = Collections.unmodifiableMap(new HashMap<>(limits));
        this.used = Collections.unmodifiableMap(new HashMap<>(used));
        this.alwaysOpen = Collections.unmodifiableSet(new HashSet<>(alwaysOpen));
        this.openApps = Collections.unmodifiableSet(new HashSet<>(openApps));
        this.freeApps = Collections.unmodifiableSet(new HashSet<>(freeApps));
        this.window = window;
        this.bonusUntil = bonusUntil;
        this.locked = locked;
    }

    /** True when opening this package needs the PIN at this moment. */
    boolean needsPin(String pkg, ZonedDateTime now) {
        if (pkg == null || alwaysOpen.contains(pkg)) return false;
        if (locked || bedtimeNow(now) || overLimit(pkg)) return true;
        if (openApps.contains(pkg)) return false;
        return !(freeApps.contains(pkg) && freeNow(now));
    }

    /** Why this package needs the PIN now, for the PIN screen: "bedtime", "limit", "locked", "pin", or null. */
    String reason(String pkg, ZonedDateTime now) {
        if (!needsPin(pkg, now)) return null;
        if (locked) return "locked";
        if (bedtimeNow(now)) return "bedtime";
        if (overLimit(pkg)) return "limit";
        return "pin";
    }

    /**
     * For the PIN screen, what a child can wait for: the reason (as {@link #reason}) and, where there is one, the
     * time it changes: the end of bedtime, or the next free time for an app set to Free. "limit" waits for midnight.
     */
    static final class Opens {
        final String why;
        final LocalDateTime at;

        Opens(String why, LocalDateTime at) {
            this.why = why;
            this.at = at;
        }
    }

    Opens opens(String pkg, ZonedDateTime now) {
        String why = reason(pkg, now);
        if (why == null) return null;
        if ("bedtime".equals(why)) return new Opens(why, bedtime.endsAt(now));
        if ("pin".equals(why) && freeApps.contains(pkg) && window != null) return new Opens(why, window.nextStartAt(now));
        return new Opens(why, null);
    }

    boolean bedtimeNow(ZonedDateTime now) {
        return bedtime != null && bedtime.contains(now);
    }

    /** Minutes until bedtime starts, when within the hour; -1 otherwise. */
    long bedtimeMinutesAway(ZonedDateTime now) {
        return bedtime == null ? -1 : bedtime.minutesUntilStart(now);
    }

    /** The package has a daily limit and today's use has reached it. */
    boolean overLimit(String pkg) {
        return limitSecondsLeft(pkg) == 0;
    }

    /** Seconds of the daily limit left today, 0 once used up; -1 for a package without a limit. */
    long limitSecondsLeft(String pkg) {
        Integer limit = pkg == null ? null : limits.get(pkg);
        if (limit == null || limit <= 0) return -1;
        Long u = used.get(pkg);
        return Math.max(0, limit * 60L - (u == null ? 0 : u));
    }

    /** Free time is on now: the daily window, or a free time started on the spot. */
    boolean freeNow(ZonedDateTime now) {
        return (window != null && window.contains(now)) || bonusMinutesLeft(now) > 0;
    }

    /** Minutes left in a free time started on the spot, rounded up; -1 when none is running. */
    long bonusMinutesLeft(ZonedDateTime now) {
        if (bonusUntil == null) return -1;
        long seconds = java.time.Duration.between(now.toInstant(), bonusUntil).getSeconds();
        return seconds > 0 ? (seconds + 59) / 60 : -1;
    }

    /** Minutes until free time ends, whichever of the window and a spot free time ends later; -1 outside both. */
    long freeMinutesLeft(ZonedDateTime now) {
        long w = window == null ? -1 : window.minutesLeft(now);
        return Math.max(w, bonusMinutesLeft(now));
    }

    /** True when the package opens freely only because of free time, so it locks when free time ends. */
    boolean freeOnlyByWindow(String pkg, ZonedDateTime now) {
        return pkg != null && !alwaysOpen.contains(pkg) && !locked && !bedtimeNow(now) && !overLimit(pkg)
                && !openApps.contains(pkg)
                && freeApps.contains(pkg) && freeNow(now);
    }

    /**
     * Whether a correct PIN over a cover should start the covered app again: always for an ordinary app, which may
     * have closed its own screen under the cover; never for our own screens, or for the TV app, whose launch intent
     * can switch the input.
     */
    static boolean reopensAfterPin(String pkg, String own, String tvApp) {
        return pkg != null && !pkg.equals(own) && !pkg.equals(tvApp);
    }

    /** Usage and limit keys for an input tile: this, then the tile's key ("tvinput.xbox"). A package name can't
     *  collide: no app is published under it. */
    static final String INPUT_KEY = "tvinput.";

    /** The choices for turning the TV off after bedtime starts, in minutes; 0 for never. */
    static final int[] BED_OFF_CHOICES = {0, 15, 30, 60};

    /** What the weekly restart does on this tick: Sunday 3 to 4 a.m., once that day, only with the screen off. */
    enum WeeklyRestart { WAIT, SKIP, RESTART }

    static final long WEEKLY_RESTART_MIN_UP_MS = 12 * 3_600_000L;

    /**
     * WAIT: not now (wrong hour, done today, or someone is watching: tried again until 4). SKIP: mark today done
     * without restarting, because the TV restarted in the last 12 hours. RESTART: mark today done and restart.
     */
    static WeeklyRestart weeklyRestart(ZonedDateTime now, String lastDay, boolean screenOn, long upMs) {
        return weeklyRestart(now, lastDay, screenOn, upMs, false);
    }

    /** The same, with nightly: every night at 3, not only Sunday. */
    static WeeklyRestart weeklyRestart(ZonedDateTime now, String lastDay, boolean screenOn, long upMs, boolean nightly) {
        if ((!nightly && now.getDayOfWeek() != java.time.DayOfWeek.SUNDAY) || now.getHour() != 3) return WeeklyRestart.WAIT;
        if (now.toLocalDate().toString().equals(lastDay) || screenOn) return WeeklyRestart.WAIT;
        return upMs < WEEKLY_RESTART_MIN_UP_MS ? WeeklyRestart.SKIP : WeeklyRestart.RESTART;
    }

    /** The next choice after this one, round to never; a value from the page that isn't a choice starts over. */
    static int nextBedOff(int now) {
        for (int i = 0; i < BED_OFF_CHOICES.length; i++) {
            if (BED_OFF_CHOICES[i] == now) return BED_OFF_CHOICES[(i + 1) % BED_OFF_CHOICES.length];
        }
        return BED_OFF_CHOICES[1];
    }

    /** Minutes of wind-down before bedtime. */
    static final int WIND_DOWN_MINUTES = 5;

    /**
     * How dark the wind-down dimmer is with this many minutes to bedtime (rounded up, as bedtimeMinutesAway gives
     * them): 0 outside the last five minutes, then from 0.15 at five minutes to 0.55 at one.
     */
    static float windDownAlpha(long minutesAway) {
        if (minutesAway < 1 || minutesAway > WIND_DOWN_MINUTES) return 0f;
        return 0.15f + 0.10f * (WIND_DOWN_MINUTES - minutesAway);
    }

    /** Whole minutes left, rounded up; 0 means time's up. FamilyTiles words it ("25 min left", "1 h 10 min left"). */
    static int minutesLeft(long secs) {
        return secs <= 0 ? 0 : (int) ((secs + 59) / 60);
    }

    /**
     * The volume limit in force at {@code now}: steps are {minute of day, limit}, sorted by minute, each lasting until
     * the next and the last running past midnight to the first. With no steps it is {@code base} (0 for none).
     */
    static int volumeCap(int base, int[][] steps, LocalTime now) {
        int i = volumeStep(steps, now);
        return i < 0 ? base : steps[i][1];
    }

    /** Which step is in force at {@code now} (steps as in volumeCap, a third field 1 to turn the volume to it), or -1. */
    static int volumeStep(int[][] steps, LocalTime now) {
        if (steps == null || steps.length == 0) return -1;
        int m = now.getHour() * 60 + now.getMinute(), i = steps.length - 1;
        for (int j = 0; j < steps.length; j++) if (steps[j][0] <= m) i = j;
        return i;
    }

    /**
     * When the step in force at {@code now} began, as "date@minute": it changes exactly when a new step starts, so the
     * gatekeeper turns the volume once per start. A step that began before midnight began yesterday. Null for no steps.
     */
    static String volumeStepStart(int[][] steps, java.time.LocalDateTime now) {
        int i = volumeStep(steps, now.toLocalTime());
        if (i < 0) return null;
        java.time.LocalDate day = now.toLocalDate();
        if (steps[i][0] > now.getHour() * 60 + now.getMinute()) day = day.minusDays(1);
        return day + "@" + steps[i][0];
    }

    /**
     * What the TV's own app shows, named from its current source (the TCL property persist.sys.curInput, a TV input
     * id): "AirPlay", "TCL Channel", "Live TV" for the tuner, "HDMI n" for hardware inputs 15 to 18, or null when
     * it can't tell. An input tile's own name comes first, from its caller.
     */
    static String sourceLabel(String inputId) {
        if (inputId == null || inputId.isEmpty()) return null;
        String id = inputId.toLowerCase(java.util.Locale.ROOT);
        if (id.contains("airplay")) return "AirPlay";
        if (id.contains("channelplus") || id.contains("iptv")) return "TCL Channel";
        if (id.contains("tunerinput")) return "Live TV";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("/hw(1[5-8])$").matcher(id);
        if (m.find()) return "HDMI " + (Integer.parseInt(m.group(1)) - 14);
        return null;
    }
}
