import groovy.transform.CompileStatic
import org.apache.jmeter.timers.ConstantThroughputTimer

/** Fractional intervals accumulate before conversion to JMeter's millisecond delay. */
@CompileStatic
class StayoraFractionalRate {
    private final long denominator
    private final long wholeNanos
    private final long fractionalNanos
    private long remainder
    private long scheduledNanos
    private boolean initialized

    StayoraFractionalRate(long requestsPerMinute) {
        if (requestsPerMinute <= 0 || requestsPerMinute > 60000000000L) {
            throw new IllegalArgumentException('Invalid pacing rate')
        }
        denominator = requestsPerMinute
        wholeNanos = Math.floorDiv(60000000000L, requestsPerMinute)
        fractionalNanos = 60000000000L % requestsPerMinute
    }

    synchronized long reserve(long now) {
        if (!initialized) {
            initialized = true
            scheduledNanos = now
            return 0L
        }
        long interval = wholeNanos
        remainder += fractionalNanos
        if (remainder >= denominator) {
            interval++
            remainder -= denominator
        }
        // Preserve the native timer's no-catch-up behavior after a real scheduling gap.
        scheduledNanos = Math.max(now, scheduledNanos + interval)
        return Math.max(0L, scheduledNanos - now)
    }
}

try {
    long qpm = Long.parseLong(props.getProperty('qpm', '9000'))
    String mode = props.getProperty('pacingMode', qpm == 9000L ? 'fractional-shared' : 'native-shared')
    if (mode == 'native-shared') {
        // Keep the original JMeter implementation for 200 QPS stress, 500 QPS P03 and smoke.
        def timer = vars.getObject('stayora.nativePacing')
        if (timer == null) {
            timer = new ConstantThroughputTimer()
            timer.setCalcMode(4)
            timer.setThroughput((double) qpm)
            vars.putObject('stayora.nativePacing', timer)
        }
        return timer.delay()
    }
    if (mode != 'fractional-shared' || qpm != 9000L) {
        throw new IllegalArgumentException('Unexpected fractional pacing configuration')
    }
    String phase = vars.get('phase')
    if (!(phase in ['warmup', 'measurement'])) { throw new IllegalStateException('Invalid pacing phase') }
    String key = 'stayora.fractionalPacing.' + phase
    def schedule
    synchronized (props) {
        schedule = props.get(key)
        if (schedule == null) {
            schedule = new StayoraFractionalRate(qpm)
            props.put(key, schedule)
        }
    }
    long nanos = schedule.reserve(System.nanoTime())
    // Rounding the remaining wait does not round every interval to 7 ms: the absolute
    // shared schedule retains the fraction, yielding 6/7 ms spacings over time.
    return Math.floorDiv(nanos + 999999L, 1000000L)
} catch (Exception failure) {
    new File(props.getProperty('phaseDir'), 'phase-error.txt').append(failure.toString() + '\n', 'UTF-8')
    throw failure
}
