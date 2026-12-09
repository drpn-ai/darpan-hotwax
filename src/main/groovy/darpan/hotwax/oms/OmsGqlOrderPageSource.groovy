package darpan.hotwax.oms

import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * The GraphQL page source for the ORDER-grain OMS extract (DAR-BE-064 spec D1-D4).
 *
 * Orders pages are buffered; every ASSOC_BATCH_ORDER_IDS orders (and at the end of a slice) one (paged)
 * orderItemAssocs EXCHANGE query covers the buffer, then the assembler, then OmsExtractSupport's shaper — and the
 * bundle goes to its pageConsumer. A multi-day window runs as parallel day slices (DAR-BE-116: one call
 * at a time, ~350 ms each, was the whole cost of a month-to-date audit read). Nothing about counting,
 * manifests, the exchange flag, projection or writing is re-implemented here.
 *
 * Non-sales orders are filtered SERVER-side (orderTypeId:SALES_ORDER in the search string), so
 * excludedNonSalesOrderCount reads 0; pagination records orderTypeFilteredServerSide.
 */
class OmsGqlOrderPageSource {

    /** DAR-BE-116: order ids per exchange pass. The pass is charged on its `first` slots, not on the ids. */
    static final int ASSOC_BATCH_ORDER_IDS = 1000
    static final long SLICE_MILLIS = 86400000L
    /** Parallel day slices per extract. */
    static final int CONCURRENCY = 4
    /** DRP-181: how often runEach, waiting on its workers, hands their queued pages to the consumer. */
    static final long HANDOFF_POLL_MILLIS = 200L

    /** options.lookupKeys (DAR-BE-119): read these orders by orderId instead of the window. */
    static Closure fetcher(OmsGqlClient client, Map options = [:]) {
        return { Map ctx -> fetchAll(client, ctx + (options ?: [:])) }
    }

