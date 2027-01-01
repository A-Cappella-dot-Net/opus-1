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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import org.HdrHistogram.EncodableHistogram;
import org.HdrHistogram.Histogram;
import org.HdrHistogram.HistogramLogReader;
import org.junit.jupiter.api.Test;

public class StatsReporterTest {
    private static final String[] TAGS = {"d10", "d21", "d32"};
    private static final int INTERVALS = 5;
    private static final int SAMPLES = 1000;

    /** Synthetic latencies in nanoseconds: log-normal bodies, and for d21 a second mode 8 us higher in 25% of the samples. */
    private static long sample(Random rnd, String tag) {
        double medianUs = tag.equals("d10") ? 1.2 : tag.equals("d21") ? 8.0 : 6.3;
        double us = medianUs * Math.exp(0.25 * rnd.nextGaussian());
        if (tag.equals("d21") && rnd.nextInt(4) == 0) us += 8.0;
        return Math.max(1, Math.round(us * 1000.0));
    }

    @Test
    public void writesEveryIntervalHistogramToTheHdrHistogramLog() throws Exception {
        // also serves as the sample input of tools/hlog-report.py in the opus-1-results repository (build/hlog-sample/lh/sample.hlog)
        File dir = new File("build/hlog-sample/lh");
        assertTrue(dir.isDirectory() || dir.mkdirs());
        File file = new File(dir, "sample.hlog");

        StatsReporter reporter = new StatsReporter("TestStatsReporter", file);
        Random rnd = new Random(42);
        long start = System.currentTimeMillis();
        Map<String, Long> maxByTag = new HashMap<>();
        for (int i = 0; i < INTERVALS; i++) {
            for (String tag : TAGS) {
                Histogram h = new Histogram(3_600_000_000_000L, 3);
                h.setStartTimeStamp(start + i * 480_000L);
                h.setEndTimeStamp(start + (i + 1) * 480_000L);
                for (int k = 0; k < SAMPLES; k++) {
                    h.recordValue(sample(rnd, tag));
                }
                maxByTag.merge(tag, h.getMaxValue(), Math::max);
                reporter.submit(tag, h);
            }
        }
        // an empty interval is not written, as for the DATAPOINT rows
        reporter.submit("d10", new Histogram(3_600_000_000_000L, 3));
        reporter.stop();

        HistogramLogReader reader = new HistogramLogReader(file);
        Map<String, Integer> intervals = new HashMap<>();
        Map<String, Long> maxRead = new HashMap<>();
        while (reader.hasNext()) {
            EncodableHistogram eh = reader.nextIntervalHistogram();
            if (eh == null) break;
            Histogram h = (Histogram) eh;
            assertEquals(SAMPLES, h.getTotalCount());
            intervals.merge(h.getTag(), 1, Integer::sum);
            maxRead.merge(h.getTag(), h.getMaxValue(), Math::max);
        }
        reader.close();

        for (String tag : TAGS) {
            assertEquals(INTERVALS, intervals.get(tag), "intervals of " + tag);
            // HdrHistogram keeps the value to 3 significant digits
            double expected = maxByTag.get(tag);
            assertEquals(expected, maxRead.get(tag), expected * 0.001, "max of " + tag);
        }
    }

    @Test
    public void reusedHistogramsDoNotCarryOverSamples() throws Exception {
        File dir = new File("build/recycle");
        assertTrue(dir.isDirectory() || dir.mkdirs());
        File hlog = new File(dir, "recycle-test.hlog");
        StatsReporter reporter = new StatsReporter("TestStatsReporterRecycle", hlog);
        LatencyRecorder recorder = new LatencyRecorder("d21", reporter, 0, 2, 200_000_000L, 3);

        int windows = 6;
        for (int w = 1; w <= windows; w++) {
            recorder.record(1_000);
            recorder.record(100_000 + w * 1_000_000L); // a different maximum in every window
            awaitIntervals(hlog, w); // the reporter must have flipped this window before the next one starts
        }
        reporter.stop();

        HistogramLogReader reader = new HistogramLogReader(hlog);
        for (int w = 1; w <= windows; w++) {
            Histogram h = (Histogram) reader.nextIntervalHistogram();
            assertEquals(2, h.getTotalCount(), "count of window " + w);
            double max = 100_000 + w * 1_000_000L;
            assertEquals(max, h.getMaxValue(), max * 0.001, "max of window " + w);
        }
        reader.close();
    }

    /** Waits until the histogram log holds that many intervals. */
    private static void awaitIntervals(File hlog, int intervals) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (Files.readAllLines(hlog.toPath()).stream().filter(l -> l.startsWith("Tag=")).count() < intervals) {
            assertTrue(System.nanoTime() < deadline, "interval " + intervals + " was not written");
            Thread.sleep(1);
        }
    }

    @Test
    public void parsesKernelCpuLists() {
        assertEquals("{2, 3, 4, 5, 7}", StatsReporter.parseCpuList("2-5,7\n").toString());
        assertEquals("{}", StatsReporter.parseCpuList("\n").toString());
    }

    @Test
    public void worksWithoutAHistogramLog() {
        StatsReporter reporter = new StatsReporter("TestStatsReporterNoLog", null);
        Histogram h = new Histogram(3_600_000_000_000L, 3);
        h.recordValue(1234);
        reporter.submit("d10", h);
        reporter.stop();
    }
}
