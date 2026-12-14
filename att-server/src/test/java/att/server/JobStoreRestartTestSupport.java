package att.server;

import java.sql.Connection;
import java.sql.Statement;
import java.util.Properties;

/** Explicitly closes a test-owned H2 file database between restart phases. */
final class JobStoreRestartTestSupport {
    private JobStoreRestartTestSupport() { }

    static void shutdown(ServerConfig config) throws Exception {
        String url = "jdbc:h2:file:"
                + config.dataDir.resolve("db/att-server").toString().replace('\\', '/')
                + ";DB_CLOSE_ON_EXIT=FALSE;AUTO_SERVER=FALSE;WRITE_DELAY=0";
        Properties properties = new Properties();
        properties.setProperty("user", "sa");
        properties.setProperty("password", "");
        java.sql.Driver driver = org.h2.Driver.load();
        try (Connection connection = driver.connect(url, properties)) {
            if (connection == null) throw new IllegalStateException("H2 did not accept the restart database URL");
            try (Statement statement = connection.createStatement()) {
                statement.execute("SHUTDOWN");
            }
        }
    }
}
