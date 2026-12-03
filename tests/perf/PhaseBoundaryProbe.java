import groovy.lang.Binding;
import groovy.lang.GroovyClassLoader;
import groovy.lang.Script;
import org.apache.jmeter.protocol.http.sampler.HTTPSamplerProxy;
import org.apache.jmeter.util.JMeterUtils;
import org.apache.jmeter.samplers.SampleResult;
import org.apache.jmeter.assertions.AssertionResult;
import java.io.File;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Executes the real Groovy phase scripts without Docker or business requests. */
public final class PhaseBoundaryProbe {
    public static final class Sampler {
        public String name;
        public void setName(String value) { name = value; }
    }

    private static Binding binding(Properties properties, String phase) {
        Map<String, Object> values = new HashMap<>();
        Map<String, String> variables = new HashMap<>();
        variables.put("phase", phase);
        variables.put("token", "probe-token");
        values.put("props", properties);
        values.put("vars", variables);
        values.put("sampler", new Sampler());
        return new Binding(values);
    }

    private static void run(Class<?> type, Binding binding) throws Exception {
        Script script = (Script) type.newInstance();
        script.setBinding(binding);
        script.run();
    }

    public static void main(String[] args) throws Exception {
        JMeterUtils.loadJMeterProperties(args[3]);
        File directory = new File(args[2]);
        directory.mkdirs();
        Properties properties = new Properties();
        properties.setProperty("warmupCount", "2");
        properties.setProperty("measurementCount", "2");
        properties.setProperty("cacheMetricsEnabled", "false");
        properties.setProperty("phaseProbe", "true");
        properties.setProperty("phaseDir", directory.getAbsolutePath());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (GroovyClassLoader loader = new GroovyClassLoader(PhaseBoundaryProbe.class.getClassLoader())) {
            Class<?> prepare = loader.parseClass(new File(args[0]));
            Class<?> finish = loader.parseClass(new File(args[1]));
            Binding measured = binding(properties, "measurement");
            CountDownLatch entered = new CountDownLatch(1);
            Future<?> waiting = executor.submit(() -> {
                entered.countDown();
                try { run(prepare, measured); } catch (Exception failure) { throw new RuntimeException(failure); }
            });
            if (!entered.await(2, TimeUnit.SECONDS)) { throw new AssertionError("Measurement thread did not start"); }
            Binding warm = binding(properties, "warmup");
            run(prepare, warm);
            run(finish, warm);
            if (waiting.isDone()) { throw new AssertionError("Measurement crossed an incomplete warmup"); }
            run(prepare, warm);
            run(finish, warm);
            waiting.get(5, TimeUnit.SECONDS);
            File before = new File(directory, "cache-before.json");
            File after = new File(directory, "cache-after.json");
            if (!before.isFile() || after.exists()) { throw new AssertionError("Invalid baseline snapshot boundary"); }
            run(finish, measured);
            if (after.exists()) { throw new AssertionError("Snapshot recorded before every measurement completed"); }
            run(prepare, measured);
            run(finish, measured);
            if (!after.isFile() || new File(directory, "phase-error.txt").exists()) { throw new AssertionError("Measurement phase did not complete"); }
            if (!"Stayora measurement".equals(((Sampler) measured.getVariable("sampler")).name)) { throw new AssertionError("Wrong sample label"); }
            System.out.println("PASS Groovy warmup barrier, phase labels and exact snapshot boundaries");
            verifyHttpParameters(prepare, properties);
            verifyCalendarAssertion(loader, properties, args[4]);
            verifyRequestTrace(args[4]);
        } finally { executor.shutdownNow(); }
    }

    private static void verifyRequestTrace(String plan) throws Exception {
        javax.xml.parsers.DocumentBuilderFactory factory = javax.xml.parsers.DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        org.w3c.dom.Document document = factory.newDocumentBuilder().parse(new File(plan));
        javax.xml.xpath.XPath xpath = javax.xml.xpath.XPathFactory.newInstance().newXPath();
        String template = xpath.evaluate("//HeaderManager/collectionProp/elementProp[stringProp[@name='Header.name']='X-Request-ID']/stringProp[@name='Header.value']", document);
        String idempotency = xpath.evaluate("//HeaderManager/collectionProp/elementProp[stringProp[@name='Header.name']='Idempotency-Key']/stringProp[@name='Header.value']", document);
        if (!"${requestKey}".equals(template) || !template.equals(idempotency)) {
            throw new AssertionError("Trace header must use the existing unique workload key");
        }
        org.apache.jmeter.threads.JMeterContext context = org.apache.jmeter.threads.JMeterContextService.getContext();
        org.apache.jmeter.threads.JMeterVariables previous = context.getVariables();
        try {
            org.apache.jmeter.threads.JMeterVariables variables = new org.apache.jmeter.threads.JMeterVariables();
            context.setVariables(variables);
            org.apache.jmeter.engine.util.CompoundVariable value = new org.apache.jmeter.engine.util.CompoundVariable(template);
            for (String key : new String[]{"perf-20261202-probe-1", "perf-20261202-probe-2"}) {
                variables.put("requestKey", key);
                String actual = value.execute();
                if (!key.equals(actual) || !actual.matches("[A-Za-z0-9._-]{1,64}")) {
                    throw new AssertionError("Trace header did not follow the current CSV row");
                }
            }
        } finally { context.setVariables(previous); }
        System.out.println("PASS real JMeter trace header follows each workload key for all-request log correlation");
    }

