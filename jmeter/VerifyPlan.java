import java.io.File;
import java.util.ArrayList;
import java.util.List;
import org.apache.jmeter.save.SaveService;
import org.apache.jmeter.testelement.TestElement;
import org.apache.jmeter.util.JMeterUtils;
import org.apache.jorphan.collections.HashTree;

class VerifyPlan {
    static final List<TestElement> elements = new ArrayList<>();
    static void collect(HashTree tree) {
        for (Object node : tree.list()) {
            if (node instanceof TestElement) elements.add((TestElement) node);
            collect(tree.getTree(node));
        }
    }
    static TestElement one(String type) {
        List<TestElement> found = elements.stream().filter(e -> e.getClass().getSimpleName().equals(type)).toList();
        if (found.size() != 1) throw new IllegalStateException(type + " count=" + found.size());
        return found.get(0);
    }
    static void check(boolean value, String message) {
        if (!value) throw new IllegalStateException(message);
    }
    public static void main(String[] args) throws Exception {
        JMeterUtils.setJMeterHome(args[0]);
        JMeterUtils.loadJMeterProperties(args[0] + "/bin/jmeter.properties");
        JMeterUtils.initLocale();
        SaveService.loadProperties();
        collect(SaveService.loadTree(new File(args[1])));
        TestElement group = one("ThreadGroup");
        check(group.getPropertyAsInt("ThreadGroup.num_threads") == 1000, "thread count");
        TestElement sampler = one("HTTPSamplerProxy");
        check(sampler.getPropertyAsString("HTTPSampler.method").equals("POST"), "method");
        check(sampler.getPropertyAsString("HTTPSampler.path").equals("/voucher-order/seckill/11"), "voucher path");
        TestElement csv = one("CSVDataSet");
        check(new File(args[1]).getAbsoluteFile().getParentFile().toPath().resolve(
                csv.getPropertyAsString("filename")).toFile().isFile(), "CSV missing");
        check(!csv.getPropertyAsBoolean("recycle") && csv.getPropertyAsBoolean("stopThread"), "CSV reuse");
        check(one("SyncTimer").getPropertyAsInt("groupSize") == 1000, "barrier");
        check(one("JSONPathAssertion").getPropertyAsString("JSON_PATH").equals("$.success"), "business assertion");
        System.out.println("PASS: JMeter 5.6.3 loaded plan; 1000 threads, unique-user CSV, POST voucher 11, sync timer and success assertion. No engine started.");
    }
}