    static Map fetchAll(OmsGqlClient client, Map ctx) {
        // DAR-BE-151: kept raw payments carry their slots-full flag.
        if (ctx.keepFieldSet != null) ctx = ctx + [keepFieldSet: OmsGqlQueries.keepWithCompanions((Set<String>) ctx.keepFieldSet)]
        Map extractOptions = (Map) (ctx.extractOptions ?: [:])
        Map pagination = [strategy: "GRAPHQL_CURSOR", pageCount: 0, totalFetched: 0, orderTypeFilteredServerSide: true,
                          paymentPreferenceSlotsFullCount: 0, exchangeAssocCalls: 0, lookupCalls: 0]
        Closure failed = { String message ->
            [errors: [message], statusCode: null, attemptCount: client.callCount, pagination: pagination, transport: "GRAPHQL"]
        }

        // Refuse what this transport cannot honour; silently ignoring any of these widens the extract.
        // OC166: a key asked twice (across chunks) would be written twice, a false duplicate key downstream
        List<String> keys = ((List<String>) ctx.lookupKeys)?.unique(false)
        if (!keys && (ctx.fromMillis == null || ctx.thruMillis == null)) {
            return failed("The OMS order extract requires a date window.")
        }
        // DAR-BE-356 / DAR-BE-455: a read of what changed: the orders the open-order snapshots say changed
        // (OmsOpenOrderSnapshots.changedOrderIds), read by orderId and only where placed in the window.
        boolean byChange = ctx.changedOrderIds != null
        if (byChange) {
            if (keys) return failed("The OMS order extract reads by key or by change, not both.")
            if (ctx.lookupKeyField && !(ctx.lookupKeyField in ["orderId", "omsOrderId"])) {
                return failed("The OMS order extract reads changed orders by orderId only, not '${ctx.lookupKeyField}'.")
            }
            keys = ((List<String>) ctx.changedOrderIds).unique(false)
            pagination.changedOrderCount = keys.size()
            if (!keys) return [errors: [], statusCode: 200, attemptCount: client.callCount, pagination: pagination, transport: "GRAPHQL"]
        }
        // DAR-BE-156: or by the Shopify order id (externalId), the key a Shopify-paired audit check compares HotWax by.
        String keyFilterField = ctx.lookupKeyField in [null, "orderId", "omsOrderId"] ? "orderId" : ctx.lookupKeyField == "externalId" ? "externalId" : null
        if (keys && !keyFilterField) {
            return failed("The OMS GraphQL order extract reads by orderId or externalId only, not '${ctx.lookupKeyField}'.")
        }
        if (extractOptions.orderStatusIds) {
            return failed("The OMS order extract cannot filter by order status (orderStatusIds); remove it from this rule set.")
        }
        String windowField = (extractOptions.windowFieldName as String)?.trim()
        if (windowField && windowField != "orderDate") {
            return failed("The OMS GraphQL order extract windows on orderDate only, not '${windowField}'.")
        }

        // DAR-BE-116: ORDER_LINE_UNIT grain (the order-items extract) reads the order header and its ship groups,
        // then the items in batches, and hands the unit flattener the assembled
        // order shape. The side's Keep rules there are on UNIT fields, checked against what a unit carries.
        boolean unitGrain = "ORDER_LINE_UNIT".equalsIgnoreCase((extractOptions.emitGrain as String)?.trim() ?: "")
        Object exclusionFlag = extractOptions.applyExchangeExclusion
        boolean exchangePass = !(exclusionFlag == false || (exclusionFlag as String)?.trim()?.toLowerCase() in ["false", "n"])
        Map plan
        // DAR-BE-318: the fields the side's Keep reads are asked as its filter fields were, so Spark finds them in the file.
        Set<String> required = OmsGqlQueries.withReadFields(
                OmsGqlQueries.requiredFields((Set<String>) ctx.keepFieldSet, (Collection<String>) ctx.keepRuleFields), ctx.readFields)
        try {
            if (unitGrain) {
                List<String> unknown = unitKeepFieldsNotCarried((Collection<String>) ctx.keepRuleFields)
                if (unknown) {
                    return failed("The OMS GraphQL order-items extract cannot keep on ${unknown}: its units do not carry " +
                            "them (the shared orders read selects no netsuiteOrderId, to keep the page lean).")
                }
                // DAR-BE-129: the shared orders read's document, so a unit read and an order read share one read.
                plan = OmsGqlQueries.sharedOrdersPlan()
            } else {
                plan = OmsGqlQueries.orderGrainPagePlan(required)
            }
        } catch (IllegalArgumentException e) {
            return failed(e.message)
        }
        pagination.pageSize = plan.pageSize
        // DRP-181: every page reaches the consumer on this thread, which carries the run's user for its heartbeat and cancel check.
        OmsCallerHandoff handoff = new OmsCallerHandoff((Closure) ctx.pageConsumer, CONCURRENCY * 2)
        Closure pageConsumer = { Map bundle -> handoff.accept(bundle) }
        Map shared = [plan: plan, pageSize: new AtomicInteger((int) plan.pageSize), pages: new AtomicInteger(0),
                      maxPages: OmsExtractSupport.MAX_ORDERS_PAGE_COUNT, pagination: pagination, pageConsumer: pageConsumer,
                      ctx: ctx, extractOptions: extractOptions, unitGrain: unitGrain, exchangePass: exchangePass]
        try {
            if (keys) {
                // DAR-BE-129: a conclusion lookup's 500 ids ran as five chunks in series (3.7 min on the Oct 1-25 run).
                runEach(keys.collate(OmsGqlQueries.LOOKUP_KEYS_CHUNK), CONCURRENCY, { List<String> chunk ->
                    String filter = OmsGqlQueries.keysFilter(keyFilterField, chunk)
                    fetchSlice(client, shared, byChange ? "${filter} ${OmsGqlQueries.placedInFilter(iso((Long) ctx.fromMillis), iso((Long) ctx.thruMillis))}".toString() : filter)
                }, handoff)
            } else {
                List<List<Long>> slices = daySlices((Long) ctx.fromMillis, (Long) ctx.thruMillis)
                pagination.sliceCount = slices.size()
                if (unitGrain && client.realEndpoint) {
                    readUnitsShared(client, shared, slices)
                } else if (client.realEndpoint && OmsGqlQueries.sharedOrdersCover(required)) {
                    shapeShared(ordersKey(client, slices), ordersProducer(client, shared, slices), shared)
                } else {
                    runSlices(slices, CONCURRENCY, { long from, long thru -> fetchSlice(client, shared, window(from, thru)) }, handoff)
                }
            }
        } catch (IllegalArgumentException e) {
            return failed(e.message)
        } catch (OmsGqlException e) {
            // Never an empty extract: THROTTLED in particular arrives as HTTP 200 with no data.
            return failed("OMS GraphQL extract failed [${e.code}]: ${e.message}".toString())
        }
        if (!pagination.sharedRead) {
            pagination.pageCount = ((AtomicInteger) shared.pages).get()
            pagination.pageSize = ((AtomicInteger) shared.pageSize).get()
        }
        return [errors: [], statusCode: 200, attemptCount: client.callCount, pagination: pagination, transport: "GRAPHQL"]
    }

