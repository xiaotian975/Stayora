import groovy.json.JsonOutput;
import groovy.lang.Binding;
import groovy.lang.GroovyClassLoader;
import groovy.lang.Script;
import java.io.File;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.jmeter.threads.JMeterContextService;
import org.apache.jmeter.threads.JMeterVariables;
import org.apache.jmeter.timers.ConstantThroughputTimer;
import org.apache.jmeter.timers.JSR223Timer;
import org.apache.jmeter.util.JMeterUtils;
import org.apache.jmeter.engine.util.CompoundVariable;
import org.apache.jmeter.save.SaveService;
import org.apache.jmeter.testbeans.TestBeanHelper;
import org.apache.jorphan.collections.HashTree;
import org.apache.jorphan.collections.SearchByClass;

/** Actual JMeter/Groovy pacing only: no HTTP, Docker, MySQL, Redis or business requests. */
public final class RatePacingProbe {
    private static void require(boolean value, String message) { if (!value) { throw new AssertionError(message); } }

    private static long run(Class<?> script, Properties properties, JMeterVariables variables) throws Exception {
        Binding binding = new Binding();
        binding.setVariable("props", properties); binding.setVariable("vars", variables);
        Script instance = (Script) script.newInstance(); instance.setBinding(binding);
        return ((Number) instance.run()).longValue();
    }

