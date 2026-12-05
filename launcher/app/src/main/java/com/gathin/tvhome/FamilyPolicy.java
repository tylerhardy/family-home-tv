package com.gathin.tvhome;

import java.time.Instant;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * family: the lock rules, free of Android classes so they can be unit-tested.
 *
 * Everything is locked unless it is always open, or it is a free-window app and the clock is inside the
 * window. An unlock with the PIN is for one app and one visit (FamilyUnlocks), so it is not held here.
 */
final class FamilyPolicy {

    /** Daily window in a fixed zone, end exclusive. A window whose end is before its start runs past midnight. */
    static final class Window {
        final LocalTime start, end;
        final ZoneId zone;
        final Set<DayOfWeek> days;
        /** The parent's switch: off keeps the times but opens nothing. */
        final boolean enabled;
        /** One occurrence skipped, named by the date it starts on; null for none. */
        final LocalDate skip;

        Window(LocalTime start, LocalTime end, ZoneId zone, Set<DayOfWeek> days) {
            this(start, end, zone, days, true, null);
        }

        Window(LocalTime start, LocalTime end, ZoneId zone, Set<DayOfWeek> days, boolean enabled, LocalDate skip) {
            this.start = start;
            this.end = end;
            this.zone = zone;
            this.days = Collections.unmodifiableSet(new HashSet<>(days));
            this.enabled = enabled;
            this.skip = skip;
        }

        /** Whether the instant falls inside the window. Days name the day the window starts on. */
        boolean contains(ZonedDateTime when) {
            if (!enabled) return false;
            LocalDate from = startDateAt(when);
            return from != null && !from.equals(skip);
        }

        /** The start date of the occurrence the instant falls in (ignoring the switch and the skip), or null. */
        private LocalDate startDateAt(ZonedDateTime when) {
            if (start.equals(end)) return null;
            ZonedDateTime local = when.withZoneSameInstant(zone);
            LocalTime t = local.toLocalTime();
            LocalDate d = local.toLocalDate();
            if (start.isBefore(end)) {
                return days.contains(d.getDayOfWeek()) && !t.isBefore(start) && t.isBefore(end) ? d : null;
            }
            if (!t.isBefore(start)) return days.contains(d.getDayOfWeek()) ? d : null;
            return t.isBefore(end) && days.contains(d.minusDays(1).getDayOfWeek()) ? d.minusDays(1) : null;
        }

        /** The start date of the occurrence under way or the next one to come, for "skip the next free time". */
        LocalDate nextStartDate(ZonedDateTime when) {
            if (start.equals(end) || days.isEmpty()) return null;
            LocalDateTime now = when.withZoneSameInstant(zone).toLocalDateTime();
            LocalDate today = now.toLocalDate();
            for (int i = -1; i <= 7; i++) {
                LocalDate d = today.plusDays(i);
                if (!days.contains(d.getDayOfWeek())) continue;
                LocalDateTime close = start.isBefore(end) ? d.atTime(end) : d.plusDays(1).atTime(end);
                if (close.isAfter(now)) return d;
            }
            return null;
        }

        /** Minutes until the window closes, or -1 when outside it. Rounded up, so 07:59:01 gives 1. */
        long minutesLeft(ZonedDateTime when) {
            if (!contains(when)) return -1;
            ZonedDateTime local = when.withZoneSameInstant(zone);
            ZonedDateTime close = local.with(end);
            if (!close.isAfter(local)) close = close.plusDays(1);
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

    FamilyPolicy(Set<String> alwaysOpen, Set<String> freeApps, Window window) {
        this(alwaysOpen, Collections.emptySet(), freeApps, window, null, false);
    }

    FamilyPolicy(Set<String> alwaysOpen, Set<String> openApps, Set<String> freeApps, Window window,
                 Instant bonusUntil, boolean locked) {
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
        if (locked) return true;
        if (openApps.contains(pkg)) return false;
        return !(freeApps.contains(pkg) && freeNow(now));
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
        return pkg != null && !alwaysOpen.contains(pkg) && !locked && !openApps.contains(pkg)
                && freeApps.contains(pkg) && freeNow(now);
    }
}