    /** Batch of raw records a shared read hands each caller's own shaper at a time. */
    static final int SHARED_SHAPE_BATCH = 500

    /**
     * DAR-BE-129: the window's orders through OmsGqlSharedRead, in the shared orders document, with the exchange pass
     * always run. The order checks and the order-line checks read a month's orders once between them (the 2026-10-26
     * Oct 1-25 audit read them twice: OmsOrderGrain 1.20M and OmsUnitOrders 1.29M of 5.4M cost).
     */
    private static String ordersKey(OmsGqlClient client, List<List<Long>> slices) {
        return "orders|${client.readScope}|${slices.first()[0]}|${slices.last()[1]}".toString()
    }

    private static Closure ordersProducer(OmsGqlClient client, Map shared, List<List<Long>> slices) {
        return { Closure emit ->
            Map plan = OmsGqlQueries.sharedOrdersPlan()
            Map readPagination = new LinkedHashMap((Map) shared.pagination)
            Map producerShared = new LinkedHashMap(shared) + [plan: plan, pageSize: new AtomicInteger((int) plan.pageSize),
                    pages: new AtomicInteger(0), pagination: readPagination, unitGrain: false, exchangePass: true,
                    sink: { List<Map> assembled -> assembled.each { emit.call(it) } }]
            runSlices(slices, CONCURRENCY) { long from, long thru -> fetchSlice(client, producerShared, window(from, thru)) }
            readPagination.pageCount = ((AtomicInteger) producerShared.pages).get()
            readPagination.pageSize = ((AtomicInteger) producerShared.pageSize).get()
            return [pagination: readPagination]
        }
    }