    public static void main(String[] args) throws Exception {
        JMeterUtils.setJMeterHome(new File(args[1]).getParentFile().getParent());
        JMeterUtils.loadJMeterProperties(args[1]);
        Path directory = Paths.get(args[2]); Files.createDirectories(directory);
        Map<String,Object> report = new LinkedHashMap<>();
        String pacingPath=new File(args[0]).getAbsolutePath().replace('\\','/');
        // JMeter loads -q properties before the plan; keep the same ordering here.
        JMeterUtils.setProperty("pacingScript",pacingPath);
        HashTree plan=SaveService.loadTree(new File(new File(args[0]).getParentFile(),"stayora.jmx"));
        SearchByClass<JSR223Timer> timerSearch=new SearchByClass<>(JSR223Timer.class);
        plan.traverse(timerSearch);
        require(timerSearch.getSearchResults().size()==1,"Actual plan must contain one shared pacing timer");
        JSR223Timer configuredTimer=timerSearch.getSearchResults().iterator().next();
        // ScriptingTestElement bean fields are populated by JMeter immediately before use.
        TestBeanHelper.prepare(configuredTimer);
        String pacingExpression=configuredTimer.getFilename();
        String resolvedPacing=new CompoundVariable(pacingExpression).execute();
        require(pacingPath.equals(resolvedPacing),"Actual plan does not resolve the pacing script: expression="+pacingExpression+" resolved="+resolvedPacing);
        SearchByClass<ConstantThroughputTimer> duplicateSearch=new SearchByClass<>(ConstantThroughputTimer.class);
        plan.traverse(duplicateSearch);
        require(duplicateSearch.getSearchResults().isEmpty(),"Actual plan would apply pacing twice");
        configuredTimer.setFilename(resolvedPacing);
        JMeterUtils.setProperty("qpm","9000");JMeterUtils.setProperty("pacingMode","fractional-shared");
        JMeterUtils.setProperty("phaseDir",directory.toString());
        JMeterVariables actualVars=new JMeterVariables();actualVars.put("phase","measurement");
        JMeterContextService.getContext().setVariables(actualVars);
        long maxDelay=0;
        for(int i=0;i<10;i++){maxDelay=Math.max(maxDelay,configuredTimer.delay());}
        require(JMeterUtils.getJMeterProperties().get("stayora.fractionalPacing.measurement")!=null && maxDelay>0,
                "Actual JMeter timer did not execute the shared pacing script");
        report.put("actualPlanLoaded",true);
        report.put("actualJsr223TimerExecuted",true);
        System.out.println("PASS actual JMeter plan and prepared JSR223Timer execute one shared pacing script without duplicate timers");
        // Inspect scheduling state of the real bundled implementation, without sleeping.
        JMeterContextService.getContext().setThreadGroup(new org.apache.jmeter.threads.ThreadGroup());
        ConstantThroughputTimer nativeTimer = new ConstantThroughputTimer();
        nativeTimer.setCalcMode(4); nativeTimer.setThroughput(9000);
        for (int i=0; i<100; i++) { nativeTimer.delay(); }
        Field groups = ConstantThroughputTimer.class.getDeclaredField("threadGroupsInfoMap"); groups.setAccessible(true);
        Object state = ((Map<?,?>) groups.get(null)).values().iterator().next();
        Field last = state.getClass().getDeclaredField("lastScheduledTime"); last.setAccessible(true);
        long first = last.getLong(state);
        for (int i=0; i<450; i++) { nativeTimer.delay(); }
        long nativeSpan = last.getLong(state)-first;
        require(nativeSpan == 3150, "Native 150-QPS schedule no longer reproduces 7-ms quantization: " + nativeSpan);
        report.put("native450IntervalsMs", nativeSpan); report.put("nativeEffectiveQps", 450000.0/nativeSpan);
        System.out.println("PASS real JMeter 150 QPS becomes 450 intervals / 3150 ms = 142.857 QPS");

        try (GroovyClassLoader loader = new GroovyClassLoader(RatePacingProbe.class.getClassLoader())) {
            Class<?> script = loader.parseClass(new File(args[0]));
            Class<?> scheduleType = loader.loadClass("StayoraFractionalRate");
            Object schedule = scheduleType.getConstructor(long.class).newInstance(9000L);
            Method reserve = scheduleType.getMethod("reserve", long.class);
            require(((Number) reserve.invoke(schedule, 0L)).longValue()==0L, "First slot must start immediately");
            for (long i=1; i<=27000; i++) {
                long slot = ((Number) reserve.invoke(schedule, 0L)).longValue();
                require(slot == i*60000000000L/9000L, "Fractional schedule drift at slot " + i);
            }
            report.put("fractional27000IntervalsNanos", 180000000000L);
            long noCatchUp = ((Number) reserve.invoke(schedule, 200000000000L)).longValue();
            require(noCatchUp==0, "Late execution must not accumulate catch-up bursts");
            require(((Number) reserve.invoke(schedule, 200000000000L)).longValue()>0, "Pacing must resume after a scheduling gap");
            System.out.println("PASS 27000 fractional intervals equal 180 seconds exactly; no accumulated integer-ms drift or catch-up debt");

            Properties properties = new Properties();
            properties.setProperty("qpm", "9000"); properties.setProperty("pacingMode", "fractional-shared");
            properties.setProperty("phaseDir", directory.toString());
            JMeterVariables variables = new JMeterVariables(); variables.put("phase", "warmup");
            run(script, properties, variables);
            variables.put("phase", "measurement");
            require(run(script, properties, variables)==0, "Measurement must have its own initial slot after the phase barrier");
            require(properties.get("stayora.fractionalPacing.warmup") != properties.get("stayora.fractionalPacing.measurement"), "Phases unexpectedly share pacing debt");
            for (long qpm : new long[]{12000L,30000L}) {
                Properties nativeProperties = new Properties(); nativeProperties.setProperty("qpm", Long.toString(qpm));
                nativeProperties.setProperty("pacingMode", "native-shared"); nativeProperties.setProperty("phaseDir", directory.toString());
                JMeterVariables nativeVariables = new JMeterVariables();
                run(script, nativeProperties, nativeVariables);
                Object delegate = nativeVariables.getObject("stayora.nativePacing");
                require(delegate instanceof ConstantThroughputTimer && ((ConstantThroughputTimer) delegate).getCalcMode()==4
                        && ((ConstantThroughputTimer) delegate).getThroughput()==qpm, "Native stress/P03 pacing changed");
            }
            report.put("stressAndP03UseNativeTimer", true);
            System.out.println("PASS independent phase clocks; 200 QPS stress and 500 QPS P03 delegate to the original native timer");

            // A short real-clock concurrent run detects accidentally reverting to 7-ms intervals.
            Properties clockProperties = new Properties(); clockProperties.putAll(properties);
            clockProperties.remove("stayora.fractionalPacing.warmup"); clockProperties.remove("stayora.fractionalPacing.measurement");
            int count=900; long[] starts=new long[count]; AtomicInteger ticket=new AtomicInteger();
            ExecutorService workers=Executors.newFixedThreadPool(32);
            List<Future<?>> tasks=new ArrayList<>();
            try {
                for(int worker=0;worker<32;worker++) {
                    tasks.add(workers.submit(() -> {
                        JMeterVariables vars=new JMeterVariables();vars.put("phase","measurement");
                        try {
                            for(int index;(index=ticket.getAndIncrement())<count;) {
                                long delay=run(script,clockProperties,vars);if(delay>0){Thread.sleep(delay);}
                                starts[index]=System.nanoTime();
                            }
                        } catch(Exception failure) {throw new RuntimeException(failure);}
                    }));
                }
                for(Future<?> task:tasks){task.get(15,TimeUnit.SECONDS);}
            } finally {workers.shutdownNow();}
            Arrays.sort(starts);double actual=(count-1)*1e9/(starts[count-1]-starts[0]);
            require(actual>146 && actual<154,"Concurrent pacing still has a material rate error: "+actual);
            report.put("concurrentPacingRequests",count);report.put("concurrentPacingQps",actual);
            int left=0,peak=0;
            for(int right=0;right<starts.length;right++){
                while(starts[left]<=starts[right]-100000000L){left++;}
                peak=Math.max(peak,right-left+1);
            }
            report.put("concurrentPeakStartsWithin100ms",peak);
            report.put("fixtureNote","Component timing check only; not a real-service performance acceptance run.");
            System.out.println("PASS real-clock 32-worker pacing: "+actual+" QPS (no business requests)");
        }
        report.put("passed",true);
        Files.write(directory.resolve("pacing-probe.json"),JsonOutput.prettyPrint(JsonOutput.toJson(report)).getBytes(StandardCharsets.UTF_8));
        require(!Files.exists(directory.resolve("phase-error.txt")),"Pacing script reported an error");
    }
}
