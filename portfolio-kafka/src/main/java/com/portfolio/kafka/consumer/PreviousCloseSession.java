package com.portfolio.kafka.consumer;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;

/**
 * Time rules for validating a tick's {@code previousClose} against the NSE session calendar.
 * <p>
 * Timezone contract: epoch values (trade {@code time}, instants with Z) are UTC based and are converted to
 * {@link #IST} explicitly. Local date-times and [y,m,d,...] arrays in the Kafka payload are already IST.
 * A trading date is always a plain IST calendar date, never a UTC date.
 */
final class PreviousCloseSession {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final LocalTime SESSION_START = LocalTime.of(9, 15);
    private static final double EPOCH_MILLIS_THRESHOLD = 1e11;

    enum Verdict {
        /** previousCloseDate equals the session right before the quote's session. */
        VERIFIED,
        /** Payload carries no previousCloseDate (older producer); value is trusted as-is. */
        UNVERIFIED,
        /** previousCloseDate present but wrong or unparseable; value must not be written. */
        REJECTED
    }

    private PreviousCloseSession() {
    }

    static Verdict check(Object rawPreviousCloseDate, LocalDate expectedPriorSession) {
        if (rawPreviousCloseDate == null) {
            return Verdict.UNVERIFIED;
        }
        LocalDate parsed = parseSessionDate(rawPreviousCloseDate);
        return parsed != null && parsed.equals(expectedPriorSession) ? Verdict.VERIFIED : Verdict.REJECTED;
    }

    static LocalDate parseSessionDate(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number n) {
            return epochToIst(n.doubleValue()).toLocalDate();
        }
        if (raw instanceof List<?> list) {
            return fromArray(list);
        }
        if (raw instanceof String s) {
            return fromString(s.trim());
        }
        return null;
    }

    /** IST time the quote belongs to: trade time first, then the event timestamp, then now. */
    static ZonedDateTime quoteTimeIst(Double tradeEpoch, Object eventTimestamp, ZonedDateTime nowIst) {
        if (tradeEpoch != null && tradeEpoch > 0) {
            return epochToIst(tradeEpoch);
        }
        ZonedDateTime fromEvent = eventTimestampIst(eventTimestamp);
        return fromEvent != null ? fromEvent : nowIst;
    }

    static boolean sessionStarted(ZonedDateTime quoteTimeIst) {
        return !quoteTimeIst.toLocalTime().isBefore(SESSION_START);
    }

    /** Mon-Fri only; used when no holiday calendar is available. */
    static LocalDate weekdayPriorSession(ZonedDateTime quoteTimeIst) {
        LocalDate date = quoteTimeIst.toLocalDate();
        LocalDate quoteSession = sessionStarted(quoteTimeIst) && isWeekday(date)
                ? date
                : weekdayOnOrBefore(date.minusDays(1));
        return weekdayOnOrBefore(quoteSession.minusDays(1));
    }

    private static ZonedDateTime epochToIst(double epoch) {
        long millis = epoch >= EPOCH_MILLIS_THRESHOLD ? (long) epoch : (long) (epoch * 1000d);
        return Instant.ofEpochMilli(millis).atZone(IST);
    }

    private static ZonedDateTime eventTimestampIst(Object ts) {
        if (ts instanceof List<?> list && list.size() >= 3) {
            LocalDate date = fromArray(list);
            if (date == null) {
                return null;
            }
            int hour = intAt(list, 3);
            int minute = intAt(list, 4);
            int second = intAt(list, 5);
            return date.atTime(hour, minute, second).atZone(IST);
        }
        if (ts instanceof Number n) {
            return epochToIst(n.doubleValue());
        }
        if (ts instanceof String s) {
            return zonedFromString(s.trim());
        }
        return null;
    }

    private static LocalDate fromArray(List<?> list) {
        if (list.size() < 3 || !(list.get(0) instanceof Number) || !(list.get(1) instanceof Number)
                || !(list.get(2) instanceof Number)) {
            return null;
        }
        try {
            return LocalDate.of(intAt(list, 0), intAt(list, 1), intAt(list, 2));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static int intAt(List<?> list, int index) {
        return list.size() > index && list.get(index) instanceof Number n ? n.intValue() : 0;
    }

    private static LocalDate fromString(String s) {
        ZonedDateTime zoned = zonedFromString(s);
        return zoned != null ? zoned.toLocalDate() : null;
    }

    private static ZonedDateTime zonedFromString(String s) {
        if (s.isEmpty()) {
            return null;
        }
        try {
            if (s.length() == 10) {
                return LocalDate.parse(s).atStartOfDay(IST);
            }
            if (s.endsWith("Z") || s.matches(".*[+-]\\d{2}:?\\d{2}$")) {
                return OffsetDateTime.parse(s).atZoneSameInstant(IST);
            }
            return LocalDateTime.parse(s).atZone(IST);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean isWeekday(LocalDate date) {
        DayOfWeek dow = date.getDayOfWeek();
        return dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY;
    }

    private static LocalDate weekdayOnOrBefore(LocalDate start) {
        LocalDate cursor = start;
        while (!isWeekday(cursor)) {
            cursor = cursor.minusDays(1);
        }
        return cursor;
    }
}
