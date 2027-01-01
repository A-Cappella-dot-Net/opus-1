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

package net.a_cappella.continuo.utils;

import org.HdrHistogram.Histogram;
import org.HdrHistogram.SingleWriterRecorder;

/**
 * Records one latency metric into a rolling window.
 *
 * <p>The first {@code warmup} values are discarded, then every {@code window} values the recording thread asks the
 * {@link StatsReporter} to write the interval. The reporter thread does the flip itself
 * ({@code SingleWriterRecorder.getIntervalHistogram}, which coordinates with the recording thread through a
 * WriterReaderPhaser), so the recording thread, which calls {@link #record} before it sends the message on, never
 * waits for it. The flip happens when the reporter gets to the request: a window can hold a few values more than
 * {@code window}, and the next one correspondingly fewer. The two histograms used in turn are allocated up front.
 *
 * <p><b>Threading:</b> {@link #record} must be called from a single, consistent thread (the
 * {@code SingleWriter} contract). Different {@code LatencyRecorder} instances may use different threads.
 */
public class LatencyRecorder {
    private final String _name;
    private final StatsReporter _reporter;
    private final long _warmup;
    private final long _window;
    private final long _highestTrackableValue;
    private final SingleWriterRecorder _recorder;
    private final StatsReporter.Sample _flipRequest;

    private long _count = 0; // only ever touched by the single recording thread

    private Histogram _spare; // after construction, only ever touched by the reporter thread

    public LatencyRecorder(String name, StatsReporter reporter, long warmup, long window,
                           long highestTrackableValue, int numberOfSignificantValueDigits) {
        _name = name;
        _reporter = reporter;
        _warmup = warmup;
        _window = window;
        _highestTrackableValue = highestTrackableValue;
        _recorder = new SingleWriterRecorder(highestTrackableValue, numberOfSignificantValueDigits);
        _spare = _recorder.getIntervalHistogram(); // the second histogram, still empty
        _flipRequest = reporter.newFlipRequest(this);
    }

    /** Record one sample (nanoseconds). Must be called from this recorder's single writer thread. */
    public void record(long valueNanos) {
        long n = ++_count;
        if (n <= _warmup) return; // discard warmup samples

        // Clamp into the trackable range so a rare outlier (e.g. a GC pause) can never throw or
        // trigger an inline resize on the recording thread; it still shows up at the ceiling.
        if (valueNanos < 0) valueNanos = 0;
        else if (valueNanos > _highestTrackableValue) valueNanos = _highestTrackableValue;

        _recorder.recordValue(valueNanos);

        if ((n - _warmup) % _window == 0) {
            _reporter.requestFlip(_flipRequest);
        }
    }

    /** Emit whatever has accumulated in the current (partial) window. Safe to call from any thread. */
    public void flush() {
        _reporter.requestFlip(_flipRequest);
    }

    /** Flip the accumulated interval out and write it. Called on the reporter thread only. */
    public void writeInterval() {
        Histogram interval = _recorder.getIntervalHistogram(_spare);
        _spare = interval;
        _reporter.writeHistogram(_name, interval);
    }
}
