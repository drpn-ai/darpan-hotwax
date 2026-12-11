package darpan.hotwax.oms

import darpan.datasource.ChangeReader

/**
 * DAR-BE-308 T4 (DAR-BE-356 / DAR-BE-455 ported). The HotWax change reader for the order items and orders definitions
 * (changeRead {reader: "HOTWAX_OPEN_ORDERS"}): the open-order snapshots the coded order extracts take and compare
 * (OmsOpenOrderSnapshotStore.forExtract), unchanged: takeChangeMark takes or reuses today's snapshot, and a read by change
 * names the window's orders that left a basis snapshot or changed since. Core reads them by orderId within the window.
 */
class OmsOpenOrderChangeReader implements ChangeReader {
    static final String KEY = "HOTWAX_OPEN_ORDERS"

    @Override
    Map read(def ec, Map context, Map connectionRecord, String configId) {
        Map answer = OmsOpenOrderSnapshotStore.forExtract(ec, context, connectionRecord, configId)
        return [errors: answer.errors ?: [], warnings: answer.warnings ?: [], changedKeys: answer.changedOrderIds,
                changeMark: answer.changeMark]
    }
}
