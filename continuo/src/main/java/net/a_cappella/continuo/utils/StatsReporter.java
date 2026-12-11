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

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

import org.HdrHistogram.Histogram;
import org.HdrHistogram.HistogramLogWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Background thread that logs completed interval histograms handed off by {@link LatencyRecorder}s,
 * so that percentile computation and I/O never run on the latency-critical recording threads.
 *
 * <p>{@link #submit} is called from the recording threads (one per metric); the histogram passed in
 * is a fresh interval snapshot produced by {@code SingleWriterRecorder.getIntervalHistogram()} and is
 * never touched again by the recorder, so it can be read here without further synchronization.
 */
public class StatsReporter {
    private static final Logger log = LoggerFactory.getLogger(StatsReporter.class);

    private static final class Sample {
        private final String _name;
        private final Histogram _histogram;
        private Sample(String name, Histogram histogram) {
            _name = name;
            _histogram = histogram;
        }
    }

    private static final Sample POISON = new Sample(null, null);

    private final BlockingQueue<Sample> _queue = new LinkedBlockingQueue<>();
    private final Thread _thread;
    private final StatsLogger _statsLogger = new StatsLogger(log);
    // Complete interval histograms (HdrHistogram log format, values in nanoseconds), so any percentile, bin width or
    // merge of intervals can be computed exactly offline. Null when disabled or when the file cannot be opened.
    private final PrintStream _hlogStream;
    private final HistogramLogWriter _hlog;

    /** Reporter that also writes every interval histogram to {@code <user.dir>/logs/<threadName>-<time>.hlog}
     *  (disable with -Dstats.hlog=false). */
    public StatsReporter(String threadName) {
        this(threadName, defaultHlogFile(threadName));
    }

    /** @param hlogFile where to write the HdrHistogram interval log, or null for none */
    public StatsReporter(String threadName, File hlogFile) {
        PrintStream stream = null;
        HistogramLogWriter writer = null;
        if (hlogFile != null) {
            try {
                File dir = hlogFile.getAbsoluteFile().getParentFile();
                if (dir != null) dir.mkdirs();
                stream = new PrintStream(new FileOutputStream(hlogFile), false, StandardCharsets.UTF_8);
                writer = new HistogramLogWriter(stream);
                long now = System.currentTimeMillis();
                writer.setBaseTime(now);
                writer.outputComment("[Logged by StatsReporter " + threadName + "; histogram values are nanoseconds]");
                writer.outputLogFormatVersion();
                writer.outputStartTime(now);
                writer.outputLegend();
                stream.flush();
                log.info("Writing histogram log {}", hlogFile);
            } catch (IOException | RuntimeException e) {
                log.warn("Cannot write histogram log {}: {}", hlogFile, e.toString());
                if (stream != null) stream.close();
                stream = null;
                writer = null;
            }
        }
        _hlogStream = stream;
        _hlog = writer;
        _thread = new Thread(this::run, threadName);
        _thread.setDaemon(true);
        _thread.start();
    }

    private static File defaultHlogFile(String threadName) {
        if (!Boolean.parseBoolean(System.getProperty("stats.hlog", "true"))) return null;
        String time = new SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date());
        return new File(System.getProperty("user.dir") + File.separator + "logs", threadName + "-" + time + ".hlog");
    }

    /** Hand off a completed interval snapshot for asynchronous logging. Called on a recording thread. */
    public void submit(String name, Histogram interval) {
        _queue.add(new Sample(name, interval));
    }

    /** Signal the reporter to drain everything already submitted, then wait (briefly) for it to exit. */
    public void stop() {
        _queue.add(POISON);
        try {
            _thread.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void run() {
        // One header line per reporter, before any data rows, so the DATAPOINT rows load into Excel.
        _statsLogger.logHeader("name" + StatsLogger.TAB);
        try {
            for (;;) {
                Sample s = _queue.take();
                if (s == POISON) break;
                logSample(s);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (_hlogStream != null) _hlogStream.close();
        }
    }

    private void logSample(Sample s) {
        if (s._histogram.getTotalCount() == 0) return; // skip an empty (e.g. boundary-aligned flush) interval
        _statsLogger.logRow(s._histogram, s._name + StatsLogger.TAB);
        if (_hlog != null) {
            try {
                s._histogram.setTag(s._name);
                _hlog.outputIntervalHistogram(s._histogram);
                _hlogStream.flush();
            } catch (RuntimeException e) {
                log.warn("Histogram log write failed for {}: {}", s._name, e.toString());
            }
        }
    }
}