    @SuppressWarnings("unchecked")
    private static void verifyHttpParameters(Class<?> prepare, Properties properties) throws Exception {
        properties.setProperty("phaseProbe", "false");
        properties.setProperty("scenario", "P03");
        Binding request = binding(properties, "measurement");
        Map<String, String> variables = (Map<String, String>) request.getVariable("vars");
        variables.put("hotelId", "1001");
        variables.put("typeId", "10011");
        variables.put("startDate", "2026-11-19");
        variables.put("endDate", "2026-12-03");
        HTTPSamplerProxy sampler = new HTTPSamplerProxy();
        sampler.setProtocol("http");
        sampler.setDomain("127.0.0.1");
        sampler.setPort(58082);
        sampler.getArguments().addArgument("obsolete", "value");
        request.setVariable("sampler", sampler);
        run(prepare, request);
        if (!"startDate=2026-11-19&endDate=2026-12-03".equals(sampler.getUrl().getQuery())
                || sampler.getArguments().getArgumentCount() != 2) {
            throw new AssertionError("Calendar date query was cleared or contains obsolete parameters");
        }
        variables.put("startDate", "2026-11-20");
        variables.put("endDate", "2026-12-04");
        run(prepare, request);
        if (!"startDate=2026-11-20&endDate=2026-12-04".equals(sampler.getUrl().getQuery())
                || sampler.getArguments().getArgumentCount() != 2) {
            throw new AssertionError("Calendar query retained a previous CSV row");
        }
        properties.setProperty("scenario", "P01");
        run(prepare, request);
        if (!"POST".equals(sampler.getMethod()) || !sampler.getPostBodyRaw()
                || !"/reservations".equals(sampler.getPath())
                || !sampler.getArguments().getArgument(0).getValue().contains("\"checkInDate\":\"2026-11-20\"")) {
            throw new AssertionError("Booking POST request was changed by calendar preparation");
        }
        System.out.println("PASS real JMeter GET dates, CSV row replacement and booking POST body");
    }

    @SuppressWarnings("unchecked")
    private static void verifyCalendarAssertion(GroovyClassLoader loader, Properties properties, String plan) throws Exception {
        javax.xml.parsers.DocumentBuilderFactory factory = javax.xml.parsers.DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        org.w3c.dom.Document document = factory.newDocumentBuilder().parse(new File(plan));
        String source = javax.xml.xpath.XPathFactory.newInstance().newXPath()
                .evaluate("//JSR223Assertion/stringProp[@name='script']", document);
        Class<?> assertion = loader.parseClass(source);
        properties.setProperty("scenario", "P03");
        Binding request = binding(properties, "measurement");
        Map<String, String> variables = (Map<String, String>) request.getVariable("vars");
        variables.put("typeId", "10011");
        variables.put("startDate", "2026-11-19");
        variables.put("endDate", "2026-12-03");
        for (int variant = 0; variant < 5; variant++) {
            java.time.LocalDate first = java.time.LocalDate.parse(variant == 1 ? "2026-11-18" : "2026-11-19");
            StringBuilder dates = new StringBuilder();
            for (int day = 0; day < 14; day++) {
                if (day > 0) { dates.append(','); }
                dates.append("{\"date\":\"").append(first.plusDays(day)).append("\"}");
            }
            SampleResult sample = new SampleResult();
            sample.setResponseCode(variant == 3 ? "503" : "200");
            sample.setResponseData("{\"roomTypeId\":" + (variant == 2 ? 999 : 10011)
                    + ",\"asOf\":\"2026-11-18T12:00:00Z\",\"stale\":" + (variant == 4)
                    + ",\"days\":[" + dates + "]}", "UTF-8");
            AssertionResult result = new AssertionResult("probe");
            request.setVariable("prev", sample);
            request.setVariable("AssertionResult", result);
            run(assertion, request);
            if (result.isFailure() != (variant != 0)) { throw new AssertionError("Calendar assertion accepted invalid variant " + variant); }
        }
        System.out.println("PASS response assertion accepts correct dates and rejects wrong dates/type, 503 and stale snapshots");
    }
}
