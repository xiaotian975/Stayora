package com.stayora.faults;

import static net.bytebuddy.matcher.ElementMatchers.*;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.utility.JavaModule;

/** Acceptance-only agent. Packaged outside application jars; never enabled by base Compose. */
public final class FaultAgent {
    public static final Map<String, Rule> RULES = new ConcurrentHashMap<>();
    public static final Set<String> TRANSFORMED = new ConcurrentSkipListSet<>();
    public static final List<String> ERRORS = new CopyOnWriteArrayList<>();
    private static final List<Map<String,Object>> EVENTS = new CopyOnWriteArrayList<>();
    private static final AtomicLong SEQUENCE = new AtomicLong();
    private static final String EXHAUST_RULE = "STAYORA_FAULT_EXHAUST_RULE";
    private static String secret;

    public static void premain(String arguments, Instrumentation instrumentation) throws Exception {
        secret = System.getenv("STAYORA_FAULT_CONTROL_TOKEN");
        if (secret == null || secret.length() < 24) { throw new IllegalArgumentException("Fault control token required"); }
        String boot = System.getenv("STAYORA_FAULT_BOOT_RULES");
        if (boot != null && !boot.isEmpty()) {
            for (String line : Files.readAllLines(Paths.get(boot), StandardCharsets.UTF_8)) {
                if (!line.trim().isEmpty()) { Rule rule = new Rule(query(line.trim())); RULES.put(rule.id, rule); }
            }
        }
        AgentBuilder.Listener listener = new AgentBuilder.Listener.Adapter() {
            @Override public void onTransformation(TypeDescription type, ClassLoader loader, JavaModule module,
                    boolean loaded, DynamicType dynamicType) { TRANSFORMED.add(type.getName()); }
            @Override public void onError(String name, ClassLoader loader, JavaModule module, boolean loaded, Throwable error) {
                ERRORS.add(name + ":" + error.getClass().getName() + ":" + error.getMessage());
            }
        };
        new AgentBuilder.Default().disableClassFormatChanges().with(listener)
            .type(namedOneOf("com.stayora.reserve.booking.BookingHold", "com.stayora.reserve.booking.BookingService",
                "com.stayora.reserve.booking.BookingPlacement",
                "com.stayora.reserve.booking.RoomRebuild", "com.stayora.reserve.booking.OrderLifecycle",
                "com.stayora.reserve.booking.OrderLocation", "com.stayora.reserve.booking.OrderArchive",
                "com.stayora.common.messaging.Outbox", "com.stayora.common.messaging.RocketEvents",
                "com.stayora.pay.PaymentStore", "com.stayora.pay.PaymentController", "com.stayora.hotel.HotelCache"))
            .transform((builder, type, loader, module) -> builder
                .visit(Advice.to(RegularAdvice.class).on(isMethod().and(not(isAbstract())).and(not(isNative()))
                    .and(not(namedOneOf("consumeBatch", "invalidateLocal", "invalidate")))))
                .visit(Advice.to(SkipAdvice.class).on(isMethod().and(returns(void.class))
                    .and(namedOneOf("consumeBatch", "invalidateLocal", "invalidate")))))
            .type(named("org.springframework.jdbc.core.JdbcTemplate"))
            .transform((builder, type, loader, module) -> builder.visit(Advice.to(SqlAdvice.class)
                .on(named("update").and(returns(int.class)).and(takesArgument(0, String.class)))))
            .type(named("org.apache.rocketmq.client.impl.MQClientAPIImpl"))
            .transform((builder, type, loader, module) -> builder.visit(Advice.to(SendBackAdvice.class)
                .on(named("consumerSendMessageBack").and(takesArguments(6)).and(takesArgument(5, int.class)))))
            .installOn(instrumentation);
        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", Integer.parseInt(arguments)), 16);
        server.createContext("/", FaultAgent::control);
        server.setExecutor(Executors.newFixedThreadPool(3, r -> { Thread t = new Thread(r, "fault-control"); t.setDaemon(true); return t; }));
        server.start();
    }

