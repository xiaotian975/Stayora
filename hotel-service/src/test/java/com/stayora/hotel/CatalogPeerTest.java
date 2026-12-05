package com.stayora.hotel;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.http.HttpHost;
import org.apache.http.HttpRequest;
import org.apache.http.HttpVersion;
import org.apache.http.NoHttpResponseException;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.conn.ClientConnectionManager;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.message.BasicHttpResponse;
import org.apache.http.params.HttpParams;
import org.apache.http.protocol.HttpContext;
import org.junit.Test;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

public class CatalogPeerTest {
    private static final LocalDate FROM = LocalDate.of(2026, 11, 20);

    @Test
    public void retriesReadOnceAfterPeerDropsConnection() throws IOException {
        AtomicInteger attempts = new AtomicInteger();
        exercise(request -> {
            assertEquals("GET", request.getRequestLine().getMethod());
            if (attempts.incrementAndGet() == 1) {
                throw new NoHttpResponseException("Connection dropped");
            }
            Reply response = new Reply(200);
            response.setEntity(new StringEntity("{\"roomTypeId\":101}"));
            return response;
        }, peer -> assertEquals(101L, peer.availability(101, FROM, FROM.plusDays(1), false).roomTypeId));
        assertEquals(2, attempts.get());
    }

    @Test
    public void leavesHttpFailuresAsSingleReadAttempts() throws IOException {
        AtomicInteger attempts = new AtomicInteger();
        exercise(request -> {
            attempts.incrementAndGet();
            return new Reply(503);
        }, peer -> {
            try {
                peer.availability(101, FROM, FROM.plusDays(1), false);
                fail("Expected service unavailable");
            } catch (ResponseStatusException failure) {
                assertEquals(503, failure.getStatus().value());
            }
        });
        assertEquals(1, attempts.get());
    }

    @Test
    public void neverResendsWriteAfterPeerDropsConnection() throws IOException {
        AtomicInteger attempts = new AtomicInteger();
        exercise(request -> {
            assertEquals("PUT", request.getRequestLine().getMethod());
            attempts.incrementAndGet();
            throw new NoHttpResponseException("Connection dropped");
        }, peer -> {
            try {
                peer.writes().put("/update", "{}");
                fail("Expected an uncertain write result");
            } catch (ResourceAccessException expected) {
                assertEquals(1, attempts.get());
            }
        });
    }

    @Test
    public void rejectsWriteRedirectAsUnapplied() throws IOException {
        exercise(request -> new Reply(307), peer -> {
            try {
                peer.writes().put("/update", "{}");
                fail("Expected write redirect to be reported as unapplied");
            } catch (RestClientResponseException expected) {
                assertEquals(307, expected.getRawStatusCode());
            }
        });
    }

    private void exercise(MockExchange exchange, java.util.function.Consumer<CatalogPeer> scenario) throws IOException {
        CloseableHttpClient transport = new CloseableHttpClient() {
            @Override protected CloseableHttpResponse doExecute(HttpHost host, HttpRequest request, HttpContext context)
                    throws IOException {
                return exchange.execute(request);
            }

            @Override public HttpParams getParams() { throw new UnsupportedOperationException(); }
            @Override public ClientConnectionManager getConnectionManager() { throw new UnsupportedOperationException(); }
            @Override public void close() {}
        };
        CatalogPeer peer = new CatalogPeer(new ObjectMapper(), new RestTemplateBuilder(), "http://127.0.0.1",
                "test-key-with-at-least-thirty-two-bytes", transport);
        try {
            scenario.accept(peer);
        } finally {
            peer.close();
        }
    }

    @Test public void quoteUsesReadOnlyGetAndRetriesOnlyTransientTransport() throws IOException {
        AtomicInteger attempts=new AtomicInteger();
        com.stayora.common.catalog.StayPlan plan=new com.stayora.common.catalog.StayPlan();
        plan.checkInDate="2026-12-15";plan.checkOutDate="2026-12-16";
        exercise(request->{
            assertEquals("GET",request.getRequestLine().getMethod());
            org.junit.Assert.assertTrue(request.getRequestLine().getUri().contains("adults=2"));
            if(attempts.incrementAndGet()==1)throw new NoHttpResponseException("drop");
            Reply response=new Reply(200);response.setEntity(new StringEntity("{\"totalMinor\":39900}"));return response;
        },peer->assertEquals(39900,peer.quote(101,plan).path("totalMinor").asInt()));
        assertEquals(2,attempts.get());
    }
    @Test public void quoteBusinessRejectionIsNeverRetried() throws IOException {
        AtomicInteger attempts=new AtomicInteger();
        com.stayora.common.catalog.StayPlan plan=new com.stayora.common.catalog.StayPlan();plan.checkInDate="2026-12-15";plan.checkOutDate="2026-12-16";
        exercise(request->{attempts.incrementAndGet();return new Reply(409);},peer->{try{peer.quote(101,plan);fail();}catch(ResponseStatusException failure){assertEquals(409,failure.getStatus().value());}});
        assertEquals(1,attempts.get());
    }

    private interface MockExchange {
        Reply execute(HttpRequest request) throws IOException;
    }

    private static final class Reply extends BasicHttpResponse implements CloseableHttpResponse {
        Reply(int status) { super(HttpVersion.HTTP_1_1, status, ""); }

        @Override public void close() {}
    }
}
