import darpan.hotwax.oms.OmsOpenOrderSnapshotStore
import darpan.hotwax.oms.OmsScriptServiceSupport

// DAR-BE-320 / DAR-BE-455. The HotWax orders that changed since the basis read's open-order snapshots (changeMarkSince):
// gone from them (completed or cancelled since) or with a line moved, against today's snapshot of the window from
// changeMarkFromDate (else the first basis's), taken or reused, which is answered as changeMark.
ok = false
orderIds = []
changeMark = null
calls = 0
errors = []

Map gate = OmsScriptServiceSupport.gateConfig(ec, omsRestSourceConfigId, companyUserGroupId, "OMS_GQL")
if (!gate.usable) { errors = gate.errors; return }

Map result = OmsOpenOrderSnapshotStore.changedSince(ec, gate.sourceConfig, (String) gate.configId,
        OmsOpenOrderSnapshotStore.tenantOf(ec, companyUserGroupId), OmsOpenOrderSnapshotStore.marks(changeMarkSince),
        changeMarkFromDate != null ? ((java.util.Date) changeMarkFromDate).time : null, System.currentTimeMillis())
ok = result.ok
orderIds = result.orderIds ?: []
changeMark = result.changeMark
calls = result.calls ?: 0
errors = result.errors ?: []
