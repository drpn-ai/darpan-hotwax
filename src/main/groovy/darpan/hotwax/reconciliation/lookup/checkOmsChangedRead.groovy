import darpan.hotwax.oms.OmsChangedReadSupport
import darpan.hotwax.oms.OmsScriptServiceSupport

// DAR-BE-455. Whether this HotWax connection can say which orders changed (OmsChangedReadSupport.check).
ok = false
canReadChanged = null
lookbackDays = OmsChangedReadSupport.DEFAULT_LOOKBACK_DAYS
reason = null
errors = []

Map gate = OmsScriptServiceSupport.gateConfig(ec, omsRestSourceConfigId, companyUserGroupId, systemEnumId ?: "OMS_GQL")
if (!gate.usable) { errors = gate.errors; return }

Map result = OmsChangedReadSupport.check(gate.sourceConfig, System.currentTimeMillis())
ok = result.ok
canReadChanged = result.canReadChanged
lookbackDays = result.lookbackDays
reason = result.reason
errors = result.errors ?: []
