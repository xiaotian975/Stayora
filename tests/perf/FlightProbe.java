package com.stayora.perf;

import java.nio.file.Paths;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedThread;
import jdk.jfr.consumer.RecordingFile;

/** Opt-in diagnostic recorder. Uses a whitelist so environment variables and credentials are not recorded. */
public final class FlightProbe {
    private static Recording recording;
    private static final Set<String> EVENTS = new HashSet<>(Arrays.asList("jdk.ExecutionSample", "jdk.NativeMethodSample",
            "jdk.SocketRead", "jdk.SocketWrite", "jdk.ThreadPark", "jdk.JavaMonitorEnter", "jdk.ThreadSleep", "jdk.ExceptionStatistics"));

    public static void premain(String destination) throws Exception {
        recording = new Recording();
        recording.setName("stayora-diagnostic");
        recording.setMaxSize(64L * 1024 * 1024);
        recording.setMaxAge(Duration.ofMinutes(5));
        recording.setDestination(Paths.get(destination));
        recording.setDumpOnExit(true);
        for (String event : Arrays.asList("jdk.ExecutionSample", "jdk.NativeMethodSample")) {
            recording.enable(event).withPeriod(Duration.ofMillis(20)).withStackTrace();
        }
        for (String event : Arrays.asList("jdk.SocketRead", "jdk.SocketWrite", "jdk.ThreadPark", "jdk.JavaMonitorEnter", "jdk.ThreadSleep")) {
            recording.enable(event).withThreshold(Duration.ofMillis(10)).withStackTrace();
        }
        recording.enable("jdk.ExceptionStatistics").withPeriod(Duration.ofSeconds(1));
        recording.disable("jdk.InitialEnvironmentVariable");
        recording.disable("jdk.InitialSystemProperty");
        recording.disable("jdk.SystemProcess");
        recording.start();
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && "--exercise".equals(args[0])) {
            long end = System.nanoTime() + Duration.ofSeconds(3).toNanos();
            long value = 0;
            while (System.nanoTime() < end) {
                for (int index = 0; index < 100000; index++) { value = value * 31 + index; }
            }
            Thread.sleep(100);
            System.out.println("EXERCISE " + value);
            return;
        }
        boolean check = args.length == 2 && "--check".equals(args[0]);
        if (!check && (args.length != 4 || !"--read".equals(args[0]))) { throw new IllegalArgumentException("Use --check file or --read file startEpochMs endEpochMs"); }
        long start = check ? Long.MIN_VALUE : Long.parseLong(args[2]);
        long end = check ? Long.MAX_VALUE : Long.parseLong(args[3]);
        int seen = 0;
        try (RecordingFile file = new RecordingFile(Paths.get(args[1]))) {
            while (file.hasMoreEvents()) {
                RecordedEvent event = file.readEvent();
                String type = event.getEventType().getName();
                if (!EVENTS.contains(type)) { throw new IllegalStateException("Unexpected event outside diagnostic whitelist: " + type); }
                seen++;
                long time = event.getStartTime().toEpochMilli();
                if (check || time < start || time > end) { continue; }
                RecordedThread thread = event.hasField("sampledThread") ? event.getThread("sampledThread") : event.getThread();
                StringBuilder stack = new StringBuilder();
                if (event.getStackTrace() != null) {
                    int frames = 0;
                    for (RecordedFrame frame : event.getStackTrace().getFrames()) {
                        if (frames++ == 32) { break; }
                        if (stack.length() > 0) { stack.append(';'); }
                        stack.append(frame.getMethod().getType().getName()).append('.').append(frame.getMethod().getName());
                    }
                }
                int port = event.hasField("port") ? event.getInt("port") : 0;
                long exceptions = event.hasField("throwables") ? event.getLong("throwables") : -1;
                System.out.println(type + "\t" + event.getDuration().toNanos() + "\t" + (thread == null ? "" : thread.getJavaName())
                        + "\t" + port + "\t" + exceptions + "\t" + stack);
            }
        }
        if (seen == 0) { throw new IllegalStateException("Empty flight recording"); }
        if (check) { System.out.println("PASS readable JFR, nonempty events and credential-free event whitelist"); }
    }
}
