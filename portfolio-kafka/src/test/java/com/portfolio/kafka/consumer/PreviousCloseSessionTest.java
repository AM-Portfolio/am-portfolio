package com.portfolio.kafka.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.portfolio.kafka.consumer.PreviousCloseSession.Verdict;

class PreviousCloseSessionTest {

    private static final LocalDate DEC_1 = LocalDate.of(2026, 12, 1);

    @Test
    void parseSessionDate_acceptsAllProducerShapes() {
        assertEquals(DEC_1, PreviousCloseSession.parseSessionDate("2026-12-01"));
        assertEquals(DEC_1, PreviousCloseSession.parseSessionDate("2026-12-01T00:00:00"));
        assertEquals(DEC_1, PreviousCloseSession.parseSessionDate(List.of(2026, 12, 1)));
        assertEquals(DEC_1, PreviousCloseSession.parseSessionDate(List.of(2026, 12, 1, 15, 30, 0)));
    }

    @Test
    void parseSessionDate_utcInstantOfIstMidnightIsTheIstDate() {
        assertEquals(DEC_1, PreviousCloseSession.parseSessionDate("2026-11-30T18:30:00Z"));
        assertEquals(DEC_1, PreviousCloseSession.parseSessionDate("2026-12-01T00:00:00+05:30"));
    }

    @Test
    void parseSessionDate_epochSecondsAndMillisUseIst() {
        ZonedDateTime lateIst = ZonedDateTime.of(2026, 12, 1, 23, 30, 0, 0, PreviousCloseSession.IST);
        long seconds = lateIst.toEpochSecond();
        assertEquals(DEC_1, PreviousCloseSession.parseSessionDate(seconds));
        assertEquals(DEC_1, PreviousCloseSession.parseSessionDate(lateIst.toInstant().toEpochMilli()));
    }

    @Test
    void parseSessionDate_garbageIsNull() {
        assertNull(PreviousCloseSession.parseSessionDate("not-a-date"));
        assertNull(PreviousCloseSession.parseSessionDate(""));
        assertNull(PreviousCloseSession.parseSessionDate(List.of(2026, 13, 40)));
        assertNull(PreviousCloseSession.parseSessionDate(List.of("a", "b", "c")));
    }

    @Test
    void check_verifiedUnverifiedRejected() {
        assertEquals(Verdict.VERIFIED, PreviousCloseSession.check("2026-12-01", DEC_1));
        assertEquals(Verdict.UNVERIFIED, PreviousCloseSession.check(null, DEC_1));
        assertEquals(Verdict.REJECTED, PreviousCloseSession.check("2026-11-27", DEC_1));
        assertEquals(Verdict.REJECTED, PreviousCloseSession.check("garbage", DEC_1));
    }

    @Test
    void quoteTimeIst_prefersTradeEpochThenEventTimestampThenNow() {
        ZonedDateTime now = ZonedDateTime.of(2026, 12, 5, 11, 0, 0, 0, PreviousCloseSession.IST);
        ZonedDateTime trade = ZonedDateTime.of(2026, 12, 2, 15, 27, 44, 0, PreviousCloseSession.IST);

        assertEquals(trade.toInstant(),
                PreviousCloseSession.quoteTimeIst((double) trade.toEpochSecond(), List.of(2026, 12, 4, 9, 0, 0), now)
                        .toInstant());

        ZonedDateTime fromEvent = PreviousCloseSession.quoteTimeIst(null, List.of(2026, 12, 2, 15, 27, 44, 123), now);
        assertEquals(LocalDate.of(2026, 12, 2), fromEvent.toLocalDate());
        assertEquals(15, fromEvent.getHour());

        assertEquals(now, PreviousCloseSession.quoteTimeIst(null, null, now));
    }

    @Test
    void weekdayPriorSession_handlesSessionStartAndWeekends() {
        LocalDate fri = LocalDate.of(2026, 11, 27);
        LocalDate mon = LocalDate.of(2026, 11, 30);
        LocalDate tue = DEC_1;
        LocalDate wed = LocalDate.of(2026, 12, 2);

        assertEquals(tue, PreviousCloseSession.weekdayPriorSession(ist(wed, 18, 42)));
        assertEquals(mon, PreviousCloseSession.weekdayPriorSession(ist(tue, 10, 0)));
        assertEquals(mon, PreviousCloseSession.weekdayPriorSession(ist(wed, 8, 0)));
        assertEquals(fri, PreviousCloseSession.weekdayPriorSession(ist(mon, 10, 0)));
        assertEquals(LocalDate.of(2026, 11, 26),
                PreviousCloseSession.weekdayPriorSession(ist(LocalDate.of(2026, 11, 28), 12, 0)));
    }

    private static ZonedDateTime ist(LocalDate date, int hour, int minute) {
        return date.atTime(hour, minute).atZone(PreviousCloseSession.IST);
    }
}
