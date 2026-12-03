import com.stayora.reserve.booking.BookingHold;
import com.stayora.common.messaging.RocketEvents;
import org.apache.rocketmq.client.impl.MQClientAPIImpl;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;

public class FaultAgentCheck {
    private static String root;
    private static int checks;
    private static String control(String path) throws Exception {
        HttpURLConnection connection = (HttpURLConnection)new URL(root + path).openConnection();
        connection.setRequestProperty("X-Fault-Token", System.getenv("STAYORA_FAULT_CONTROL_TOKEN"));
        if (!path.startsWith("/status")) { connection.setRequestMethod("POST"); }
        connection.setReadTimeout(3000); connection.setConnectTimeout(3000);
        try (InputStream input = connection.getInputStream(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096]; for (int n; (n = input.read(buffer)) >= 0;) { output.write(buffer, 0, n); }
            return new String(output.toByteArray(), StandardCharsets.UTF_8);
        } finally { connection.disconnect(); }
    }
    private static void require(boolean value, String label) {
        if (!value) { throw new AssertionError(label); } checks++; System.out.println("PASS " + label);
    }
    public static void main(String[] args) throws Exception {
        try {
            root = "http://127.0.0.1:" + args[0];
            BookingHold holds = new BookingHold();
            String point = "com.stayora.reserve.booking.BookingHold.execute";
            control("/arm?id=after-write&point=" + point + "@exit&action=THROW&exception=redis&m.2.requestId=target");
            require("HELD".equals(holds.execute("hold", "", new BookingHold.State("other"), "")), "argument filter excludes other requests");
            int before = BookingHold.writes;
            boolean lost = false;
            try { holds.execute("hold", "", new BookingHold.State("target"), ""); }
            catch (RuntimeException failure) { lost = failure.getClass().getName().equals("redis.clients.jedis.exceptions.JedisConnectionException"); }
            require(lost && BookingHold.writes == before + 1, "lost Redis result occurs after the method wrote");
            require("HELD".equals(holds.execute("hold", "", new BookingHold.State("target"), "")), "single-shot fault does not poison retry");
            control("/arm?id=before-write&point=" + point + "@enter&action=BLOCK&m.2.requestId=blocked");
            ExecutorService executor = Executors.newSingleThreadExecutor();
            before = BookingHold.writes;
            Future<String> pending = executor.submit(() -> holds.execute("hold", "", new BookingHold.State("blocked"), ""));
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (!control("/status").contains("\"before-write\":1") && System.nanoTime() < end) { Thread.sleep(20); }
            require(!pending.isDone() && BookingHold.writes == before, "entry barrier blocks before method body");
            control("/release?id=before-write");
            require("HELD".equals(pending.get(3, TimeUnit.SECONDS)), "explicit release resumes the original invocation");
            executor.shutdownNow();
            control("/arm?id=skip&point=com.stayora.reserve.booking.BookingHold.invalidateLocal@enter&action=SKIP&m.0=scope");
            before = BookingHold.writes; holds.invalidateLocal("scope");
            require(BookingHold.writes == before, "void-method skip actually suppresses its body");
            holds.invalidateLocal("scope"); require(BookingHold.writes == before + 1, "skip is bounded to one event");
            String status = control("/status");
            require(status.contains("\"errors\":[]") && status.contains("com.stayora.reserve.booking.BookingHold"), "transformer has no errors and reports actual transformed class");
            require(!status.contains("script") && !status.contains(System.getenv("STAYORA_FAULT_CONTROL_TOKEN")), "probe status does not export arguments or control token");
            HttpURLConnection denied = (HttpURLConnection)new URL(root + "/status").openConnection();
            try { require(denied.getResponseCode() == 403, "control endpoint requires its temporary token"); }
            finally { denied.disconnect(); }
            control("/clear");
            MQClientAPIImpl api = new MQClientAPIImpl();
            RocketEvents events = new RocketEvents();
            String group = "stayora-reserve-capture";
            RocketEvents.Handler handler = new RocketEvents.Handler(group);
            RocketEvents.Message selected = new RocketEvents.Message("PAYMENT_CAPTURED", "selected-event");
            api.consumerSendMessageBack("broker", selected, group, 0, 5000L, 5);
            require(api.requestedMaximum == 5, "unmarked native send-back retains its normal retry maximum");
            control("/arm?id=exhaust&point=com.stayora.common.messaging.RocketEvents.consume@enter&action=EXHAUST"
                + "&m.0.tags=PAYMENT_CAPTURED&m.1.group=" + group);
            events.consume(selected, handler);
            require(selected.getReconsumeTimes() == 5, "selected client message reaches application failure-alert boundary");
            api.consumerSendMessageBack("broker", selected, group, 0, 5000L, 5);
            require(api.requestedMaximum == 0, "native send-back method body receives broker retry maximum zero");
            RocketEvents.Message other = new RocketEvents.Message("ORDER_CREATED", "other-event");
            events.consume(other, handler);
            api.consumerSendMessageBack("broker", other, group, 0, 5000L, 5);
            require(other.getReconsumeTimes() == 0 && api.requestedMaximum == 5, "other message is excluded from exhaustion");
            api.consumerSendMessageBack("broker", selected, "other-consumer", 0, 5000L, 5);
            require(api.requestedMaximum == 5, "marked message cannot exhaust a different consumer group");
            RocketEvents.Message later = new RocketEvents.Message("PAYMENT_CAPTURED", "later-event");
            events.consume(later, handler);
            api.consumerSendMessageBack("broker", later, group, 0, 5000L, 5);
            require(later.getReconsumeTimes() == 0 && api.requestedMaximum == 5, "exhaustion rule limit excludes later matching messages");
            status = control("/status");
            require(status.contains("\"errors\":[]") && status.contains("MQClientAPIImpl")
                && status.contains("EXHAUST_REQUEST") && status.contains("\"eventId\":\"selected-event\"")
                && status.contains("\"originalMaxReconsumeTimes\":5") && status.contains("\"requestedMaxReconsumeTimes\":0"),
                "native request evidence records the exact event and changed argument without transform errors");
            control("/clear");
            api.consumerSendMessageBack("broker", selected, group, 0, 5000L, 5);
            require(api.requestedMaximum == 5, "clearing rules restores normal retries even for a previously marked message");
            System.out.println("FAULT_AGENT_CHECKS=" + checks); System.exit(0);
        } catch (Throwable failure) { failure.printStackTrace(); System.exit(1); }
    }
}
