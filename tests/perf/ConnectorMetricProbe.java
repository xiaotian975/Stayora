import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.tomcat.TomcatMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.management.ManagementFactory;
import java.nio.file.*;
import java.util.*;
import javax.management.*;
import org.springframework.boot.actuate.metrics.MetricsEndpoint;

/** Real Micrometer/Actuator regression for two connector gauges, without opening network ports. */
public final class ConnectorMetricProbe {
    private static final String METRIC = "tomcat.threads.config.max";

    public static void main(String[] args) throws Exception {
        Path directory = Paths.get(args[0]); Files.createDirectories(directory);
        MBeanServer server = ManagementFactory.getPlatformMBeanServer();
        List<ObjectName> registered = new ArrayList<>();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try {
            for (int port : new int[]{18083, 18183}) {
                ObjectName name = new ObjectName("Tomcat:type=ThreadPool,name=\"http-nio-" + port + "\"");
                server.registerMBean(new ThreadPool(port == 18083 ? 32 : 200), name); registered.add(name);
            }
            TomcatMetrics metrics = new TomcatMetrics(null, Collections.emptyList(), server);
            metrics.setJmxDomain("Tomcat"); // The fixture registers thread pools without starting a Tomcat Server MBean.
            metrics.bindTo(registry);
            MetricsEndpoint endpoint = new MetricsEndpoint(registry);
            ObjectMapper json = new ObjectMapper();
            Object aggregate = endpoint.metric(METRIC, Collections.emptyList());
            json.writeValue(directory.resolve("aggregate.json").toFile(), aggregate);
            require(aggregate != null && json.valueToTree(aggregate).path("measurements").get(0).path("value").asInt() == 232, "Aggregate must be 32+200");
            int count = 0;
            for (Gauge gauge : registry.find(METRIC).gauges()) {
                String name = gauge.getId().getTag("name");
                int port = name.contains("18083") ? 18083 : 18183;
                Object scoped = endpoint.metric(METRIC, Collections.singletonList("name:" + name));
                require(json.valueToTree(scoped).path("measurements").get(0).path("value").asInt() == (port == 18083 ? 32 : 200), "Scoped gauge must retain its own budget");
                json.writeValue(directory.resolve(port + ".json").toFile(), scoped); count++;
            }
            require(count == 2, "Expected two connector gauges");
            System.out.println("PASS real Actuator aggregate=232; business connector=32; internal connector=200");
        } finally {
            registry.close();
            for (ObjectName name : registered) { server.unregisterMBean(name); }
        }
    }

    private static void require(boolean value, String message) { if (!value) { throw new IllegalStateException(message); } }

    private static final class ThreadPool implements DynamicMBean {
        private final int max;
        ThreadPool(int max) { this.max = max; }
        public Object getAttribute(String name) throws AttributeNotFoundException {
            if ("maxThreads".equals(name)) { return max; }
            if ("currentThreadCount".equals(name) || "currentThreadsBusy".equals(name)) { return 0; }
            throw new AttributeNotFoundException(name);
        }
        public AttributeList getAttributes(String[] names) { AttributeList result = new AttributeList(); for (String name : names) { try { result.add(new Attribute(name, getAttribute(name))); } catch (AttributeNotFoundException ignored) {} } return result; }
        public void setAttribute(Attribute attribute) throws AttributeNotFoundException { throw new AttributeNotFoundException(attribute.getName()); }
        public AttributeList setAttributes(AttributeList attributes) { return new AttributeList(); }
        public Object invoke(String action, Object[] params, String[] signature) { throw new UnsupportedOperationException(action); }
        public MBeanInfo getMBeanInfo() {
            MBeanAttributeInfo[] attributes = new MBeanAttributeInfo[3]; int index = 0;
            for (String name : new String[]{"maxThreads", "currentThreadCount", "currentThreadsBusy"}) { attributes[index++] = new MBeanAttributeInfo(name, "int", name, true, false, false); }
            return new MBeanInfo(getClass().getName(), "Thread pool fixture", attributes, null, null, null);
        }
    }
}
