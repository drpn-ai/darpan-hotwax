import darpan.facade.common.ConnectionBin
import darpan.facade.common.FacadeSupport
import darpan.facade.common.SharedConfigAccessSupport
import darpan.facade.common.TenantAccessSupport
import darpan.facade.common.TenantScopedFinder
import darpan.hotwax.oms.OmsExtractSupport

import static darpan.common.ValueSupport.normalize
import static darpan.common.ValueSupport.normalizeInt

// DAR-BE-455: the one connection field an operator (and their CLI) may change outside the app's connection form. Gated as
// save#HotWaxOmsRestSourceConfig is: run access on the active tenant, a connection it owns or was granted, a binned one
// answering "not found". Writes only changedReadLookbackDays (and lastUpdatedDate), pinned to the row's owner; reads and
// answers no credential.
final String ENTITY_NAME = "darpan.hotwax.HotWaxOmsRestSourceConfig"
final String WHY = "DAR-BE-455: the look-back write reads the named row, then checks it against the active tenant (owner or grant)"
String configIdValue = normalize(omsRestSourceConfigId)
Integer daysValue = normalizeInt(changedReadLookbackDays, null)
String activeTenantUserGroupId = TenantAccessSupport.currentActiveTenantUserGroupId(ec)
changedReadLookbackDays = null

if (!TenantAccessSupport.requireActiveTenantRunAccess(ec)) {
    Map envelope = FacadeSupport.envelope(ec)
    ok = envelope.ok
    messages = envelope.messages
    errors = envelope.errors
    return
}

if (daysValue == null || daysValue < 1 || daysValue > 31) ec.message.addError("Changed-read look-back must be 1 to 31 days.")

if (!ec.message.hasError()) {
    def existingConfig = configIdValue ? TenantScopedFinder.findGlobalUnscoped(ec, ENTITY_NAME, WHY)
            .condition("omsRestSourceConfigId", configIdValue).useCache(false).one() : null
    if (ConnectionBin.isBinned(existingConfig)) existingConfig = null
    boolean isSharedPeer = existingConfig != null && SharedConfigAccessSupport.isSharedWithTenant(
            ec, SharedConfigAccessSupport.CONFIG_TYPE_HOTWAX_OMS, configIdValue, activeTenantUserGroupId)
    try {
        OmsExtractSupport.requireWritableTenantConfig(
                existingConfig ? [companyUserGroupId: existingConfig.companyUserGroupId] : null,
                activeTenantUserGroupId, TenantAccessSupport.hasActiveTenantRunAccessLive(ec), isSharedPeer)
        if (existingConfig == null) ec.message.addError("Requested OMS source config was not found.")
    } catch (IllegalArgumentException e) {
        ec.message.addError(e.message)
    }

    if (!ec.message.hasError()) {
        // Pinned to the owner, as ConnectionBin.binRow is: the update matches no row of another tenant.
        TenantScopedFinder.findGlobalUnscoped(ec, ENTITY_NAME, WHY)
                .condition("omsRestSourceConfigId", configIdValue)
                .condition("companyUserGroupId", existingConfig.companyUserGroupId)
                .updateAll([changedReadLookbackDays: daysValue, lastUpdatedDate: ec.user.nowTimestamp])
        changedReadLookbackDays = daysValue
        ec.message.addMessage("OMS source config ${configIdValue} reads ${daysValue} more days when HotWax cannot say what changed.")
    }
}

Map envelope = FacadeSupport.envelope(ec)
ok = envelope.ok
messages = envelope.messages
errors = envelope.errors