    public static final class RegularAdvice {
        @Advice.OnMethodEnter public static void enter(@Advice.Origin("#t.#m") String point,
                @Advice.This(optional=true) Object target, @Advice.AllArguments Object[] arguments) {
            hit(point + "@enter", target, arguments, null);
        }
        @Advice.OnMethodExit(onThrowable=Throwable.class) public static void exit(@Advice.Origin("#t.#m") String point,
                @Advice.This(optional=true) Object target, @Advice.AllArguments Object[] arguments,
                @Advice.Thrown Throwable failure) {
            if (failure == null) { hit(point + "@exit", target, arguments, null); }
        }
    }

    public static final class SkipAdvice {
        @Advice.OnMethodEnter(skipOn=Advice.OnNonDefaultValue.class)
        public static boolean enter(@Advice.Origin("#t.#m") String point, @Advice.This Object target,
                @Advice.AllArguments Object[] arguments) { return hit(point + "@enter", target, arguments, null); }
        @Advice.OnMethodExit(onThrowable=Throwable.class) public static void exit(@Advice.Origin("#t.#m") String point,
                @Advice.This Object target, @Advice.AllArguments Object[] arguments, @Advice.Thrown Throwable failure) {
            if (failure == null) { hit(point + "@exit", target, arguments, null); }
        }
    }

    public static final class SqlAdvice {
        @Advice.OnMethodExit public static void exit(@Advice.Origin("#t.#m") String point,
                @Advice.This Object target, @Advice.AllArguments Object[] arguments, @Advice.Return int rows) {
            hit(point + "@exit", target, arguments, rows);
        }
    }

    public static final class SendBackAdvice {
        @Advice.OnMethodEnter public static void enter(@Advice.Argument(1) Object message,
                @Advice.Argument(2) String group, @Advice.Argument(value=5, readOnly=false) int maximum) {
            if (requestExhaustion(message, group, maximum)) { maximum = 0; }
        }
    }

    /** Broker reloads the stored message by offset, so changing only the client counter cannot exhaust it. */
    public static boolean requestExhaustion(Object message, String group, int maximum) {
        try {
            String id = (String)message.getClass().getMethod("getUserProperty", String.class).invoke(message, EXHAUST_RULE);
            Rule rule = id == null ? null : RULES.get(id);
            if (rule == null || !"EXHAUST".equals(rule.action) || rule.hits.get() == 0
                    || !group.equals(rule.match.get("1.group"))) { return false; }
            Map<String,Object> event = new LinkedHashMap<>();
            event.put("sequence", SEQUENCE.incrementAndGet()); event.put("timeMs", System.currentTimeMillis());
            event.put("rule", id); event.put("action", "EXHAUST_REQUEST");
            event.put("point", "org.apache.rocketmq.client.impl.MQClientAPIImpl.consumerSendMessageBack@enter");
            event.put("consumerGroup", group); event.put("originalMaxReconsumeTimes", maximum);
            event.put("requestedMaxReconsumeTimes", 0);
            event.put("eventId", message.getClass().getMethod("getKeys").invoke(message));
            EVENTS.add(event);
            return true;
        } catch (ReflectiveOperationException error) { throw new IllegalStateException(error); }
    }

