import com.stayora.reserve.booking.*;
import com.stayora.common.messaging.Outbox;
import com.zaxxer.hikari.HikariDataSource;
import java.io.PrintWriter;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.util.concurrent.atomic.*;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;

public final class TransactionProbeExercise {
    private static final AtomicBoolean FAIL_COMMIT = new AtomicBoolean();
    private static final AtomicInteger COMMITS = new AtomicInteger(), ROLLBACKS = new AtomicInteger();
    public static void main(String[] args) throws Exception {
        HikariDataSource pool=new HikariDataSource();
        pool.setDataSource(new FakeDataSource()); pool.setMaximumPoolSize(1); pool.setMinimumIdle(0);
        DataSourceTransactionManager manager=new DataSourceTransactionManager(pool);
        BookingStore store=proxied(new BookingStore(), manager);
        BookingPlacement placement=proxied(new BookingPlacement(), manager);
        new BookingService(store,placement).submit(1,"not-recorded","not-recorded");
        Outbox outbox=new Outbox(new TransactionTemplate(manager));
        outbox.claimAfterAcknowledging(); outbox.sentBatch(); outbox.consumeBatch();
        Connection held=pool.getConnection();
        Thread releaser=new Thread(() -> { try { Thread.sleep(60); held.close(); } catch (Exception e) { throw new RuntimeException(e); } });
        releaser.start(); store.prepare(2,"not-recorded","not-recorded"); releaser.join();
        FAIL_COMMIT.set(true);
        try { store.prepare(-1,"not-recorded","not-recorded"); throw new AssertionError("Commit failure was swallowed"); }
        catch (TransactionSystemException expected) {
            if (!(expected.getCause() instanceof SQLException)) { throw new AssertionError("Commit cause changed",expected); }
        }
        try { store.prepare(-2,"not-recorded","not-recorded"); throw new AssertionError("Body failure was swallowed"); }
        catch (IllegalArgumentException expected) {
            if (!expected.getMessage().equals("fixture-body-failure")) { throw expected; }
        }
        if (COMMITS.get()!=7 || ROLLBACKS.get()!=1) { throw new AssertionError("Unexpected real transaction outcomes"); }
        pool.close();
        System.out.println("PASS real Hikari/Spring stages, blocked acquisition, post-body commit failure and rollback propagation");
    }
    @SuppressWarnings("unchecked") private static <T> T proxied(T target, DataSourceTransactionManager manager) {
        ProxyFactory factory=new ProxyFactory(target); factory.setProxyTargetClass(true);
        factory.addAdvice(new TransactionInterceptor(manager,new AnnotationTransactionAttributeSource()));
        return (T) factory.getProxy();
    }
    private static final class FakeDataSource implements DataSource {
        public Connection getConnection() {
            AtomicBoolean autoCommit=new AtomicBoolean(true), closed=new AtomicBoolean();
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{Connection.class},(proxy,method,args) -> {
                switch(method.getName()) {
                    case "toString": return "diagnostic-fixture";
                    case "hashCode": return System.identityHashCode(proxy);
                    case "equals": return proxy==args[0];
                    case "getAutoCommit": return autoCommit.get();
                    case "setAutoCommit": autoCommit.set((Boolean)args[0]); return null;
                    case "getTransactionIsolation": return Connection.TRANSACTION_READ_COMMITTED;
                    case "isValid": return !closed.get();
                    case "isClosed": return closed.get();
                    case "close": closed.set(true); return null;
                    case "commit": COMMITS.incrementAndGet(); Thread.sleep(12); if(FAIL_COMMIT.getAndSet(false)){throw new SQLException("fixture-commit-failure");} return null;
                    case "rollback": ROLLBACKS.incrementAndGet(); return null;
                    default:
                        if(method.getReturnType()==boolean.class){return false;}
                        if(method.getReturnType()==int.class){return 0;}
                        if(method.getReturnType()==long.class){return 0L;}
                        return null;
                }
            });
        }
        public Connection getConnection(String user,String password){return getConnection();}
        public PrintWriter getLogWriter(){return null;}
        public void setLogWriter(PrintWriter writer){}
        public void setLoginTimeout(int seconds){}
        public int getLoginTimeout(){return 0;}
        public Logger getParentLogger(){return Logger.getGlobal();}
        public <T> T unwrap(Class<T> type) throws SQLException {throw new SQLException("unsupported");}
        public boolean isWrapperFor(Class<?> type){return false;}
    }
}
