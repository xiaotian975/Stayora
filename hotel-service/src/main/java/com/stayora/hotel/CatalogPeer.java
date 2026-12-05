package com.stayora.hotel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stayora.common.catalog.Availability;
import com.stayora.common.security.SharedSecrets;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.time.LocalDate;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.annotation.PreDestroy;
import org.apache.http.ConnectionClosedException;
import org.apache.http.NoHttpResponseException;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

@Component
class CatalogPeer {
    private static final Logger LOG = LoggerFactory.getLogger(CatalogPeer.class);
    private static final String CATALOG_KEY = "X-Stayora-Catalog-Key";
    private static final int READ_BUDGET_MS = 2400;
    private static final int ATTEMPT_TIMEOUT_MS = 900;

    private final String address;
    private final String key;
    private final ObjectMapper json;
    private final CloseableHttpClient client;
    private final ScheduledThreadPoolExecutor deadlines;
    private final RestTemplate writes;

    @Autowired
    CatalogPeer(ObjectMapper json, RestTemplateBuilder builder,
                @Value("${STAYORA_RESERVE_URL:http://127.0.0.1:18183}") String address,
                @Value("${STAYORA_CATALOG_SECRET:}") String key) {
        this(json, builder, address, key, HttpClients.custom().disableAutomaticRetries().disableRedirectHandling()
                .setMaxConnTotal(32).setMaxConnPerRoute(32).build());
    }

    CatalogPeer(ObjectMapper json, RestTemplateBuilder builder, String address, String key,
                CloseableHttpClient client) {
        SharedSecrets.requireKey(key, "STAYORA_CATALOG_SECRET");
        this.json = json;
        this.address = address;
        this.key = key;
        this.client = client;
        this.deadlines = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, "catalog-read-deadline");
            thread.setDaemon(true);
            return thread;
        });
        deadlines.setRemoveOnCancelPolicy(true);
        HttpComponentsClientHttpRequestFactory factory = new HttpComponentsClientHttpRequestFactory(client);
        factory.setConnectionRequestTimeout(500);
        factory.setConnectTimeout(2000);
        factory.setReadTimeout(3000);
        writes = builder.rootUri(address).defaultHeader(CATALOG_KEY, key)
                .requestFactory(() -> factory).errorHandler(new DefaultResponseErrorHandler() {
                    @Override
                    protected boolean hasError(HttpStatus status) {
                        return !status.is2xxSuccessful();
                    }
                }).build();
    }

    RestTemplate writes() {
        return writes;
    }

    Availability availability(long type, LocalDate from, LocalDate to, boolean stay) {
        URI uri = UriComponentsBuilder.fromHttpUrl(address)
                .pathSegment("internal", "catalog", "room-types", "{id}", "availability")
                .queryParam("startDate", from).queryParam("endDate", to).queryParam("stay", stay)
                .buildAndExpand(type).toUri();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(READ_BUDGET_MS);
        int attempts = 0;
        try {
            while (true) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    throw unavailable(null);
                }
                attempts++;
                try {
                    return read(uri, remaining, Availability.class);
                } catch (IOException failure) {
                    if (attempts >= 2 || !transientTransport(failure)) {
                        throw unavailable(failure);
                    }
                }
            }
        } finally {
            LOG.debug("Room availability query roomTypeId={} attempts={}", type, attempts);
        }
    }

    com.fasterxml.jackson.databind.node.ObjectNode quote(long type,com.stayora.common.catalog.StayPlan plan) {
        org.springframework.web.util.UriComponentsBuilder uri=UriComponentsBuilder.fromHttpUrl(address)
                .pathSegment("internal","catalog","room-types","{id}","quote")
                .queryParam("bookingType",plan.bookingType).queryParam("adults",plan.adults).queryParam("children",plan.children)
                .queryParam("checkInDate",plan.checkInDate).queryParam("checkOutDate",plan.checkOutDate);
        if("HOURLY".equals(plan.bookingType)) uri.queryParam("startTime",plan.startTime).queryParam("hours",plan.hours);
        URI target=uri.buildAndExpand(type).toUri();
        long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(READ_BUDGET_MS);
        int attempts=0;
        try {
            while(attempts<2) {
                long remaining=deadline-System.nanoTime(); if(remaining<=0) throw unavailable(null);
                attempts++;
                try {return read(target,remaining,com.fasterxml.jackson.databind.node.ObjectNode.class);}
                catch(IOException failure) {if(attempts==2||!transientTransport(failure)) throw unavailable(failure);}
            }
            throw unavailable(null);
        } finally {
            LOG.debug("Room quote query roomTypeId={} attempts={}",type,attempts);
        }
    }

    private <T> T read(URI uri, long remaining, Class<T> type) throws IOException {
        HttpGet get = new HttpGet(uri);
        get.setHeader(CATALOG_KEY, key);
        get.setHeader("Accept", "application/json");
        int timeout = (int) Math.min(ATTEMPT_TIMEOUT_MS, Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
        get.setConfig(RequestConfig.custom().setConnectionRequestTimeout(timeout)
                .setConnectTimeout(timeout).setSocketTimeout(timeout).build());
        AtomicBoolean timedOut = new AtomicBoolean();
        ScheduledFuture<?> abort = deadlines.schedule(() -> {
            timedOut.set(true);
            get.abort();
        },
                Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(ATTEMPT_TIMEOUT_MS)), TimeUnit.NANOSECONDS);
        try (CloseableHttpResponse response = client.execute(get)) {
            int status = response.getStatusLine().getStatusCode();
            if(type==com.fasterxml.jackson.databind.node.ObjectNode.class && status>=400 && status<500)
                throw new ResponseStatusException(HttpStatus.valueOf(status),"Stay selection unavailable");
            if (status != 200 || response.getEntity() == null) {
                throw unavailable(null);
            }
            return json.readValue(response.getEntity().getContent(), type);
        } catch (IOException failure) {
            if (timedOut.get()) {
                SocketTimeoutException timeoutFailure = new SocketTimeoutException("Catalog read deadline elapsed");
                timeoutFailure.initCause(failure);
                throw timeoutFailure;
            }
            throw failure;
        } finally {
            abort.cancel(false);
        }
    }

    private static boolean transientTransport(IOException failure) {
        return failure instanceof ConnectException || failure instanceof SocketTimeoutException
                || failure instanceof NoHttpResponseException || failure instanceof ConnectionClosedException;
    }

    private static ResponseStatusException unavailable(Throwable cause) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Availability unavailable", cause);
    }

    @PreDestroy
    void close() throws IOException {
        deadlines.shutdownNow();
        client.close();
    }
}
