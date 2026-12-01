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

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import net.a_cappella.continuo.utils.Delayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;

import net.a_cappella.cembalo.constants.Book;
import net.a_cappella.cembalo.constants.Operation;

public class InternalTimer {
    private static final Logger log = LoggerFactory.getLogger(InternalTimer.class);

    private final long _nowFineTunedMillis;
    private final List<TimeAndMessages> _timesAndMessages;
    private ITimerEventListener _listener;

    private final Delayer<TimeAndMessages> _timeAndMessagesDelayer = new Delayer<>("TimeAndMessages",
            timeAndMessages -> {
                try {
                    fineTuneDelay(timeAndMessages._timeOfEvent);
                    _listener.onTimerEvent(timeAndMessages._msgs);
                } catch (Exception x) {
                    log.error("", x);
                }
            }, true);

    public InternalTimer(List<ScheduleEntry> schedule, String fineTuneMillis) {
        long nowSeconds = LocalTime.now().toSecondOfDay() + 1;
        int fineTuneMillisInt = 1;
        try {
            fineTuneMillisInt = Integer.parseInt(fineTuneMillis);
        } catch (NumberFormatException x) {
            // defaulting to 1
        }
        _nowFineTunedMillis = nowSeconds * 1_000 - fineTuneMillisInt;

        _timesAndMessages = getEventTimes(nowSeconds, schedule);
    }

    public void setListener(ITimerEventListener listener) {
        _listener = listener;
    }

    @VisibleForTesting
    public List<TimeAndMessages> getTimesAndMessages() {
        return _timesAndMessages;
    }

    public void start() {
        _timeAndMessagesDelayer.start();

        StartupAdjuster startupAdjuster = new StartupAdjuster();
        for (TimeAndMessages timeAndMessages : _timesAndMessages) {
            long timeOfEventMillis = timeAndMessages._timeOfEvent * 1000;
            if (_nowFineTunedMillis >= timeOfEventMillis) {
                startupAdjuster.accumulateAdjustments(timeAndMessages);
            } else {
                TimeAndMessages adjustments = startupAdjuster.getAdjustments(timeAndMessages._timeOfEvent);
                if (adjustments!=null) {
                    _timeAndMessagesDelayer.add(0, adjustments);
                }
                long delayMillis = timeOfEventMillis - _nowFineTunedMillis;
                _timeAndMessagesDelayer.add(delayMillis, timeAndMessages);
            }
        }
    }

    @VisibleForTesting
    public static List<TimeAndMessages> getEventTimes(long nowSeconds, List<ScheduleEntry> schedules) {
        log.info("schedules="+schedules);
        List<TimeAndMessages> eventTimes = new ArrayList<>();
        for (ScheduleEntry schedule : schedules) {
            schedule.getEventTimes(nowSeconds, eventTimes);
        }
        log.info("eventTimes="+eventTimes);
        return eventTimes;
    }

    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    private static final long NANOS_PER_DAY = 86_400L * NANOS_PER_SECOND;
    // fine tuning only covers the last moments before an event: never spin for longer than this
    private static final long MAX_FINE_TUNE_NANOS = NANOS_PER_SECOND;

    /**
     * Nanoseconds to busy-wait for an event at the given time of day, 0 if it is already due. The event time is in
     * seconds and may be beyond 24h when the schedule runs past midnight, so it is reduced modulo one day. The result
     * is capped: an event that is far away (wrapped clock, wrong schedule) must not keep this non-daemon thread
     * spinning forever.
     */
    static long fineTuneNanos(long expectedTimeSeconds, long nowNanosOfDay) {
        long expectedNanosOfDay = (expectedTimeSeconds * NANOS_PER_SECOND) % NANOS_PER_DAY;
        long remainingNanos = expectedNanosOfDay - nowNanosOfDay;
        // the difference is meant to be small; bring it into (-12h, +12h] across the midnight boundary
        if (remainingNanos > NANOS_PER_DAY / 2) {
            remainingNanos -= NANOS_PER_DAY;
        } else if (remainingNanos <= -NANOS_PER_DAY / 2) {
            remainingNanos += NANOS_PER_DAY;
        }
        return Math.max(0, Math.min(remainingNanos, MAX_FINE_TUNE_NANOS));
    }

    /** Busy-waits until the given time of day (see {@link #fineTuneNanos}). */
    static void fineTuneDelay(long expectedTimeSeconds) {
        long nanos = fineTuneNanos(expectedTimeSeconds, LocalTime.now().toNanoOfDay());
        if (nanos <= 0) {
            return; // already due
        }
        long deadline = System.nanoTime() + nanos;
        while (System.nanoTime() - deadline < 0) {
            Thread.onSpinWait();
        }
    }



    public static void main(String[] args) {
        InternalTimer it = new InternalTimer(
                Arrays.asList(new ListScheduleEntry[] {
                        new ListScheduleEntry("-10", Arrays.asList(
                                new TimerAction(Book.OPEN_BK, Operation.OPEN),
                                new TimerAction(Book.CLOSE_BK, Operation.OPEN)
                        )),
                        new ListScheduleEntry("-5", Arrays.asList(
                                new TimerAction(Book.OPEN_BK, Operation.CLOSE),
                                new TimerAction(Book.CONTINUOUS_BK, Operation.OPEN)
                        )),
                        new ListScheduleEntry("15", Arrays.asList(
                                new TimerAction(Book.CONTINUOUS_BK, Operation.CLOSE),
                                new TimerAction(Book.CLOSE_BK, Operation.CLOSE)
                        ))
                }),
                "20");
        it.setListener((msg) -> {
            System.out.println((LocalTime.now().toNanoOfDay() / 1_000_000)+" "+msg);
        });
        System.out.println(it._timesAndMessages);
        it.start();
    }
}
