import darpan.facade.common.ConnectionBin
import darpan.facade.common.FacadeSupport
import darpan.facade.common.TenantAccessSupport
import darpan.facade.common.TenantScopedFinder
import darpan.hotwax.oms.OmsScriptServiceSupport

import static darpan.common.ValueSupport.normalize

/**
 * DAR-BE-420: brings a binned HotWax OMS config back from the bin, with its kept data and endpoint settings. Owner only; one
 * answer for missing, foreign and not binned (no cross-tenant existence oracle). The automations its delete paused stay
 * paused, so a restore never fires a run.
 */
String configId = normalize(omsRestSourceConfigId)
restored = false
if (!configId) ec.message.addError("HotWax OMS REST source config ID is required.")

def config = null
if (!ec.message.hasError()) {
    config = TenantScopedFinder.findGlobalUnscoped(ec, OmsScriptServiceSupport.CONFIG_ENTITY_NAME,
            "restore#HotWaxOmsRestSourceConfig existence check; TenantAccessSupport.canAccessTenantRecord gates owner-only access next (DAR-BE-420)")
            .condition("omsRestSourceConfigId", configId).useCache(false).one()
    if (!TenantAccessSupport.canAccessTenantRecord(ec, config) || !ConnectionBin.isBinned(config)) {
        ec.message.addError("HotWax OMS REST source config '${configId}' was not found in the bin.")
    }
}
if (!ec.message.hasError()) {
    TenantAccessSupport.requireActiveTenantRunAccess(ec, "Your active tenant only has view access for OMS source settings.")
}
if (!ec.message.hasError()) {
    restored = ConnectionBin.binRow(ec, OmsScriptServiceSupport.CONFIG_ENTITY_NAME, "omsRestSourceConfigId", configId,
            normalize(config.companyUserGroupId), false)
    ec.message.addMessage("Restored HotWax OMS REST source config ${configId}. Its automations stay paused until you resume them.")
}

Map envelope = FacadeSupport.envelope(ec)
ok = envelope.ok
messages = envelope.messages
errors = envelope.errors