    public static boolean hit(String point, Object target, Object[] arguments, Object rows) {
        for (Rule rule : RULES.values()) {
            if (!rule.point.equals(point) || !rule.matches(target, arguments)) { continue; }
            int number = rule.claim();
            if (number == 0) { continue; }
            Map<String,Object> event = new LinkedHashMap<>();
            event.put("sequence", SEQUENCE.incrementAndGet()); event.put("timeMs", System.currentTimeMillis());
            event.put("rule", rule.id); event.put("point", point); event.put("action", rule.action);
            event.put("hit", number); if (rows != null) { event.put("updatedRows", rows); }
            EVENTS.add(event);
            if ("BLOCK".equals(rule.action)) {
                try {
                    if (!rule.release.await(90, TimeUnit.SECONDS)) { throw new IllegalStateException("Fault barrier deadline: " + rule.id); }
                } catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IllegalStateException(error); }
            } else if ("THROW".equals(rule.action)) {
                if ("redis".equals(rule.exception)) {
                    try {
                        ClassLoader loader = Thread.currentThread().getContextClassLoader();
                        throw (RuntimeException)Class.forName("redis.clients.jedis.exceptions.JedisConnectionException", true, loader)
                            .getConstructor(String.class).newInstance("Acceptance: Lua result lost after execution");
                    } catch (ReflectiveOperationException error) { throw new IllegalStateException(error); }
                }
                throw new IllegalStateException("Acceptance fault: " + rule.id);
            } else if ("EXHAUST".equals(rule.action)) {
                try {
                    arguments[0].getClass().getMethod("setReconsumeTimes", int.class).invoke(arguments[0], 5);
                    arguments[0].getClass().getMethod("putUserProperty", String.class, String.class)
                        .invoke(arguments[0], EXHAUST_RULE, rule.id);
                }
                catch (ReflectiveOperationException error) { throw new IllegalStateException(error); }
            }
            if ("SKIP".equals(rule.action)) { return true; }
        }
        return false;
    }

    public static final class Rule {
        public final String id, point, action, exception;
        public final int limit;
        public final Map<String,String> match = new LinkedHashMap<>();
        public final AtomicInteger hits = new AtomicInteger();
        public final CountDownLatch release = new CountDownLatch(1);
        Rule(Map<String,String> values) {
            id = required(values, "id"); point = required(values, "point"); action = required(values, "action");
            exception = values.get("exception"); limit = Integer.parseInt(values.getOrDefault("limit", "1"));
            if (!Arrays.asList("BLOCK", "THROW", "SKIP", "OBSERVE", "EXHAUST").contains(action)
                    || limit < 1 || limit > 10000 || !point.startsWith("com.stayora.")
                        && !point.equals("org.springframework.jdbc.core.JdbcTemplate.update@exit")) {
                throw new IllegalArgumentException("Unsupported fault rule");
            }
            for (Map.Entry<String,String> value : values.entrySet()) {
                if (value.getKey().startsWith("m.")) { match.put(value.getKey().substring(2), value.getValue()); }
            }
            if ("EXHAUST".equals(action) && (!point.equals("com.stayora.common.messaging.RocketEvents.consume@enter")
                    || !match.containsKey("1.group"))) { throw new IllegalArgumentException("Exhaustion requires an exact consumer group"); }
        }
        int claim() {
            for (;;) { int n = hits.get(); if (n >= limit) { return 0; } if (hits.compareAndSet(n, n + 1)) { return n + 1; } }
        }
        boolean matches(Object target, Object[] arguments) {
            for (Map.Entry<String,String> condition : match.entrySet()) {
                String[] path = condition.getKey().split("\\.");
                Object value;
                try { value = "this".equals(path[0]) ? target : arguments[Integer.parseInt(path[0])]; }
                catch (RuntimeException error) { return false; }
                if (!matchValue(value, path, 1, condition.getValue())) { return false; }
            }
            return true;
        }
    }

    public static boolean matchValue(Object value, String[] path, int at, String expected) {
        if (at == path.length) {
            String actual = String.valueOf(value);
            return expected.startsWith("contains:") ? actual.contains(expected.substring(9)) : actual.equals(expected);
        }
        if (value == null) { return false; }
        if (value instanceof Iterable<?>) {
            for (Object element : (Iterable<?>)value) { if (matchValue(element, path, at, expected)) { return true; } }
            return false;
        }
        String field = path[at];
        try {
            Object next = null; boolean found = false;
            for (Class<?> type = value.getClass(); type != null; type = type.getSuperclass()) {
                try { Field f = type.getDeclaredField(field); f.setAccessible(true); next = f.get(value); found = true; break; }
                catch (NoSuchFieldException ignored) { }
            }
            if (!found) {
                for (String method : Arrays.asList(field, "get" + Character.toUpperCase(field.charAt(0)) + field.substring(1))) {
                    try { Method m = value.getClass().getMethod(method); m.setAccessible(true); next = m.invoke(value); found = true; break; }
                    catch (NoSuchMethodException ignored) { }
                }
            }
            return found && matchValue(next, path, at + 1, expected);
        } catch (ReflectiveOperationException | RuntimeException error) { return false; }
    }

    private static void control(HttpExchange exchange) throws IOException {
        int code = 200; Object body;
        try {
            if (!secret.equals(exchange.getRequestHeaders().getFirst("X-Fault-Token"))) { code = 403; body = "forbidden"; }
            else if ("/status".equals(exchange.getRequestURI().getPath())) {
                Map<String,Object> state = new LinkedHashMap<>();
                state.put("transformed", TRANSFORMED); state.put("errors", ERRORS); state.put("events", EVENTS);
                Map<String,Integer> hits = new TreeMap<>(); RULES.forEach((id, rule) -> hits.put(id, rule.hits.get()));
                state.put("hits", hits); body = state;
            } else if (!"POST".equals(exchange.getRequestMethod())) { code = 405; body = "POST required"; }
            else {
                Map<String,String> values = query(exchange.getRequestURI().getRawQuery());
                if ("/arm".equals(exchange.getRequestURI().getPath())) {
                    Rule rule = new Rule(values);
                    if (RULES.putIfAbsent(rule.id, rule) != null) { throw new IllegalArgumentException("Rule ID already exists"); }
                    body = Collections.singletonMap("armed", rule.id);
                } else if ("/release".equals(exchange.getRequestURI().getPath())) {
                    Rule rule = RULES.get(required(values, "id"));
                    if (rule == null) { throw new IllegalArgumentException("Unknown rule"); }
                    rule.release.countDown(); body = Collections.singletonMap("released", rule.id);
                } else if ("/clear".equals(exchange.getRequestURI().getPath())) {
                    RULES.values().forEach(r -> r.release.countDown()); RULES.clear(); body = "cleared";
                } else { code = 404; body = "unknown route"; }
            }
        } catch (RuntimeException error) { code = 400; body = error.getClass().getSimpleName(); }
        byte[] bytes = json(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json"); exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) { output.write(bytes); }
    }

    private static String required(Map<String,String> values, String key) {
        String value = values.get(key); if (value == null || value.isEmpty()) { throw new IllegalArgumentException(key); } return value;
    }
    private static Map<String,String> query(String text) throws UnsupportedEncodingException {
        Map<String,String> values = new LinkedHashMap<>();
        if (text != null) { for (String part : text.split("&")) {
            String[] pair = part.split("=", 2); values.put(URLDecoder.decode(pair[0], "UTF-8"), URLDecoder.decode(pair.length == 1 ? "" : pair[1], "UTF-8"));
        } } return values;
    }
    private static String quote(String value) {
        StringBuilder text = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            if (c == '"' || c == '\\') { text.append('\\').append(c); }
            else if (c < 32) { text.append(String.format("\\u%04x", (int)c)); } else { text.append(c); }
        } return text.append('"').toString();
    }
    private static String json(Object value) {
        if (value == null || value instanceof Number || value instanceof Boolean) { return String.valueOf(value); }
        if (value instanceof Map<?,?>) {
            List<String> parts = new ArrayList<>(); ((Map<?,?>)value).forEach((k,v) -> parts.add(quote(String.valueOf(k)) + ":" + json(v)));
            return "{" + String.join(",", parts) + "}";
        }
        if (value instanceof Iterable<?>) {
            List<String> parts = new ArrayList<>(); for (Object item : (Iterable<?>)value) { parts.add(json(item)); }
            return "[" + String.join(",", parts) + "]";
        }
        return quote(String.valueOf(value));
    }
}
