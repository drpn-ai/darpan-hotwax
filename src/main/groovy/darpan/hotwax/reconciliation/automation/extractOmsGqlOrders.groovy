import darpan.hotwax.oms.OmsGqlClient
import darpan.hotwax.oms.OmsGqlOrderPageSource
import darpan.hotwax.oms.OmsExtractSupport
import darpan.hotwax.oms.OmsOpenOrderSnapshotStore
import darpan.hotwax.oms.OmsScriptServiceSupport

// Service edge for OMS sales orders over GraphQL (DAR-BE-064). The shared gate, work file, progress
// heartbeat, final move and sidecars live in OmsScriptServiceSupport.runExtract.
OmsScriptServiceSupport.runExtract(ec, context, [
        requiredSystemEnumId   : "OMS_GQL",
        workFilePrefix         : "oms-gql-orders-extract-",
        exchangeManifestSidecar: true,
        extract                : { Map a ->
            // DAR-BE-318: the window is orderDate and nothing else. Absent or orderDate reads as today; any other field is
            // refused before a call, never ignored.
            String windowField = windowFieldName?.toString()?.trim()
            if (windowField && windowField != "orderDate") {
                return [errors: ["The OMS GraphQL order extract windows on orderDate only, not '${windowField}'.".toString()],
                        warnings: [], requestMetadata: [:], recordCount: 0, dataAvailable: false]
            }
            // DAR-BE-455: today's open-order snapshot first (takeChangeMark), and for a read of what changed (changedSince
            // with changeMarkSince) the orders that changed since the basis snapshots, read by orderId.
            Map mark = OmsOpenOrderSnapshotStore.forExtract(ec, context, a.sourceConfig, a.sourceConfig.omsRestSourceConfigId as String)
            if (mark.errors) return [errors: mark.errors, warnings: [], requestMetadata: [:], recordCount: 0, dataAvailable: false]
            context.put("changeMark", mark.changeMark)
            // DAR-BE-064: same REST pipeline (sales orders, exchange scan, projection, sink, manifest), GraphQL pages.
            // DAR-BE-318: no source filters; the fields the side's Keep reads (keepRuleFields) are read, and Keep runs in
            // Spark over the file. DAR-BE-205: a conclusion lookup answers for every order it names, exchanges included.
            Map result = OmsExtractSupport.extractOrdersToFile(a.sourceConfig, windowStart, windowEnd, a.workFile,
                    // DAR-BE-454: a side that reads each order's items keeps them through its projection.
                    OmsExtractSupport.keptFieldsWithOptions(a.keepRecordFields, context.withOrderItems), a.pageProgressListener, (keepRuleFields instanceof List) ? (List) keepRuleFields : null,
                    // DAR-BE-345: a side that keeps exchange orders re-reads them by key flagged, as its window read
                    OmsExtractSupport.lookupExtractOptions(context.lookupKeys, context.conclusionLookup, context.keepExchangeOrders),
                    OmsGqlOrderPageSource.fetcher(new OmsGqlClient(OmsExtractSupport.toPlainMap(a.sourceConfig)),
                            // DAR-BE-120: read by key for a conclusion lookup.
                            [lookupKeys: (lookupKeys instanceof List) ? (List) lookupKeys : null, lookupKeyField: lookupKeyField,
                             // DAR-BE-356 / DAR-BE-455: an audit's read of the window's orders that changed since its last read.
                             changedOrderIds: mark.changedOrderIds,
                             // DAR-BE-239: the fields the run's rules read, selected even without a projection.
                             // DAR-BE-368: plus each order's items when the side turns on withOrderItems.
                             readFields: OmsExtractSupport.readFieldsWithOptions(readFields, context.withOrderItems)]),
                    // DAR-BE-318: a dataset refresh lists every exchange order of its 60 days; runs keep the default
                    (exchangeManifestMaxEntries as Integer) ?: OmsExtractSupport.EXCHANGE_MANIFEST_MAX_ENTRIES)
            return mark.warnings ? result + [warnings: ((List) (result.warnings ?: [])) + (List) mark.warnings] : result
        },
])
