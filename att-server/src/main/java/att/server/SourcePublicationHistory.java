package att.server;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Bounded read/retention view of historical source publication audit rows. */
final class SourcePublicationHistory {
    static final int MAX_PAGE_SIZE = 100;
    static final int MAX_OFFSET = 100000;
    static final int MAX_RECORDS = 500;

    private SourcePublicationHistory() { }

    static final class Batch {
        final List<SourceFileTransaction.AuditRecord> records;
        final long total;

        Batch(List<SourceFileTransaction.AuditRecord> records, long total) {
            this.records = Collections.unmodifiableList(new ArrayList<>(records));
            this.total = total;
        }
    }
}
