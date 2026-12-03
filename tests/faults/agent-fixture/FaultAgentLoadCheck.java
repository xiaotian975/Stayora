import com.stayora.faults.FaultAgent;

/** Loads real built application classes without constructing Spring or connecting to middleware. */
public final class FaultAgentLoadCheck {
    public static void main(String[] names) {
        try {
            for (String name : names) {
                Class<?> type = Class.forName(name, false, Thread.currentThread().getContextClassLoader());
                for (java.lang.reflect.Method method : type.getDeclaredMethods()) {
                    System.out.println("METHOD " + name + "." + method.getName() + " " + method.getParameterCount());
                }
            }
            if (!FaultAgent.ERRORS.isEmpty()) { throw new AssertionError(FaultAgent.ERRORS); }
            for (String name : names) {
                if (!FaultAgent.TRANSFORMED.contains(name)) { throw new AssertionError("Not transformed: " + name); }
            }
            System.out.println("PASS real application bytecode transformed without middleware startup: " + names.length);
            System.exit(0);
        } catch (Throwable error) { error.printStackTrace(); System.exit(1); }
    }
}
