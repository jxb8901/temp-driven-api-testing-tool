package att.server;

import org.junit.jupiter.api.Test;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import static org.junit.jupiter.api.Assertions.*;

class JobStoreRollbackTest {
    @Test void rollbackFailureIsSuppressedOnTheOriginalFailure() {
        SQLException primary = new SQLException("transaction failed");
        SQLException rollback = new SQLException("rollback failed");
        Connection connection = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    if ("rollback".equals(method.getName())) throw rollback;
                    throw new UnsupportedOperationException(method.getName());
                });
        JobStore.rollbackPreservingFailure(connection, primary);
        assertArrayEquals(new Throwable[]{rollback}, primary.getSuppressed());
    }
}
