import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;

public final class Att466H2ReadOnlyAuditProbe {
    private Att466H2ReadOnlyAuditProbe() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !args[1].matches("T[A-Za-z0-9]{32}")) {
            throw new IllegalArgumentException("A safe fixture database path and synthetic transaction ID are required.");
        }
        String database = args[0].replace('\\', '/');
        String url = "jdbc:h2:file:" + database + ";IFEXISTS=TRUE;ACCESS_MODE_DATA=r";
        try (Connection connection = DriverManager.getConnection(url, "sa", "");
             PreparedStatement query = connection.prepareStatement("SELECT transaction_id,action,outcome,before_revision,after_revision,before_snapshot_id,after_snapshot_id,resources_json FROM source_publication_audit WHERE transaction_id=?")) {
            query.setString(1, args[1]);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new IllegalStateException("The seeded historical publication row is missing.");
                String output = "{"
                        + "\"transactionId\":" + quote(rows.getString(1)) + ","
                        + "\"action\":" + quote(rows.getString(2)) + ","
                        + "\"outcome\":" + quote(rows.getString(3)) + ","
                        + "\"beforeRevision\":" + quote(rows.getString(4)) + ","
                        + "\"afterRevision\":" + quote(rows.getString(5)) + ","
                        + "\"beforeSnapshotId\":" + nullableQuote(rows.getString(6)) + ","
                        + "\"afterSnapshotId\":" + nullableQuote(rows.getString(7)) + ","
                        + "\"resourcesJson\":" + quote(rows.getString(8))
                        + "}";
                if (rows.next()) throw new IllegalStateException("The historical transaction ID is not unique.");
                System.out.println(output);
            }
        }
    }

    private static String nullableQuote(String value) {
        return value == null ? "null" : quote(value);
    }

    private static String quote(String value) {
        if (value == null) return "null";
        StringBuilder result = new StringBuilder("\"");
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            switch (character) {
                case '"' -> result.append("\\\"");
                case '\\' -> result.append("\\\\");
                case '\n' -> result.append("\\n");
                case '\r' -> result.append("\\r");
                case '\t' -> result.append("\\t");
                default -> {
                    if (character < 0x20) result.append(String.format("\\u%04x", (int) character));
                    else result.append(character);
                }
            }
        }
        return result.append('"').toString();
    }
}
