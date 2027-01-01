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
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.BitSet;
import java.util.Date;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

import net.openhft.affinity.Affinity;
import net.openhft.affinity.AffinityLock;
import org.HdrHistogram.Histogram;
import org.HdrHistogram.HistogramLogWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Background thread that logs completed interval histograms handed off by {@link LatencyRecorder}s,
 * so that percentile computation and I/O never run on the latency-critical recording threads.
 *
 * <p>A recording thread only asks for its window to be written; the flip that takes the interval out of the
 * recorder runs on this thread too ({@link LatencyRecorder#writeInterval}).
 */
public class StatsReporter {
    private static final Logger log = LoggerFactory.getLogger(StatsReporter.class);

    /** Either a completed histogram to write, or a request to flip a recorder's window and write that. */
    public static final class Sample {
        private final String _name;
        private final Histogram _histogram;
        private final LatencyRecorder _recorder;
        private Sample(String name, Histogram histogram, LatencyRecorder recorder) {
            _name = name;
            _histogram = histogram;
            _recorder = recorder;
        }
    }

    private static final Sample POISON = new Sample(null, null, null);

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

    /** Hand off a completed interval snapshot for asynchronous logging. */
    public void submit(String name, Histogram interval) {
        _queue.add(new Sample(name, interval, null));
    }

    /** The request a recorder passes to {@link #requestFlip}, made once so that it is not made at every window. */
    public Sample newFlipRequest(LatencyRecorder recorder) {
        return new Sample(null, null, recorder);
    }

    /** Ask the reporter thread to flip that recorder's window and write it. Called on a recording thread. */
    public void requestFlip(Sample flipRequest) {
        _queue.add(flipRequest);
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

    /**
     * A new thread inherits the affinity of its creator, which may have pinned itself to the CPU it busy-spins on
     * (as the market maker's TightLoopThread has when it creates its reporter). Move the reporter to the CPUs that are
     * not isolated, so that it does not compete with a hot thread. Linux only; does nothing elsewhere.
     */
    private static void leavePinnedCpu() {
        File isolatedFile = new File("/sys/devices/system/cpu/isolated");
        if (!isolatedFile.canRead()) return;
        try {
            BitSet cpus = (BitSet) AffinityLock.BASE_AFFINITY.clone();
            cpus.andNot(parseCpuList(Files.readString(isolatedFile.toPath())));
            if (cpus.isEmpty()) return;
            // The affinity inherited from the creator is the pin; getCpu is where the thread happens to run now.
            log.info("{} was on CPU {}, allowed CPUs {}, before leaving",
                    Thread.currentThread().getName(), Affinity.getCpu(), Affinity.getAffinity());
            Affinity.setAffinity(cpus);
            log.info("{} runs on CPUs {}", Thread.currentThread().getName(), Affinity.getAffinity());
        } catch (IOException | RuntimeException e) {
            log.warn("Cannot set the affinity of {}: {}", Thread.currentThread().getName(), e.toString());
        }
    }

    /** Parses a kernel CPU list such as {@code 2-5,7}; blank means none. */
    static BitSet parseCpuList(String list) {
        BitSet cpus = new BitSet();
        for (String part : list.trim().split(",")) {
            if (part.isEmpty()) continue;
            int dash = part.indexOf('-');
            int from = Integer.parseInt(dash < 0 ? part : part.substring(0, dash));
            int to = dash < 0 ? from : Integer.parseInt(part.substring(dash + 1));
            cpus.set(from, to + 1);
        }
        return cpus;
    }

    private void run() {
        leavePinnedCpu();
        // One header line per reporter, before any data rows, so the DATAPOINT rows load into Excel.
        _statsLogger.logHeader("name" + StatsLogger.TAB);
        try {
            for (;;) {
                Sample s = _queue.take();
                if (s == POISON) break;
                if (s._recorder == null) {
                    writeHistogram(s._name, s._histogram);
                } else {
                    try {
                        s._recorder.writeInterval();
                    } catch (RuntimeException e) {
                        log.warn("Cannot write an interval: {}", e.toString());
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (_hlogStream != null) _hlogStream.close();
        }
    }

    /** Reporter thread only. */
    void writeHistogram(String name, Histogram histogram) {
        if (histogram.getTotalCount() == 0) return; // skip an empty (e.g. boundary-aligned flush) interval
        _statsLogger.logRow(histogram, name + StatsLogger.TAB);
        if (_hlog != null) {
            try {
                histogram.setTag(name);
                _hlog.outputIntervalHistogram(histogram);
                _hlogStream.flush();
            } catch (RuntimeException e) {
                log.warn("Histogram log write failed for {}: {}", name, e.toString());
            }
        }
    }
}
