import darpan.hotwax.oms.OmsGqlClient
import darpan.hotwax.oms.OmsGqlOrderPageSource
import darpan.hotwax.oms.OmsExtractSupport
import darpan.hotwax.oms.OmsOpenOrderSnapshotStore
import darpan.hotwax.oms.OmsScriptServiceSupport

// Service edge for OMS order items at UNIT grain over GraphQL (DAR-BE-116; the REST read it replaced was retired by
// DAR-BE-052). The unit record is OmsOrderLineUnitSupport's; the pages come from OmsGqlOrderPageSource (orders with
// their ship groups, items by orderId in batches). The shared gate, work file, progress heartbeat and final move live in OmsScriptServiceSupport.runExtract.
// DAR-BE-318: no source filters and so no excluded-records side file here; Keep runs in Spark over the file, and darpan
// writes the side file (the connector row's excludedRecordsSidecar).
OmsScriptServiceSupport.runExtract(ec, context, [
        requiredSystemEnumId  : "OMS_ORDER_ITEMS_GQL",
        workFilePrefix        : "oms-gql-order-items-extract-",
        extract               : { Map a ->
            // Exchange exclusion OFF and items without a Shopify id KEPT, because the
            // NetSuite hops key on the OMS order. orderStatusIds and other window fields are refused by the
            // GraphQL page source rather than ignored.
            Map extractOptions = [
                    emitGrain             : "ORDER_LINE_UNIT",
                    windowFieldName       : windowFieldName?.toString()?.trim() ?: null,
                    applyExchangeExclusion: false,
                    requireShopifyLineId  : false,
                    orderStatusIds        : (orderStatusIds instanceof List) ? (List) orderStatusIds : null,
            ]
            // DAR-BE-455: today's open-order snapshot first (takeChangeMark), and for a read of what changed (changedSince
            // with changeMarkSince) the orders that changed since the basis snapshots, read by orderId.
            Map mark = OmsOpenOrderSnapshotStore.forExtract(ec, context, a.sourceConfig, a.sourceConfig.omsRestSourceConfigId as String)
            if (mark.errors) return [errors: mark.errors, warnings: [], requestMetadata: [:], recordCount: 0, dataAvailable: false]
            context.put("changeMark", mark.changeMark)
            // DAR-BE-318 (Ruling 3b2b-10): each unit carries the order fields its Keep reads that it lacks.
            Map result = OmsExtractSupport.extractOrdersToFile(a.sourceConfig, windowStart, windowEnd, a.workFile,
                    null, a.pageProgressListener, (keepRuleFields instanceof List) ? (List) keepRuleFields : null, extractOptions,
                    OmsGqlOrderPageSource.fetcher(new OmsGqlClient(OmsExtractSupport.toPlainMap(a.sourceConfig)),
                            // DAR-BE-119: an audit re-checking older open findings reads their orders by orderId.
                            [lookupKeys: (lookupKeys instanceof List) ? (List) lookupKeys : null, lookupKeyField: lookupKeyField,
                             // DAR-BE-356 / DAR-BE-455: an audit's read of the window's orders that changed since its last read.
                             changedOrderIds: mark.changedOrderIds]))
            return mark.warnings ? result + [warnings: ((List) (result.warnings ?: [])) + (List) mark.warnings] : result
        },
        afterExtract          : { ->
            int keptNullShopifyIdCount = (requestMetadata?.keptNullShopifyIdCount ?: 0) as int
            if (keptNullShopifyIdCount > 0) {
                warnings = warnings + ["${keptNullShopifyIdCount} order item(s) had no Shopify order or line id; they were compared with it left empty.".toString()]
            }
        },
])
