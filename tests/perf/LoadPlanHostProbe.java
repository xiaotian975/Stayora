import java.io.File;
import java.io.FileInputStream;
import org.apache.jmeter.engine.util.CompoundVariable;
import org.apache.jmeter.protocol.http.sampler.HTTPSamplerProxy;
import org.apache.jmeter.save.SaveService;
import org.apache.jmeter.util.JMeterUtils;
import org.apache.jorphan.collections.HashTree;
import org.apache.jorphan.collections.SearchByClass;

/** Loads the actual JMeter plan and resolves its default and container host without HTTP. */
public final class LoadPlanHostProbe {
    public static void main(String[] args) throws Exception {
        JMeterUtils.setJMeterHome(args[0]);
        JMeterUtils.loadJMeterProperties(args[0] + "/bin/jmeter.properties");
        if (args.length > 2) {
            try (FileInputStream input = new FileInputStream(args[2])) { JMeterUtils.getJMeterProperties().load(input); }
        }
        HashTree tree = SaveService.loadTree(new File(args[1]));
        SearchByClass<HTTPSamplerProxy> search = new SearchByClass<>(HTTPSamplerProxy.class);
        tree.traverse(search);
        if (search.getSearchResults().size() != 1) { throw new AssertionError("Expected one HTTP sampler"); }
        HTTPSamplerProxy sampler = search.getSearchResults().iterator().next();
        String expression = sampler.getPropertyAsString("HTTPSampler.domain");
        JMeterUtils.getJMeterProperties().remove("host");
        if (!"127.0.0.1".equals(new CompoundVariable(expression).execute())) {
            throw new AssertionError("Native host default changed");
        }
        JMeterUtils.setProperty("host", "reserve-service");
        if (!"reserve-service".equals(new CompoundVariable(expression).execute())) {
            throw new AssertionError("Container service host did not resolve");
        }
        if (!sampler.getUseKeepAlive() || sampler.getFollowRedirects()) {
            throw new AssertionError("HTTP behavior changed");
        }
        System.out.println("PASS actual JMeter plan loading and host property resolution; keep-alive and redirects preserved");
        if (args.length > 2) {
            SearchByClass<org.apache.jmeter.threads.ThreadGroup> groups = new SearchByClass<>(org.apache.jmeter.threads.ThreadGroup.class);
            tree.traverse(groups);
            if (groups.getSearchResults().size() != 1) { throw new AssertionError("Expected one driver thread group"); }
            String threads = new CompoundVariable(groups.getSearchResults().iterator().next().getPropertyAsString("ThreadGroup.num_threads")).execute();
            if (!args[3].equals(threads) || !"9000".equals(JMeterUtils.getProperty("qpm"))) {
                throw new AssertionError("Actual plan lost the selected driver capacity or 150 QPS rate");
            }
            System.out.println("PASS actual JMeter thread-group expression resolves " + threads + " workers at 9000 requests/minute (no threads or HTTP started)");
        }
    }
}
