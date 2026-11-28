import java.io.File;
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
    }
}