    /**
     * DAR-BE-116: the unit read through OmsGqlSharedRead. The raw record is the assembled order (header, ship groups,
     * items); its orders come from the shared orders read and only the items are read here. DAR-BE-129: it follows the
     * orders read, reading each batch's items as its orders arrive (waiting for the whole month first added the items
     * read's 14 minutes after it on 2026-10-26). Each caller then shapes the file with its OWN filters.
     */
    private static void readUnitsShared(OmsGqlClient client, Map shared, List<List<Long>> slices) {
        String key = "units|${client.readScope}|${slices.first()[0]}|${slices.last()[1]}".toString()
        shapeShared(key, { Closure emit ->
            Map itemsPagination = [lookupCalls: 0]
            // CONCURRENCY batches in flight at a time: a month is ~92,000 orders, too many to hold at once.
            java.util.concurrent.Semaphore slots = new java.util.concurrent.Semaphore(CONCURRENCY)
            ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY)
            List<Future> futures = []
            Closure submit = { List<Map> page ->
                slots.acquire()
                futures.add(pool.submit({ ->
                    try {
                        attachItemsToShipGroups(client, page, page.collect { it.orderId as String }, itemsPagination)
                        page.each { emit.call(it) }
                    } finally {
                        slots.release()
                    }
                } as Callable))
            }
            try {
                List<Map> batch = []
                Map orders = OmsGqlSharedRead.follow(ordersKey(client, slices), ordersProducer(client, shared, slices)) { Map order ->
                    batch.add(order)
                    if (batch.size() >= ASSOC_BATCH_ORDER_IDS) { submit.call(batch); batch = [] }
                }
                if (batch) submit.call(batch)
                for (Future f : futures) {
                    try {
                        f.get()
                    } catch (ExecutionException e) {
                        throw (e.cause instanceof RuntimeException) ? (RuntimeException) e.cause : new RuntimeException(e.cause)
                    }
                }
                Map pagination = new LinkedHashMap((Map) ((Map) orders.stats).pagination)
                pagination.lookupCalls = (pagination.lookupCalls ?: 0) + itemsPagination.lookupCalls
                return [pagination: pagination]
            } finally {
                pool.shutdownNow()
            }
        }, shared)
    }

    /**
     * A shared read shaped by this caller's own filters and projection, SHARED_SHAPE_BATCH records at a time. DAR-BE-129:
     * it follows the read, so its records reach the extract's page consumer (and the run's progress heartbeat) while the
     * read runs, not all at its end.
     */
    private static void shapeShared(String key, Closure producer, Map shared) {
        Map pagination = (Map) shared.pagination
        Map ctx = (Map) shared.ctx
        int fetched = 0
        int slotsFull = 0
        List<Map> batch = []
        Closure shapeBatch = {
            Map bundle = OmsExtractSupport.shapePageRecords(batch, (Map) shared.extractOptions,
                    (Collection<String>) ctx.keepRuleFields, (Set<String>) ctx.keepFieldSet) + [rawCount: batch.size()]
            fetched += batch.size()
            slotsFull += batch.count { it.paymentPreferenceSlotsFull == true }
            ((Closure) shared.pageConsumer).call(bundle)
            batch = []
        }
        Map read = OmsGqlSharedRead.follow(key, producer) { Map record ->
            // The shared read always grafts the exchange assocs; a caller without the exchange exclusion never asked.
            if (shared.exchangePass == false) record.remove("orderItemAssocs")
            batch.add(record)
            if (batch.size() >= SHARED_SHAPE_BATCH) shapeBatch.call()
        }
        if (batch) shapeBatch.call()
        pagination.putAll((Map) ((Map) read.stats).pagination)
        pagination.sharedRead = true
        pagination.totalFetched = fetched
        pagination.paymentPreferenceSlotsFullCount = slotsFull
    }

    /**
     * DAR-BE-116: a window longer than a day is cut into day slices fetched in parallel (one shared bucket,
     * OmsGqlThrottleGovernor.forUrl). Each slice is a half-open [from, thru) on orderDate, so slices meet
     * exactly and an order lands in one slice only.
     */
    static List<List<Long>> daySlices(long fromMillis, long thruMillis) {
        List<List<Long>> slices = []
        long cursor = fromMillis
        while (cursor < thruMillis) {
            long next = Math.min(thruMillis, cursor + SLICE_MILLIS)
            slices.add([cursor, next])
            cursor = next
        }
        return slices ?: [[fromMillis, thruMillis]]
    }

    /** Runs `work(from, thru)` for every slice, as runEach does. Shared by the orders and returns sources. */
    static void runSlices(List<List<Long>> slices, int concurrency, Closure work, OmsCallerHandoff handoff = null) {
        runEach(slices, concurrency, { List<Long> slice -> work.call(slice[0], slice[1]) }, handoff)
    }

    /**
     * Runs `work(item)` for every item, `concurrency` at a time; the first failure cancels the rest and is rethrown as
     * itself, so an OmsGqlException still fails the extract closed. DRP-181: while it waits it drains `handoff`, so the
     * workers' pages reach the consumer on this thread; a consumer's throw (a cancel) cancels the workers and is rethrown.
     */
    static void runEach(List items, int concurrency, Closure work, OmsCallerHandoff handoff = null) {
        int threads = Math.min(items.size(), Math.max(1, concurrency))
        if (threads <= 1) {
            items.each { work.call(it) }
            return
        }
        ExecutorService pool = Executors.newFixedThreadPool(threads)
        List<Future> futures = []
        try {
            futures = items.collect { Object item -> pool.submit({ -> work.call(item) } as Callable) }
            for (Future f : futures) {
                while (true) {
                    try {
                        f.get(HANDOFF_POLL_MILLIS, TimeUnit.MILLISECONDS)
                        break
                    } catch (TimeoutException ignored) {
                        handoff?.drain()
                    }
                }
            }
            handoff?.drain()
        } catch (ExecutionException e) {
            futures.each { it.cancel(true) }
            throw (e.cause instanceof RuntimeException) ? (RuntimeException) e.cause : new RuntimeException(e.cause)
        } catch (Throwable t) {
            futures.each { it.cancel(true) }
            throw t
        } finally {
            pool.shutdownNow()
        }
    }

    private static String window(long fromMillis, long thruMillis) {
        return OmsGqlQueries.windowFilter(iso(fromMillis), iso(thruMillis))
    }

    /** One slice's orders, flushed every ASSOC_BATCH_ORDER_IDS orders through one exchange pass. */
    private static void fetchSlice(OmsGqlClient client, Map shared, String filter) {
        Map plan = (Map) shared.plan
        pageSlice(client, shared, (String) plan.document, (int) plan.reservation, "orders", filter, ASSOC_BATCH_ORDER_IDS,
                { List<Map> nodes -> nodes }, { List<Map> batch -> flush(client, shared, batch) })
    }

    /**
     * One slice's cursor loop, for the orders and returns sources: `keep(nodes)` answers a page's nodes to buffer, and
     * `flush(buffered)` takes them every `batch` and at the end. A server capping one query below the page's sizing has the
     * page halved and asked again; the shared page ceiling refuses a truncated extract.
     */
    static void pageSlice(OmsGqlClient client, Map shared, String document, int reservation, String root, String filter,
                          int batch, Closure<List<Map>> keep, Closure flush) {
        AtomicInteger pageSize = (AtomicInteger) shared.pageSize
        AtomicInteger pages = (AtomicInteger) shared.pages
        int maxPages = (int) shared.maxPages
        List<Map> buffered = []
        String cursor = null
        Set<String> seenCursors = [] as Set
        while (true) {
            if (Thread.currentThread().isInterrupted()) throw new OmsGqlException("CANCELLED", "another slice failed")
            if (pages.get() >= maxPages) {
                throw new OmsGqlException("MALFORMED", "hit the page ceiling of ${maxPages} with more pages still reported; " +
                        "refusing to return a truncated extract")
            }
            int size = pageSize.get()
            Map page
            try {
                page = client.execute(document, OmsGqlQueries.pageVariables(filter, size, cursor), reservation)
            } catch (OmsGqlException e) {
                if (e.code != "COST_EXCEEDED" || size <= 1) throw e
                pageSize.compareAndSet(size, Math.max(1, size.intdiv(2)))
                continue
            }
            Map connection = requireConnection(page, root)
            pages.incrementAndGet()
            buffered.addAll(keep.call(OmsGqlOrderGrainAssembler.edgeNodes(connection)))
            cursor = nextCursor(connection, seenCursors, root)
            if (buffered && (cursor == null || buffered.size() >= batch)) {
                flush.call(buffered)
                buffered = []
            }
            if (cursor == null) break
        }
    }

    private static void flush(OmsGqlClient client, Map shared, List<Map> nodes) {
        Map pagination = (Map) shared.pagination
        Map ctx = (Map) shared.ctx
        List<String> ids = nodes.collect { it.orderId as String }.findAll { it }
        List<Map> assocs = shared.exchangePass == false ? [] : fetchExchangeAssocs(client, ids, pagination)
        Map plan = (Map) shared.plan
        List<Map> assembled = OmsGqlOrderGrainAssembler.assemble(nodes, assocs,
                (plan.paymentSlots ?: OmsGqlQueries.PAYMENT_PREF_SLOTS) as int, plan.paymentRefNums == true)
        if (shared.unitGrain == true) attachItemsToShipGroups(client, assembled, ids, pagination)
        // DAR-BE-300 / DAR-BE-181: one reverse exchange pass serves both the units and the completion fold.
        Map<String, String> originalOfExchange = null
        if (plan.itemQuantity == true && ids) {
            originalOfExchange = exchangeOrdersOf(client, ids, pagination)
            attachItemQuantities(client, assembled, ids, pagination, originalOfExchange)
        }
        if (plan.exchangeCompletion == true && shared.unitGrain != true) {
            foldExchangeCompletion(client, assembled, pagination, originalOfExchange)
        }
        if (plan.orderItems == true) attachOrderItems(client, assembled, ids, pagination)
        if (shared.sink != null) {
            // A shared read: the raw records go to the spill file, and each caller shapes them itself.
            ((Closure) shared.sink).call(assembled)
            return
        }
        Map bundle = OmsExtractSupport.shapePageRecords(assembled, (Map) shared.extractOptions,
                (Collection<String>) ctx.keepRuleFields, (Set<String>) ctx.keepFieldSet) +
                [rawCount: assembled.size()]
        synchronized (pagination) {
            pagination.totalFetched = (pagination.totalFetched as int) + assembled.size()
            pagination.paymentPreferenceSlotsFullCount = (pagination.paymentPreferenceSlotsFullCount as int) +
                    assembled.count { it.paymentPreferenceSlotsFull == true }
        }
        ((Closure) shared.pageConsumer).call(bundle)
    }

    /** What a unit record carries: OmsOrderLineUnitSupport's unit fields plus the order header the filter view overlays. */
    static final Set<String> UNIT_FILTER_FIELDS = (["shopifyOrderId", "shopifyLineId", "unitOrdinal", "omsOrderId", "omsOrderName",
            "orderItemSeqId", "productId", "statusId", "unitState", "stateOrdinal", "omsOrderStatusId",
            "facilityId", "orderId", "orderName", "externalId", "orderTypeId", "orderDate", "salesChannelEnumId"]) as Set<String>

    /** The Keep fields a unit cannot carry, from the unit or (Ruling 3b2b-10) copied from its order: refused, never ignored. */
    private static List<String> unitKeepFieldsNotCarried(Collection<String> keepRuleFields) {
        return (keepRuleFields ?: []).collect { String f -> f?.trim() }
                .findAll { String f -> f && !UNIT_FILTER_FIELDS.contains(f) }.unique().sort()
    }

    /**
     * DAR-BE-251: each order's units, its item rows' quantities summed; an order HotWax returned no item for has 0.
     * DAR-BE-300: plus the units of its EXC- orders (the EXCHANGE assocs pointing at it), since Shopify keeps an
     * exchange line on the original order.
     */
    private static void attachItemQuantities(OmsGqlClient client, List<Map> orders, List<String> orderIds, Map pagination,
                                             Map<String, String> originalOfExchange) {
        List<String> itemOrderIds = (orderIds + originalOfExchange.keySet()).unique()
        List<Map> items = OmsGqlReturnsPageSource.fetchByIds(client, OmsGqlQueries.orderItemQuantitiesDocument(), "orderItems", "orderId",
                itemOrderIds, OmsGqlQueries.ORDER_ITEMS_ID_CHUNK, OmsGqlQueries.ORDER_ITEMS_PAGE_SIZE, OmsGqlQueries.ORDER_ITEMS_RESERVATION, pagination)
        OmsGqlOrderGrainAssembler.putItemQuantities(orders, items, originalOfExchange)
    }

    /**
     * DAR-BE-368: each order's items in item order, each with its Shopify line id, SKU, quantity and status. The items and
     * their SKUs are read by id once per page, as the unit read reads them; an order HotWax returned no item for has none.
     * DAR-BE-454: and its product's productTypeId (DIGITAL_GOOD for an eGC or warranty, which HotWax completes on its own
     * while Shopify leaves it unfulfilled), from the same products read as the SKU.
     */
    private static void attachOrderItems(OmsGqlClient client, List<Map> orders, List<String> orderIds, Map pagination) {
        if (!orderIds) return
        List<Map> items = unitItems(client, orderIds, pagination)
        Map<String, Object> products = OmsGqlReturnsPageSource.products(client, items.collect { it.productId as String }, pagination)
        Map<String, List<Map>> byOrder = items.groupBy { it.orderId as String }
        for (Map order : orders) {
            // DAR-BE-457: the lines HotWax finished shipping, from these same items.
            order.put(OmsGqlQueries.COMPLETED_LINE_IDS_FIELD,
                    OmsGqlOrderGrainAssembler.completedLineIds((byOrder[order.orderId as String] ?: []) as List<Map>))
            order.put(OmsGqlQueries.ORDER_ITEMS_FIELD, (byOrder[order.orderId as String] ?: [])
                    .sort { it.orderItemSeqId as String }
                    .collect { Map item ->
                        // get, not [ ]: a null String key makes Groovy's subscript a property lookup, which throws.
                        Map product = (Map) products.get(item.productId)
                        [orderItemSeqId: item.orderItemSeqId, externalId: item.externalId, productId: item.productId,
                         sku: product?.internalName, productTypeId: product?.productTypeId, quantity: item.quantity, statusId: item.statusId]
                    })
        }
    }

    /**
     * DAR-BE-181. Shopify keeps an exchange line on the ORIGINAL order (Gorjana #GOR197425473: Shopify PARTIALLY_FULFILLED
     * while its exchange ships), HotWax on a separate EXC- order and completes the original alone. So a completed original
     * whose EXC- order has not shipped is not completed: isCompleted "N" while any of its EXC- orders is open. Only the
     * batch's completed orders are asked (none, no call): one reverse pass (or DAR-BE-300's, when the read already made
     * it), then one status read by id for the EXC- orders the batch did not hold. A gift-card exchange makes no EXC- order,
     * so nothing points at its original. An EXC- order HotWax does not return leaves its original's own status, counted.
     */
    private static void foldExchangeCompletion(OmsGqlClient client, List<Map> orders, Map pagination,
                                               Map<String, String> knownOriginalOfExchange) {
        List<String> completed = orders.findAll { it.isCompleted == "Y" }.collect { it.orderId as String }.findAll { it }
        if (!completed) return
        Map<String, String> originalOfExchange = knownOriginalOfExchange != null ? knownOriginalOfExchange :
                exchangeOrdersOf(client, completed, pagination)
        Set<String> completedSet = completed as Set<String>
        Map<String, String> asked = originalOfExchange.findAll { String exchange, String original -> completedSet.contains(original) }
        if (!asked) return
        Map<String, String> statusOf = [:]
        orders.each { Map o -> if (asked.containsKey(o.orderId as String)) statusOf.put(o.orderId as String, o.statusId as String) }
        List<String> unread = asked.keySet().findAll { !statusOf.containsKey(it) } as List<String>
        if (unread) {
            OmsGqlReturnsPageSource.fetchByIds(client, OmsGqlQueries.exchangeOrderStatusesDocument(), "orders", "orderId", unread,
                    OmsGqlQueries.EXCHANGE_STATUS_CHUNK, OmsGqlQueries.EXCHANGE_STATUS_CHUNK,
                    OmsGqlQueries.EXCHANGE_STATUS_RESERVATION, pagination).each { Map n ->
                statusOf.put(n.orderId as String, n.statusId as String)
            }
        }
        Set<String> open = [] as Set<String>
        int unknown = 0
        asked.each { String exchange, String original ->
            String status = statusOf.get(exchange)
            if (status == null) { unknown++; return }
            if (!OmsGqlQueries.EXCHANGE_CLOSED_STATUSES.contains(status)) open.add(original)
        }
        orders.each { Map o -> if (open.contains(o.orderId as String)) o.put("isCompleted", "N") }
        if (unknown) synchronized (pagination) {
            pagination.exchangeStatusUnknownCount = ((pagination.exchangeStatusUnknownCount ?: 0) as int) + unknown
        }
    }

    /**
     * DAR-BE-300: EXC- order id -> the original it exchanges, for the given originals. A row naming an order not asked
     * for, or not an EXCHANGE, means HotWax ignored the filter: MALFORMED, never a count built on someone else's orders.
     */
    private static Map<String, String> exchangeOrdersOf(OmsGqlClient client, List<String> orderIds, Map pagination) {
        Set<String> asked = orderIds as Set<String>
        Map<String, String> originalOfExchange = [:]
        for (Map assoc : fetchExchangeAssocs(client, orderIds, pagination, true)) {
            String original = assoc.toOrderId as String
            if (!asked.contains(original) || assoc.orderItemAssocTypeId != "EXCHANGE") {
                throw new OmsGqlException("MALFORMED", "exchange assocs by toOrderId answered ${assoc.orderItemAssocTypeId} to ${original}, which was not asked")
            }
            String exchange = assoc.orderId as String
            if (exchange && exchange != original) originalOfExchange.putIfAbsent(exchange, original)
        }
        return originalOfExchange
    }

    /**
     * REST's order shape for the flattener: each item under the ship group it belongs to. An item naming a ship
     * group the order did not return gets one of its own with no facility, so the unit is kept, not dropped.
     * DAR-UI-081: each item also carries its SKU (its product's internalName, REST's sku) and its ship group's facility
     * name, each read by id once per page as the returns read does (nesting them is charged per order), for the audit
     * finding.
     */
    private static void attachItemsToShipGroups(OmsGqlClient client, List<Map> orders, List<String> orderIds, Map pagination) {
        List<Map> items = unitItems(client, orderIds, pagination)
        Map<String, Object> skus = OmsGqlReturnsPageSource.productNames(client, items.collect { it.productId as String }, pagination)
        List<String> facilityIds = orders.collectMany { Map o -> ((o.shipGroups instanceof List) ? (List<Map>) o.shipGroups : [])
                .collect { it?.facilityId as String } }
        Map<String, Object> facilityNames = OmsGqlLookupCache.lookup(client, OmsGqlLookupCache.FACILITY_NAME, facilityIds) { List<String> ids ->
            OmsGqlReturnsPageSource.fetchByIds(client, OmsGqlQueries.facilityNamesDocument(), "facilities", "facilityId", ids,
                    OmsGqlQueries.FACILITIES_ID_CHUNK, OmsGqlQueries.FACILITIES_ID_CHUNK, OmsGqlQueries.FACILITIES_RESERVATION, pagination)
                    .findAll { it.facilityName }.collectEntries { Map n -> [(n.facilityId as String): n.facilityName as String] }
        }
        Map<String, List<Map>> byOrder = items.groupBy { it.orderId as String }
        for (Map order : orders) {
            List<Map> groups = ((order.shipGroups instanceof List) ? (List<Map>) order.shipGroups : []).collect { new LinkedHashMap(it) as Map }
            Map<String, Map> groupBySeq = groups.collectEntries { [(it.shipGroupSeqId as String): it] }
            for (Map item : (byOrder[order.orderId as String] ?: [])) {
                String seq = item.shipGroupSeqId as String
                Map group = groupBySeq[seq]
                if (group == null) {
                    group = [shipGroupSeqId: seq, facilityId: null]
                    groups.add(group)
                    groupBySeq[seq] = group
                }
                Map withSku = new LinkedHashMap(item)
                // get, not [ ]: a null String key makes Groovy's subscript a property lookup, which throws.
                String sku = skus.get(item.productId) as String
                if (sku) withSku.sku = sku
                String facilityName = facilityNames.get(group.facilityId) as String
                if (facilityName) withSku.facilityName = facilityName
                ((List) group.computeIfAbsent("items", { [] })).add(withSku)
            }
            order.shipGroups = groups
        }
    }

    /** These orders' items, read by id: the unit read and orderItems. */
    private static List<Map> unitItems(OmsGqlClient client, List<String> orderIds, Map pagination) {
        return OmsGqlReturnsPageSource.fetchByIds(client, OmsGqlQueries.unitOrderItemsDocument(), "orderItems", "orderId",
                orderIds, OmsGqlQueries.ORDER_ITEMS_ID_CHUNK, OmsGqlQueries.ORDER_ITEMS_PAGE_SIZE, OmsGqlQueries.UNIT_ITEMS_RESERVATION, pagination)
    }

    /** The EXCHANGE assocs from these orders, or (`toOrders`, DAR-BE-300) the ones pointing at them. */
    static List<Map> fetchExchangeAssocs(OmsGqlClient client, List<String> orderIds, Map pagination, boolean toOrders = false) {
        List<Map> all = []
        String cursor = null
        Set<String> seenCursors = [] as Set
        while (true) {
            Map variables = toOrders ? OmsGqlQueries.exchangeAssocsToVariables(orderIds, cursor)
                    : OmsGqlQueries.exchangeAssocsVariables(orderIds, cursor)
            Map page = client.execute(OmsGqlQueries.exchangeAssocsDocument(), variables, OmsGqlQueries.ASSOC_RESERVATION)
            synchronized (pagination) { pagination.exchangeAssocCalls = (pagination.exchangeAssocCalls as int) + 1 }
            Map connection = requireConnection(page, "orderItemAssocs")
            all.addAll(OmsGqlOrderGrainAssembler.edgeNodes(connection))
            cursor = nextCursor(connection, seenCursors, "orderItemAssocs")
            if (cursor == null) break
        }
        return all
    }

    /**
     * The connection, or MALFORMED. A 200 whose body lacks it (data:null, a proxy's {}, orders:null)
     * must never read as an empty page — that is a clean, empty, wrong extract (review I2).
     */
    static Map requireConnection(Map page, String root) {
        Object data = page?.data
        Object connection = (data instanceof Map) ? ((Map) data).get(root) : null
        if (!(connection instanceof Map) || !(((Map) connection).get("edges") instanceof List)) {
            throw new OmsGqlException("MALFORMED", "response carried no ${root} connection with edges: ${String.valueOf(data).take(200)}")
        }
        return (Map) connection
    }

    /**
     * The next cursor, null when done; MALFORMED on "more" without a cursor, or a cursor seen before. OC165: also MALFORMED on a
     * page with no pageInfo or a hasNextPage that is not a boolean (every document asks pageInfo), which could be any page.
     */
    static String nextCursor(Map connection, Set<String> seenCursors, String root) {
        Object info = connection.pageInfo
        if (!(info instanceof Map) || !(((Map) info).hasNextPage instanceof Boolean)) {
            throw new OmsGqlException("MALFORMED", "${root} answered no pageInfo.hasNextPage; refusing to read it as the last page")
        }
        Map pageInfo = (Map) info
        if (pageInfo.hasNextPage != true) return null
        String cursor = pageInfo.endCursor as String
        if (!cursor) throw new OmsGqlException("MALFORMED", "${root} reported hasNextPage with no endCursor; refusing to truncate")
        if (!seenCursors.add(cursor)) throw new OmsGqlException("MALFORMED", "${root} repeated cursor ${cursor}; refusing to loop")
        return cursor
    }


    private static String iso(Long millis) {
        return Instant.ofEpochMilli(millis).toString()
    }
}
