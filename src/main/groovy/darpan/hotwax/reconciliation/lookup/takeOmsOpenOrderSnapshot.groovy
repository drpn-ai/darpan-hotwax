import darpan.hotwax.oms.OmsOpenOrderSnapshotStore
import darpan.hotwax.oms.OmsScriptServiceSupport

// DAR-BE-455. Today's open-order snapshot of the window from fromDate (taken, or one taken within six hours reused), for a
// read that compares nothing today but leaves the next one its basis: its id is answered as changeMark.
ok = false
changeMark = null
errors = []

Map gate = OmsScriptServiceSupport.gateConfig(ec, omsRestSourceConfigId, companyUserGroupId, "OMS_GQL")
if (!gate.usable) { errors = gate.errors; return }

Map today = OmsOpenOrderSnapshotStore.takeOrReuse(ec, gate.sourceConfig, (String) gate.configId,
        OmsOpenOrderSnapshotStore.tenantOf(ec, companyUserGroupId), ((java.util.Date) fromDate).time, System.currentTimeMillis())
ok = today.ok
changeMark = today.snapshotId
errors = today.errors ?: []
