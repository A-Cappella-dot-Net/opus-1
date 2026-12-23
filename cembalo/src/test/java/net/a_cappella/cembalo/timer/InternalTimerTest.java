/*
 * Copyright (c) 2026. Vladimir Ivanov
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.a_cappella.cembalo.timer;

import static net.a_cappella.cembalo.constants.Book.CLOSE_BK;
import static net.a_cappella.cembalo.constants.Book.CONTINUOUS_BK;
import static net.a_cappella.cembalo.constants.Book.OPEN_BK;
import static net.a_cappella.cembalo.constants.Operation.ALL;
import static net.a_cappella.cembalo.constants.Operation.AUCTION;
import static net.a_cappella.cembalo.constants.Operation.CLOSE;
import static net.a_cappella.cembalo.constants.Operation.IMBALANCE;
import static net.a_cappella.cembalo.constants.Operation.MATCHING;
import static net.a_cappella.cembalo.constants.Operation.NON_MATCHING;
import static net.a_cappella.cembalo.constants.Operation.ONLY_NEW;
import static net.a_cappella.cembalo.constants.Operation.OPEN;
//import static org.junit.Assert.assertEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.a_cappella.cembalo.constants.Book;
import net.a_cappella.cembalo.message.TimerMsgs;

public class InternalTimerTest {
    private static final Logger log = LoggerFactory.getLogger(InternalTimerTest.class);

    @BeforeEach
    public void setUp(TestInfo testInfo) {
        log.info("--------------------------------------------- "+testInfo.getDisplayName());
    }

    @AfterEach
    public void tearDown(TestInfo testInfo) {
        log.info("============================================= "+testInfo.getDisplayName());
    }

    @Test
    public void translationAndDelayedStartupTest() {
        List<TimeAndMessages> actualTimesAndMessages = InternalTimer.getEventTimes(6,
                Arrays.asList(new ScheduleEntry[] {
                        new ListScheduleEntry("5", Arrays.asList(
                                new TimerAction(OPEN_BK, OPEN),
                                new TimerAction(OPEN_BK, ALL),
                                new TimerAction(CLOSE_BK, OPEN),
                                new TimerAction(CLOSE_BK, ALL),
                                new TimerAction(CONTINUOUS_BK, OPEN),
                                new TimerAction(CONTINUOUS_BK, NON_MATCHING)
                        )),
                        new RepeatScheduleEntry("10", 1,
                                new RepeatTimerAction(OPEN_BK, IMBALANCE, 3),
                                new SlotTimerAction(OPEN_BK, ONLY_NEW, 2)
                        ),
                        new ListScheduleEntry("10", Arrays.asList(
                                new TimerAction(OPEN_BK, AUCTION),
                                new TimerAction(OPEN_BK, CLOSE),
                                new TimerAction(CONTINUOUS_BK, MATCHING)
                        )),
                        new RepeatScheduleEntry("15", 1,
                                new RepeatTimerAction(Book.CLOSE_BK, IMBALANCE, 3),
                                new SlotTimerAction(CLOSE_BK, ONLY_NEW, 1)
                        ),
                        new ListScheduleEntry("15", Arrays.asList(
                                new TimerAction(CONTINUOUS_BK, CLOSE),
                                new TimerAction(CLOSE_BK, AUCTION),
                                new TimerAction(CLOSE_BK, CLOSE)
                        ))
                })
        );
        log.info(""+actualTimesAndMessages);
        List<TimeAndMessages> expectedTimesAndMessages = Arrays.asList(new TimeAndMessages[] {
                new TimeAndMessages(11, new TimerMsgs().add(OPEN_BK, OPEN).add(OPEN_BK, ALL).add(CLOSE_BK, OPEN).add(CLOSE_BK, ALL).add(CONTINUOUS_BK, OPEN).add(CONTINUOUS_BK, NON_MATCHING)),
                new TimeAndMessages(13, new TimerMsgs().add(OPEN_BK, IMBALANCE)),
                new TimeAndMessages(14, new TimerMsgs().add(OPEN_BK, IMBALANCE).add(OPEN_BK, ONLY_NEW)),
                new TimeAndMessages(15, new TimerMsgs().add(OPEN_BK, IMBALANCE)),
                new TimeAndMessages(16, new TimerMsgs().add(OPEN_BK, AUCTION).add(OPEN_BK, CLOSE).add(CONTINUOUS_BK, MATCHING)),
                new TimeAndMessages(18, new TimerMsgs().add(CLOSE_BK, IMBALANCE)),
                new TimeAndMessages(19, new TimerMsgs().add(CLOSE_BK, IMBALANCE)),
                new TimeAndMessages(20, new TimerMsgs().add(CLOSE_BK, IMBALANCE).add(CLOSE_BK, ONLY_NEW)),
                new TimeAndMessages(21, new TimerMsgs().add(CONTINUOUS_BK, CLOSE).add(CLOSE_BK, AUCTION).add(CLOSE_BK, CLOSE)),
        });
        assertEquals(expectedTimesAndMessages.toString(), actualTimesAndMessages.toString());

        List<TimeAndMessages> actualTimesAndMessages1 = start(12, actualTimesAndMessages);
        log.info(""+actualTimesAndMessages1);
        List<TimeAndMessages> expectedTimesAndMessages1 = Arrays.asList(new TimeAndMessages[] {
                new TimeAndMessages(12, new TimerMsgs().add(OPEN_BK, OPEN).add(OPEN_BK, ALL).add(CLOSE_BK, OPEN).add(CLOSE_BK, ALL).add(CONTINUOUS_BK, OPEN).add(CONTINUOUS_BK, NON_MATCHING)),
                new TimeAndMessages(13, new TimerMsgs().add(OPEN_BK, IMBALANCE)),
                new TimeAndMessages(14, new TimerMsgs().add(OPEN_BK, IMBALANCE).add(OPEN_BK, ONLY_NEW)),
                new TimeAndMessages(15, new TimerMsgs().add(OPEN_BK, IMBALANCE)),
                new TimeAndMessages(16, new TimerMsgs().add(OPEN_BK, AUCTION).add(OPEN_BK, CLOSE).add(CONTINUOUS_BK, MATCHING)),
                new TimeAndMessages(18, new TimerMsgs().add(CLOSE_BK, IMBALANCE)),
                new TimeAndMessages(19, new TimerMsgs().add(CLOSE_BK, IMBALANCE)),
                new TimeAndMessages(20, new TimerMsgs().add(CLOSE_BK, IMBALANCE).add(CLOSE_BK, ONLY_NEW)),
                new TimeAndMessages(21, new TimerMsgs().add(CONTINUOUS_BK, CLOSE).add(CLOSE_BK, AUCTION).add(CLOSE_BK, CLOSE)),
        });
        assertEquals(expectedTimesAndMessages1.toString(), actualTimesAndMessages1.toString());

        List<TimeAndMessages> actualTimesAndMessages2 = start(13, actualTimesAndMessages);
        log.info(""+actualTimesAndMessages2);
        List<TimeAndMessages> expectedTimesAndMessages2 = Arrays.asList(new TimeAndMessages[] {
                new TimeAndMessages(13, new TimerMsgs().add(OPEN_BK, OPEN).add(OPEN_BK, ALL).add(CLOSE_BK, OPEN).add(CLOSE_BK, ALL).add(CONTINUOUS_BK, OPEN).add(CONTINUOUS_BK, NON_MATCHING)),
                new TimeAndMessages(14, new TimerMsgs().add(OPEN_BK, IMBALANCE).add(OPEN_BK, ONLY_NEW)),
                new TimeAndMessages(15, new TimerMsgs().add(OPEN_BK, IMBALANCE)),
                new TimeAndMessages(16, new TimerMsgs().add(OPEN_BK, AUCTION).add(OPEN_BK, CLOSE).add(CONTINUOUS_BK, MATCHING)),
                new TimeAndMessages(18, new TimerMsgs().add(CLOSE_BK, IMBALANCE)),
                new TimeAndMessages(19, new TimerMsgs().add(CLOSE_BK, IMBALANCE)),
                new TimeAndMessages(20, new TimerMsgs().add(CLOSE_BK, IMBALANCE).add(CLOSE_BK, ONLY_NEW)),
                new TimeAndMessages(21, new TimerMsgs().add(CONTINUOUS_BK, CLOSE).add(CLOSE_BK, AUCTION).add(CLOSE_BK, CLOSE)),
        });
        assertEquals(expectedTimesAndMessages2.toString(), actualTimesAndMessages2.toString());

        List<TimeAndMessages> actualTimesAndMessages3 = start(14, actualTimesAndMessages);
        log.info(""+actualTimesAndMessages3);
        List<TimeAndMessages> expectedTimesAndMessages3 = Arrays.asList(new TimeAndMessages[] {
                new TimeAndMessages(14, new TimerMsgs().add(OPEN_BK, OPEN).add(OPEN_BK, ALL).add(CLOSE_BK, OPEN).add(CLOSE_BK, ALL).add(CONTINUOUS_BK, OPEN).add(CONTINUOUS_BK, NON_MATCHING).add(OPEN_BK, ONLY_NEW)),
                new TimeAndMessages(15, new TimerMsgs().add(OPEN_BK, IMBALANCE)),
                new TimeAndMessages(16, new TimerMsgs().add(OPEN_BK, AUCTION).add(OPEN_BK, CLOSE).add(CONTINUOUS_BK, MATCHING)),
                new TimeAndMessages(18, new TimerMsgs().add(CLOSE_BK, IMBALANCE)),
                new TimeAndMessages(19, new TimerMsgs().add(CLOSE_BK, IMBALANCE)),
                new TimeAndMessages(20, new TimerMsgs().add(CLOSE_BK, IMBALANCE).add(CLOSE_BK, ONLY_NEW)),
                new TimeAndMessages(21, new TimerMsgs().add(CONTINUOUS_BK, CLOSE).add(CLOSE_BK, AUCTION).add(CLOSE_BK, CLOSE)),
        });
        assertEquals(expectedTimesAndMessages3.toString(), actualTimesAndMessages3.toString());

        List<TimeAndMessages> actualTimesAndMessages4 = start(15, actualTimesAndMessages);
        log.info(""+actualTimesAndMessages4);
        List<TimeAndMessages> expectedTimesAndMessages4 = Arrays.asList(new TimeAndMessages[] {
                new TimeAndMessages(15, new TimerMsgs().add(OPEN_BK, OPEN).add(OPEN_BK, ALL).add(CLOSE_BK, OPEN).add(CLOSE_BK, ALL).add(CONTINUOUS_BK, OPEN).add(CONTINUOUS_BK, NON_MATCHING).add(OPEN_BK, ONLY_NEW)),
                new TimeAndMessages(16, new TimerMsgs().add(OPEN_BK, AUCTION).add(OPEN_BK, CLOSE).add(CONTINUOUS_BK, MATCHING)),
                new TimeAndMessages(18, new TimerMsgs().add(CLOSE_BK, IMBALANCE)),
                new TimeAndMessages(19, new TimerMsgs().add(CLOSE_BK, IMBALANCE)),
                new TimeAndMessages(20, new TimerMsgs().add(CLOSE_BK, IMBALANCE).add(CLOSE_BK, ONLY_NEW)),
                new TimeAndMessages(21, new TimerMsgs().add(CONTINUOUS_BK, CLOSE).add(CLOSE_BK, AUCTION).add(CLOSE_BK, CLOSE)),
        });
        assertEquals(expectedTimesAndMessages4.toString(), actualTimesAndMessages4.toString());

        List<TimeAndMessages> actualTimesAndMessages5 = start(16, actualTimesAndMessages);
        log.info(""+actualTimesAndMessages5);
        List<TimeAndMessages> expectedTimesAndMessages5 = Arrays.asList(new TimeAndMessages[] {
                new TimeAndMessages(16, new TimerMsgs().add(CLOSE_BK, OPEN).add(CLOSE_BK, ALL).add(CONTINUOUS_BK, OPEN).add(CONTINUOUS_BK, NON_MATCHING).add(CONTINUOUS_BK, MATCHING)),
                new TimeAndMessages(18, new TimerMsgs().add(CLOSE_BK, IMBALANCE)),
                new TimeAndMessages(19, new TimerMsgs().add(CLOSE_BK, IMBALANCE)),
                new TimeAndMessages(20, new TimerMsgs().add(CLOSE_BK, IMBALANCE).add(CLOSE_BK, ONLY_NEW)),
                new TimeAndMessages(21, new TimerMsgs().add(CONTINUOUS_BK, CLOSE).add(CLOSE_BK, AUCTION).add(CLOSE_BK, CLOSE)),
        });
        assertEquals(expectedTimesAndMessages5.toString(), actualTimesAndMessages5.toString());

        List<TimeAndMessages> actualTimesAndMessages6 = start(17, actualTimesAndMessages);
        log.info(""+actualTimesAndMessages6);
        List<TimeAndMessages> expectedTimesAndMessages6 = Arrays.asList(new TimeAndMessages[] {
                new TimeAndMessages(17, new TimerMsgs().add(CLOSE_BK, OPEN).add(CLOSE_BK, ALL).add(CONTINUOUS_BK, OPEN).add(CONTINUOUS_BK, NON_MATCHING).add(CONTINUOUS_BK, MATCHING)),
                new TimeAndMessages(18, new TimerMsgs().add(CLOSE_BK, IMBALANCE)),
                new TimeAndMessages(19, new TimerMsgs().add(CLOSE_BK, IMBALANCE)),
                new TimeAndMessages(20, new TimerMsgs().add(CLOSE_BK, IMBALANCE).add(CLOSE_BK, ONLY_NEW)),
                new TimeAndMessages(21, new TimerMsgs().add(CONTINUOUS_BK, CLOSE).add(CLOSE_BK, AUCTION).add(CLOSE_BK, CLOSE)),
        });
        assertEquals(expectedTimesAndMessages6.toString(), actualTimesAndMessages6.toString());

        List<TimeAndMessages> actualTimesAndMessages7 = start(18, actualTimesAndMessages);
        log.info(""+actualTimesAndMessages7);
        List<TimeAndMessages> expectedTimesAndMessages7 = Arrays.asList(new TimeAndMessages[] {
                new TimeAndMessages(18, new TimerMsgs().add(CLOSE_BK, OPEN).add(CLOSE_BK, ALL).add(CONTINUOUS_BK, OPEN).add(CONTINUOUS_BK, NON_MATCHING).add(CONTINUOUS_BK, MATCHING)),
                new TimeAndMessages(19, new TimerMsgs().add(CLOSE_BK, IMBALANCE)),
                new TimeAndMessages(20, new TimerMsgs().add(CLOSE_BK, IMBALANCE).add(CLOSE_BK, ONLY_NEW)),
                new TimeAndMessages(21, new TimerMsgs().add(CONTINUOUS_BK, CLOSE).add(CLOSE_BK, AUCTION).add(CLOSE_BK, CLOSE)),
        });
        assertEquals(expectedTimesAndMessages7.toString(), actualTimesAndMessages7.toString());

        List<TimeAndMessages> actualTimesAndMessages8 = start(19, actualTimesAndMessages);
        log.info(""+actualTimesAndMessages8);
        List<TimeAndMessages> expectedTimesAndMessages8 = Arrays.asList(new TimeAndMessages[] {
                new TimeAndMessages(19, new TimerMsgs().add(CLOSE_BK, OPEN).add(CLOSE_BK, ALL).add(CONTINUOUS_BK, OPEN).add(CONTINUOUS_BK, NON_MATCHING).add(CONTINUOUS_BK, MATCHING)),
                new TimeAndMessages(20, new TimerMsgs().add(CLOSE_BK, IMBALANCE).add(CLOSE_BK, ONLY_NEW)),
                new TimeAndMessages(21, new TimerMsgs().add(CONTINUOUS_BK, CLOSE).add(CLOSE_BK, AUCTION).add(CLOSE_BK, CLOSE)),
        });
        assertEquals(expectedTimesAndMessages8.toString(), actualTimesAndMessages8.toString());

        List<TimeAndMessages> actualTimesAndMessages9 = start(20, actualTimesAndMessages);
        log.info(""+actualTimesAndMessages9);
        List<TimeAndMessages> expectedTimesAndMessages9 = Arrays.asList(new TimeAndMessages[] {
                new TimeAndMessages(20, new TimerMsgs().add(CLOSE_BK, OPEN).add(CLOSE_BK, ALL).add(CONTINUOUS_BK, OPEN).add(CONTINUOUS_BK, NON_MATCHING).add(CONTINUOUS_BK, MATCHING).add(CLOSE_BK, ONLY_NEW)),
                new TimeAndMessages(21, new TimerMsgs().add(CONTINUOUS_BK, CLOSE).add(CLOSE_BK, AUCTION).add(CLOSE_BK, CLOSE)),
        });
        assertEquals(expectedTimesAndMessages9.toString(), actualTimesAndMessages9.toString());

        List<TimeAndMessages> actualTimesAndMessages0 = start(21, actualTimesAndMessages);
        log.info(""+actualTimesAndMessages0);
        List<TimeAndMessages> expectedTimesAndMessages0 = Collections.emptyList();
        assertEquals(expectedTimesAndMessages0.toString(), actualTimesAndMessages0.toString());
    }





    private static final long SECOND = 1_000_000_000L;

    private static long secondsOfDay(int h, int m, int s) {
        return h * 3600L + m * 60L + s;
    }

    @Test
    public void fineTuneNanosTest() {
        long now = secondsOfDay(10, 0, 0) * SECOND;

        // event a few milliseconds ahead: spin exactly that long
        assertEquals(5_000_000L, InternalTimer.fineTuneNanos(secondsOfDay(10, 0, 0), now - 5_000_000L));
        // event already due: no spinning
        assertEquals(0L, InternalTimer.fineTuneNanos(secondsOfDay(10, 0, 0), now));
        assertEquals(0L, InternalTimer.fineTuneNanos(secondsOfDay(9, 59, 0), now));
        // event far ahead: capped, never more than 1s
        assertEquals(SECOND, InternalTimer.fineTuneNanos(secondsOfDay(10, 0, 20), now));
        assertEquals(SECOND, InternalTimer.fineTuneNanos(secondsOfDay(18, 0, 0), now));
    }

    @Test
    public void fineTuneNanosPastMidnightTest() {
        // The d4z failure: the exchange started at 21:49, the close auction was scheduled 4h later, i.e. at second
        // 92960 of "the day" (01:49:20 the next day). With the clock already past midnight the old loop compared
        // nanoOfDay against 92960e9 and never finished.
        long closeAuction = secondsOfDay(21, 49, 20) + 4 * 3600;
        assertEquals(secondsOfDay(25, 49, 20), closeAuction);

        long now = secondsOfDay(1, 49, 20) * SECOND - 2_000_000L; // 2 ms before the event, after midnight
        assertEquals(2_000_000L, InternalTimer.fineTuneNanos(closeAuction, now));
        assertEquals(0L, InternalTimer.fineTuneNanos(closeAuction, secondsOfDay(1, 49, 21) * SECOND));
        assertEquals(SECOND, InternalTimer.fineTuneNanos(closeAuction, secondsOfDay(1, 49, 0) * SECOND));

        // event just after midnight, clock still just before it
        assertEquals(3_000_000L, InternalTimer.fineTuneNanos(24 * 3600, 24 * 3600 * SECOND - 3_000_000L));
        assertEquals(3_000_000L, InternalTimer.fineTuneNanos(0, 24 * 3600 * SECOND - 3_000_000L));
        // event just before midnight, clock already after it: already due
        assertEquals(0L, InternalTimer.fineTuneNanos(24 * 3600 - 1, 1_000_000L));
    }

    @Test
    public void fineTuneDelayReturnsTest() {
        long nowSeconds = java.time.LocalTime.now().toSecondOfDay();
        // None of these may hang. Before the fix an event beyond 24h of day (or far away) never finished.
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            InternalTimer.fineTuneDelay(nowSeconds - 10);          // in the past
            InternalTimer.fineTuneDelay(nowSeconds + 86_400 + 60); // a minute ahead, beyond 24h
            InternalTimer.fineTuneDelay(nowSeconds + 3600);        // an hour ahead: capped
        });
    }

    @Test
    public void fineTuneDelayWaitsForEventTest() throws InterruptedException {
        // an event at the next whole second, 50 to 500 ms ahead: waits for it (well below the 1s cap)
        long t0;
        long nowNanos;
        long expectedWaitNanos;
        while (true) {
            t0 = System.nanoTime(); // before reading the clock, so that a stall cannot shorten the measured wait
            nowNanos = java.time.LocalTime.now().toNanoOfDay();
            expectedWaitNanos = SECOND - nowNanos % SECOND;
            if (expectedWaitNanos >= 50_000_000L && expectedWaitNanos <= 500_000_000L) break;
            Thread.sleep(10);
        }
        long eventSeconds = nowNanos / SECOND + 1; // 86400 just before midnight: fineTuneDelay wraps it
        InternalTimer.fineTuneDelay(eventSeconds);
        long waited = System.nanoTime() - t0;
        // never earlier than the event, and not much later (generous upper bound for slow CI machines)
        org.junit.jupiter.api.Assertions.assertTrue(waited >= expectedWaitNanos - 5_000_000L,
                "waited " + waited + "ns, expected about " + expectedWaitNanos);
        org.junit.jupiter.api.Assertions.assertTrue(waited < expectedWaitNanos + 500_000_000L,
                "waited " + waited + "ns, expected about " + expectedWaitNanos);
    }

    private List<TimeAndMessages> start(long startAt, List<TimeAndMessages> timesAndMessages) {
        List<TimeAndMessages> result = new ArrayList<>();
        StartupAdjuster startupAdjuster = new StartupAdjuster();
        for (int i=0; i<timesAndMessages.size(); i++) {
            TimeAndMessages timeAndMessages = timesAndMessages.get(i);
            if (timeAndMessages._timeOfEvent <= startAt) {
                startupAdjuster.accumulateAdjustments(timeAndMessages);
            } else {
                TimeAndMessages adjustments = startupAdjuster.getAdjustments(startAt);
                if (adjustments!=null) result.add(adjustments);
                result.add(timeAndMessages);
            }
        }
        return result;
    }
}
