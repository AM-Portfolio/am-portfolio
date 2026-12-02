package com.portfolio.marketdata.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.LocalTime;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.portfolio.marketdata.client.MarketCalendarClient;
import com.portfolio.marketdata.model.calendar.MarketCalendarStatus;
import com.portfolio.marketdata.model.calendar.MarketSessionTiming;

import reactor.core.publisher.Mono;

@ExtendWith(MockitoExtension.class)
class DefaultCashSessionClockTest {

    @Mock
    private MarketCalendarClient calendarClient;

    private DefaultCashSessionClock clock;

    @BeforeEach
    void setUp() {
        clock = new DefaultCashSessionClock(calendarClient);
    }

    @Test
    void openStatus_isCashOpen() {
        when(calendarClient.getStatus("NSE")).thenReturn(Mono.just(MarketCalendarStatus.builder()
                .exchange("NSE")
                .open(true)
                .reason("OPEN")
                .sessionStart(LocalTime.of(9, 15))
                .sessionEnd(LocalTime.of(15, 30))
                .build()));

        assertTrue(clock.isCashOpen());
        assertEquals("OPEN", clock.reason());
        assertEquals(LocalDate.now(java.time.ZoneId.of("Asia/Kolkata")), clock.sessionDate());
    }

    @Test
    void weekend_failUsesClosed() {
        when(calendarClient.getStatus("NSE")).thenReturn(Mono.just(MarketCalendarStatus.builder()
                .open(false)
                .reason("WEEKEND")
                .build()));
        when(calendarClient.getTimings(eq("NSE"), any(LocalDate.class)))
                .thenAnswer(inv -> {
                    LocalDate d = inv.getArgument(1);
                    boolean open = d.getDayOfWeek().getValue() < 6;
                    return Mono.just(MarketSessionTiming.builder().date(d).open(open).build());
                });

        assertFalse(clock.isCashOpen());
        assertEquals("WEEKEND", clock.reason());
        LocalDate session = clock.sessionDate();
        assertTrue(session.getDayOfWeek().getValue() < 6);
    }

    private static final java.time.ZoneId IST = java.time.ZoneId.of("Asia/Kolkata");

    private void stubTimings(LocalDate... holidays) {
        java.util.Set<LocalDate> closed = java.util.Set.of(holidays);
        when(calendarClient.getTimings(eq("NSE"), any(LocalDate.class))).thenAnswer(inv -> {
            LocalDate d = inv.getArgument(1);
            boolean open = d.getDayOfWeek().getValue() < 6 && !closed.contains(d);
            return Mono.just(MarketSessionTiming.builder().date(d).open(open).build());
        });
    }

    private static java.time.ZonedDateTime ist(int month, int day, int hour, int minute) {
        return LocalDate.of(2026, month, day).atTime(hour, minute).atZone(IST);
    }

    @Test
    void priorSessionDateAt_afterCloseSameDay_isPreviousTradingDay() {
        stubTimings();
        assertEquals(LocalDate.of(2026, 12, 1), clock.priorSessionDateAt(ist(12, 2, 18, 42)));
    }

    @Test
    void priorSessionDateAt_beforeOpen_belongsToPreviousSession() {
        stubTimings();
        assertEquals(LocalDate.of(2026, 11, 30), clock.priorSessionDateAt(ist(12, 2, 8, 0)));
    }

    @Test
    void priorSessionDateAt_mondayLive_skipsWeekend() {
        stubTimings();
        assertEquals(LocalDate.of(2026, 11, 27), clock.priorSessionDateAt(ist(11, 30, 10, 0)));
    }

    @Test
    void priorSessionDateAt_skipsExchangeHoliday() {
        stubTimings(LocalDate.of(2026, 11, 27));
        assertEquals(LocalDate.of(2026, 11, 26), clock.priorSessionDateAt(ist(11, 30, 10, 0)));
    }

    @Test
    void priorSessionDateAt_saturday_priorIsThursday() {
        stubTimings();
        assertEquals(LocalDate.of(2026, 11, 26), clock.priorSessionDateAt(ist(11, 28, 12, 0)));
    }

    @Test
    void priorSessionDateAt_utcInstantIsConvertedToIst() {
        stubTimings();
        java.time.ZonedDateTime utcLate = java.time.ZonedDateTime.of(2026, 12, 2, 20, 0, 0, 0, java.time.ZoneOffset.UTC);
        assertEquals(LocalDate.of(2026, 12, 1), clock.priorSessionDateAt(utcLate));
    }

    @Test
    void calendarError_failClosed() {
        when(calendarClient.getStatus(anyString())).thenReturn(Mono.error(new RuntimeException("timeout")));

        assertFalse(clock.isCashOpen());
        assertEquals("CALENDAR_UNAVAILABLE", clock.reason());
    }
}
