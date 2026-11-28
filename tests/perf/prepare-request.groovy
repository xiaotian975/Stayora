import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

// One JVM and the same worker threads serve both phases. Phase labels keep every sample auditable.
try {
synchronized (props) {
    if (!props.containsKey('stayora.warmupLatch')) {
        props.put('stayora.warmupLatch', new CountDownLatch(props.getProperty('warmupCount').toInteger()))
        props.put('stayora.measurementRemaining', new AtomicInteger(props.getProperty('measurementCount').toInteger()))
        props.put('stayora.snapshotFn', { String stage, String token ->
            def counts = [l1:0, l2:0, source:0, empty:0, stale:0]
            boolean collected = props.getProperty('cacheMetricsEnabled') == 'true'
            if (collected) {
                counts.keySet().toList().each { path ->
                    def connection = new URL(props.getProperty('hotelMetricsUrl') + '?tag=path:' + path).openConnection()
                    connection.setRequestProperty('Authorization', 'Bearer ' + token)
                    connection.setConnectTimeout(2000)
                    connection.setReadTimeout(5000)
                    try {
                        if (connection.responseCode != 200) { throw new IllegalStateException('Cache metrics HTTP ' + connection.responseCode) }
                        def body = connection.inputStream.withCloseable { stream -> new JsonSlurper().parse(stream) }
                        counts[path] = body.measurements[0].value
                    } finally { connection.disconnect() }
                }
            }
            def snapshot = [counts:counts, collected:collected, timestampMs:System.currentTimeMillis()]
            new File(props.getProperty('phaseDir'), 'cache-' + stage + '.json').setText(JsonOutput.toJson(snapshot), 'UTF-8')
        })
    }
}
def phase = vars.get('phase')
if (!(phase in ['warmup', 'measurement'])) { throw new IllegalStateException('Invalid workload phase') }
if (phase == 'measurement') {
    if (!props.get('stayora.warmupLatch').await(120, TimeUnit.SECONDS)) {
        throw new IllegalStateException('Warmup phase did not finish')
    }
    // No measurement HTTP request can start until the common baseline snapshot has finished.
    synchronized (props) {
        if (!props.containsKey('stayora.measurementReady')) {
            props.get('stayora.snapshotFn').call('before', vars.get('token'))
            props.put('stayora.measurementReady', true)
        }
    }
}
sampler.setName('Stayora ' + phase)
if (props.getProperty('phaseProbe') != 'true') {
    if (props.getProperty('scenario') == 'P01') {
        sampler.setMethod('POST'); sampler.setPath('/reservations')
        sampler.getArguments().removeAllArguments()
        sampler.addNonEncodedArgument('', JsonOutput.toJson([hotelId:vars.get('hotelId').toLong(),roomTypeId:vars.get('typeId').toLong(),checkInDate:vars.get('startDate'),checkOutDate:vars.get('endDate')]), '')
        sampler.setPostBodyRaw(true)
    } else {
        sampler.setMethod('GET')
        sampler.getArguments().removeAllArguments(); sampler.setPostBodyRaw(false)
        sampler.setPath('/room-types/'+vars.get('typeId')+'/calendar?startDate='+vars.get('startDate')+'&endDate='+vars.get('endDate'))
    }
}
} catch (Exception failure) {
    new File(props.getProperty('phaseDir'), 'phase-error.txt').append(failure.toString() + '\n', 'UTF-8')
    throw failure
}
