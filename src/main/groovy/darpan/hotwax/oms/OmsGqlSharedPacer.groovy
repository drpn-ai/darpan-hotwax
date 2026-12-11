package darpan.hotwax.oms

import darpan.datasource.PacedTurn
import darpan.datasource.SharedPacer
import darpan.peak.PeakReadPolicy

/**
 * DAR-BE-308 T3 (ex DAR-BE-331). The HotWax share for data-defined reads (limits.sharedPacing "HOTWAX"): the same
 * OmsGqlTenantPacer, per (OMS URL, tenant), that the coded OmsGqlClient spends, so a coded read and a data-defined read
 * of one tenant draw on one share while both run. The tenant is the connection's owner, as OmsGqlClient's is; no peak
 * period, or a share of 100, is no turn at all.
 */
class OmsGqlSharedPacer implements SharedPacer {
    static final String KEY = "HOTWAX"

    @Override
    PacedTurn turnFor(Map connectionRecord, String url) {
        String tenant = connectionRecord?.get("companyUserGroupId")?.toString()?.trim() ?: null
        Integer share = tenant ? PeakReadPolicy.limitsFor(tenant).hotwaxSharePct : null
        if (share == null || share >= 100) return null
        OmsGqlTenantPacer pacer = OmsGqlTenantPacer.forKey(url, tenant)
        int pct = share
        return new PacedTurn() {
            @Override
            long waitMillis(int reservation, double restoreRate, double maximum) {
                return pacer.sleepMillisFor(reservation, restoreRate, maximum, pct)
            }

            @Override
            void settle(int reservation, Map answerBody) {
                pacer.settle(reservation, (Map) answerBody?.get("extensions"))
            }
        }
    }
}
