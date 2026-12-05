import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/** Test-only reverse proxy: no host-published port, secrets or application dependencies. */
public final class FaultPeer {
    private static final Set<String> MODES = new HashSet<>(Arrays.asList("pass", "fail", "slow", "aged", "drop", "drop-write", "drop-refund", "drop-settle"));
    private final String reserve;
    private final String pay;
    private final String instanceId = UUID.randomUUID().toString();
    private volatile String mode = "pass";
    private volatile String lastFailure = "";
    private volatile int lastUpstreamStatus;
    private final AtomicLong failures = new AtomicLong();
    private final AtomicLong reads = new AtomicLong();
    private final AtomicLong writes = new AtomicLong();
    private final ConcurrentMap<String, AtomicLong> routes = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, AtomicLong> dropped = new ConcurrentHashMap<>();
    private final HttpServer server;
    private final ExecutorService executor = Executors.newFixedThreadPool(8);

    private FaultPeer(int port, String reserve, String pay) throws IOException {
        this.reserve = reserve;
        this.pay = pay;
        server = HttpServer.create(new InetSocketAddress(port), 32);
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
    }

    private void close() { server.stop(0); executor.shutdownNow(); }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/__fault/control")) {
                String next = new String(bytes(exchange.getRequestBody()), StandardCharsets.UTF_8).trim();
                if (!MODES.contains(next)) { reply(exchange, 400, "{}"); return; }
                mode = next;
                reply(exchange, 200, "{\"mode\":" + quote(mode) + "}");
                return;
            }
            if (path.equals("/__fault/stats")) {
                StringBuilder json = new StringBuilder("{\"mode\":").append(quote(mode))
                        .append(",\"instanceId\":").append(quote(instanceId))
                        .append(",\"proxyFailures\":").append(failures.get())
                        .append(",\"lastFailure\":").append(quote(lastFailure))
                        .append(",\"lastUpstreamStatus\":").append(lastUpstreamStatus)
                        .append(",\"readAttempts\":").append(reads.get()).append(",\"writeAttempts\":").append(writes.get())
                        .append(",\"routes\":{");
                boolean first = true;
                for (String route : new TreeSet<>(routes.keySet())) {
                    if (!first) { json.append(','); } first = false;
                    json.append(quote(route)).append(':').append(routes.get(route).get());
                }
                json.append("},\"droppedAfterUpstream\":{"); first = true;
                for (String route : new TreeSet<>(dropped.keySet())) {
                    if (!first) { json.append(','); } first = false;
                    json.append(quote(route)).append(':').append(dropped.get(route).get());
                }
                reply(exchange, 200, json.append("}}").toString());
                return;
            }
            String method = exchange.getRequestMethod();
            boolean write = !method.equals("GET");
            (write ? writes : reads).incrementAndGet();
            routes.computeIfAbsent(method + " " + path, ignored -> new AtomicLong()).incrementAndGet();
            String observedMode = mode;
            if (observedMode.equals("fail")) { reply(exchange, 503, "{\"code\":\"FAULT_INJECTED\"}"); return; }
            if (observedMode.equals("slow")) { Thread.sleep(1500); }
            boolean paymentRoute = path.matches("/internal/payments/orders/[^/]+/(close|funds|refund/[^/]+|settle/[^/]+)");
            HttpURLConnection upstream = (HttpURLConnection) new URL((paymentRoute ? pay : reserve) + exchange.getRequestURI()).openConnection();
            upstream.setConnectTimeout(2000);
            upstream.setReadTimeout(5000);
            upstream.setInstanceFollowRedirects(false);
            upstream.setRequestMethod(method);
            exchange.getRequestHeaders().forEach((name, values) -> {
                if (!Arrays.asList("host", "connection", "content-length", "transfer-encoding").contains(name.toLowerCase(Locale.ROOT))) {
                    values.forEach(value -> upstream.addRequestProperty(name, value));
                }
            });
            try {
                byte[] input = bytes(exchange.getRequestBody());
                if (write) {
                    upstream.setDoOutput(true);
                    upstream.setFixedLengthStreamingMode(input.length);
                    try (OutputStream stream = upstream.getOutputStream()) { stream.write(input); }
                }
                int status = upstream.getResponseCode();
                lastUpstreamStatus = status;
                byte[] body = bytes(status >= 400 ? upstream.getErrorStream() : upstream.getInputStream());
                if (observedMode.equals("drop") || (observedMode.equals("drop-write") && write)
                        || (observedMode.equals("drop-refund") && write && path.contains("/refund/"))
                        || (observedMode.equals("drop-settle") && write && path.contains("/settle/"))) {
                    dropped.computeIfAbsent(method + " " + path + " " + status, ignored -> new AtomicLong()).incrementAndGet();
                    return;
                }
                if (observedMode.equals("aged") && status == 200) {
                    String json = new String(body, StandardCharsets.UTF_8).replaceAll("\"asOf\"\\s*:\\s*\"[^\"]*\"",
                            "\"asOf\":\"" + Instant.now().minusSeconds(130) + "\"");
                    body = json.getBytes(StandardCharsets.UTF_8);
                }
                reply(exchange, status, body);
            } finally { upstream.disconnect(); }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception failure) {
            failures.incrementAndGet();
            lastFailure = failure.getClass().getSimpleName();
            System.err.println("proxy_failure method=" + exchange.getRequestMethod()
                    + " path=" + exchange.getRequestURI().getPath() + " type=" + lastFailure);
            try { reply(exchange, 502, "{\"code\":\"PROXY_UPSTREAM_UNAVAILABLE\"}"); } catch (IOException ignored) { }
        } finally { exchange.close(); }
    }

    private static byte[] bytes(InputStream stream) throws IOException {
        if (stream == null) { return new byte[0]; }
        try (InputStream input = stream; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192]; int count;
            while ((count = input.read(buffer)) != -1) { output.write(buffer, 0, count); }
            return output.toByteArray();
        }
    }
    private static String quote(String value) { return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""; }
    private static void reply(HttpExchange exchange, int status, String body) throws IOException { reply(exchange, status, body.getBytes(StandardCharsets.UTF_8)); }
    private static void reply(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, status == 204 ? -1 : body.length);
        if (status != 204) { exchange.getResponseBody().write(body); }
    }
    private static String request(String address, String mode) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        connection.setConnectTimeout(2000); connection.setReadTimeout(5000);
        try {
            if (mode != null) {
                byte[] body = mode.getBytes(StandardCharsets.UTF_8);
                connection.setRequestMethod("POST"); connection.setDoOutput(true); connection.setFixedLengthStreamingMode(body.length);
                try (OutputStream output = connection.getOutputStream()) { output.write(body); }
            }
            int status = connection.getResponseCode();
            return status + " " + new String(bytes(status >= 400 ? connection.getErrorStream() : connection.getInputStream()), StandardCharsets.UTF_8);
        } finally { connection.disconnect(); }
    }
    private static void selfTest() throws Exception {
        HttpServer origin = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        AtomicLong commits = new AtomicLong();
        origin.createContext("/", exchange -> {
            try {
                bytes(exchange.getRequestBody());
                if (exchange.getRequestMethod().equals("POST")) { commits.incrementAndGet(); }
                if (exchange.getRequestURI().getPath().equals("/headers")
                        && (!"probe-secret".equals(exchange.getRequestHeaders().getFirst("X-Probe"))
                        || !"a=1&b=2".equals(exchange.getRequestURI().getRawQuery()))) {
                    reply(exchange, 400, "{}");
                } else { reply(exchange, 200, "{\"asOf\":\"" + Instant.now() + "\",\"ok\":true}"); }
            } finally { exchange.close(); }
        });
        origin.start();
        String upstream = "http://127.0.0.1:" + origin.getAddress().getPort();
        FaultPeer proxy = null;
        try {
            proxy = new FaultPeer(0, upstream, upstream);
            String base = "http://127.0.0.1:" + proxy.server.getAddress().getPort();
            if (!request(base + "/probe", null).startsWith("200 ")) { throw new AssertionError("Forwarding failed"); }
            HttpURLConnection headers = (HttpURLConnection) new URL(base + "/headers?a=1&b=2").openConnection();
            headers.setConnectTimeout(2000); headers.setReadTimeout(5000);
            headers.setRequestProperty("X-Probe", "probe-secret");
            try { if (headers.getResponseCode() != 200) { throw new AssertionError("Header/query forwarding failed"); } }
            finally { headers.disconnect(); }
            request(base + "/__fault/control", "fail");
            if (!request(base + "/probe", null).startsWith("503 ")) { throw new AssertionError("Failure injection failed"); }
            request(base + "/__fault/control", "aged");
            String body = request(base + "/probe", null);
            String stamp = body.substring(body.indexOf("asOf") + 7, body.indexOf("\",\"ok"));
            if (Instant.parse(stamp).isAfter(Instant.now().minusSeconds(120))) { throw new AssertionError("Age injection failed"); }
            request(base + "/__fault/control", "slow");
            long started = System.nanoTime();
            if (!request(base + "/probe", null).startsWith("200 ")
                    || TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 1400) {
                throw new AssertionError("Slow response injection failed");
            }
            request(base + "/__fault/control", "drop-write");
            try { request(base + "/internal/payments/orders/probe/close", "{}"); throw new AssertionError("Write response was not dropped"); }
            catch (IOException expected) { /* Fixed-length POST must fail after the origin has committed. */ }
            if (commits.get() != 1) { throw new AssertionError("Expected exactly one origin commit"); }
            String stats = request(base + "/__fault/stats", null);
            if (!stats.contains("\"instanceId\":" + quote(proxy.instanceId))
                    || !stats.contains("\"readAttempts\":5") || !stats.contains("\"writeAttempts\":1")) {
                throw new AssertionError("Actual request count failed: " + stats);
            }
            for (String operation : Arrays.asList("refund", "settle")) {
                request(base + "/__fault/control", "drop-" + operation);
                if (!request(base + "/probe", null).startsWith("200 ")) { throw new AssertionError("Selective drop broke GET"); }
                try { request(base + "/internal/payments/orders/probe/" + operation + "/trade", "{}");
                    throw new AssertionError("Selective response was not dropped"); }
                catch (IOException expected) { }
            }
            if (commits.get() != 3 || !request(base + "/__fault/stats", null).contains("droppedAfterUpstream")) {
                throw new AssertionError("Selective committed response-loss proof missing");
            }
            HttpServer paymentOrigin=HttpServer.create(new InetSocketAddress("127.0.0.1",0),8);
            paymentOrigin.createContext("/",exchange->{try{reply(exchange,200,"{\"origin\":\"payment\"}");}finally{exchange.close();}});
            paymentOrigin.start();
            FaultPeer routing=new FaultPeer(0,upstream,"http://127.0.0.1:"+paymentOrigin.getAddress().getPort());
            try {
                String routeBase="http://127.0.0.1:"+routing.server.getAddress().getPort();
                if(!request(routeBase+"/internal/payments/orders/probe/funds?tradeNo=trade",null).contains("\"origin\":\"payment\""))
                    throw new AssertionError("Funds read was routed to the reserve upstream");
                if(request(routeBase+"/internal/payments/orders/probe",null).contains("\"origin\":\"payment\""))
                    throw new AssertionError("Order read was routed to the payment upstream");
                if(request(routeBase+"/internal/payments/maintenance/batch","{}").contains("\"origin\":\"payment\""))
                    throw new AssertionError("Reserve owner maintenance was routed to the payment upstream");
            } finally {routing.close();paymentOrigin.stop(0);}
            System.out.println("PASS forwarding, headers/query, 503, snapshot aging, delay, response loss after one commit and actual request counts");
            System.out.println("PASS selective refund/settlement response loss preserves unrelated reads and records committed drops");
            System.out.println("PASS payment reads and writes use the payment upstream while order reads use reserve");
        } finally { if (proxy != null) { proxy.close(); } origin.stop(0); }
    }
    public static void main(String[] args) throws Exception {
        if (args[0].equals("self-test")) { selfTest(); }
        else if (args[0].equals("serve")) { new FaultPeer(Integer.parseInt(args[1]), args[2], args[3]); }
        else { System.out.println(request("http://127.0.0.1:18183/__fault/" + (args[0].equals("mode") ? "control" : "stats"), args[0].equals("mode") ? args[1] : null)); }
    }
}
