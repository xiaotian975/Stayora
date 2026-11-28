try {
if (vars.get('phase') == 'warmup') {
    props.get('stayora.warmupLatch').countDown()
} else if (props.get('stayora.measurementRemaining').decrementAndGet() == 0) {
    // All measured HTTP calls have finished; snapshot overhead is outside their elapsed times.
    props.get('stayora.snapshotFn').call('after', vars.get('token'))
}
} catch (Exception failure) {
    new File(props.getProperty('phaseDir'), 'phase-error.txt').append(failure.toString() + '\n', 'UTF-8')
    throw failure
}
