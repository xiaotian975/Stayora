package com.stayora.reserve.booking;

import com.sun.net.httpserver.HttpServer;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.sql.ResultSet;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.Test;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.jdbc.core.*;
import org.springframework.transaction.support.*;
import static org.junit.Assert.*;

public class OrderEffectsClaimTest {
    @Test(timeout=15000) public void twoOwnersReadingTheSameCommandOnlyCallThePaymentPeerOnce() throws Exception {
        AtomicInteger calls=new AtomicInteger();
        HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),8);
        server.createContext("/",exchange->{try{calls.incrementAndGet();exchange.sendResponseHeaders(204,-1);}finally{exchange.close();}});
        server.start();ExecutorService workers=Executors.newFixedThreadPool(2);
        try {
            ClaimJdbc jdbc=new ClaimJdbc();
            TransactionTemplate tx=new TransactionTemplate(){@Override public <T>T execute(TransactionCallback<T> action){return null;}};
            String address="http://127.0.0.1:"+server.getAddress().getPort();
            OrderEffects a=new OrderEffects(jdbc,null,new RestTemplateBuilder(),tx,null,null,address,"12345678901234567890123456789012");
            OrderEffects b=new OrderEffects(jdbc,null,new RestTemplateBuilder(),tx,null,null,address,"12345678901234567890123456789012");
            Future<Integer> first=workers.submit(a::deliverReady),second=workers.submit(b::deliverReady);
            assertEquals(1,first.get(10,TimeUnit.SECONDS)+second.get(10,TimeUnit.SECONDS));
            assertEquals(1,calls.get());
        } finally {workers.shutdownNow();server.stop(0);}
    }
    private static final class ClaimJdbc extends JdbcTemplate {
        final AtomicBoolean claimed=new AtomicBoolean();final CountDownLatch readers=new CountDownLatch(2);
        final ThreadLocal<Boolean> read=ThreadLocal.withInitial(()->false);
        @Override public <T>T queryForObject(String sql,Class<T> type){return type.cast(Long.valueOf(1000));}
        @Override public <T>List<T> query(String sql,RowMapper<T> mapper,Object... arguments) {
            if(read.get())return Collections.emptyList();read.set(true);readers.countDown();
            try {
                if(!readers.await(3,TimeUnit.SECONDS))throw new AssertionError("Both owners must read before either claims");
                ResultSet row=(ResultSet)Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{ResultSet.class},(proxy,method,args)->{
                    if(method.getName().equals("getLong"))return 1L;
                    if(method.getName().equals("getInt"))return 0;
                    if(method.getName().equals("getString"))return "effect_type".equals(args[0])?"CLOSE_PAYMENT":("order_no".equals(args[0])?"same-owned-order":null);
                    throw new UnsupportedOperationException(method.getName());
                });
                return Collections.singletonList(mapper.mapRow(row,0));
            } catch(Exception failure){throw new IllegalStateException(failure);}
        }
        @Override public int update(String sql,Object... arguments) {
            if(!sql.startsWith("UPDATE order_effect SET next_attempt_ms="))throw new AssertionError(sql);
            return claimed.compareAndSet(false,true)?1:0;
        }
    }
}
