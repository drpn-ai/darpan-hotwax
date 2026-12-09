package darpan.hotwax.oms

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-064 Task 3. The document is built from what the run READS, because moqui-gql charges cost
 * on every requested list slot. A field the document cannot carry must fail loudly: a tenant
 * exclusion filter on an absent field excludes nothing and returns MORE rows.
 */
class OmsGqlQueriesTests {

    private static final Set<String> PRESENCE_KEEP =
            ["orderId", "orderName", "externalId", "grandTotal", "orderDate", "statusId", "hasPaymentPreference"] as Set

    @Test
    void theBasePresenceShapeFillsThePageUnderTheOneQueryCap() {
        // DAR-BE-116, live gorjana 2026-10-23: the BUCKET is 20000 at 2000/s, but one query is still capped
        // at 1000 (60 returns -> 1260 COST_EXCEEDED). So the page is sized to the query cap, and the speed
        // comes from parallel slices spending the bigger bucket.
        Map plan = OmsGqlQueries.orderGrainPagePlan(PRESENCE_KEEP)
        // DAR-BE-453: 26 since every order also reads its basic facts (50 before): the customer, sales channel and ship
        // groups the card names. Twice the pages on a presence-only read, against a 20000 bucket refilling at 2000/s.
        assertTrue((plan.pageSize as int) >= 26, "${plan.pageSize}")
        assertTrue(OmsGqlQueries.estimatedPageCost((int) plan.pageSize, OmsGqlQueries.PAYMENT_PREF_SLOTS, 0, []) <= 1000)
    }

    @Test
    void theDocumentAlwaysCarriesWhatTheBuiltInFiltersAndTheRuleNeed() {
        String doc = OmsGqlQueries.orderGrainPagePlan(PRESENCE_KEEP).document as String
        ["orderId", "externalId", "orderTypeId", "orderDate", "statusId",
         "paymentPreferences(first: ${OmsGqlQueries.PAYMENT_PREF_SLOTS})".toString()].each {
            assertTrue(doc.contains(it), "missing ${it}")
        }
    }

    @Test
    void nestedListsAreOnlyRequestedWhenSomethingReadsThem() {
        String doc = OmsGqlQueries.orderGrainPagePlan(PRESENCE_KEEP).document as String
        assertFalse(doc.contains("identifications"))
        assertFalse(doc.contains("notes("))
        assertFalse(doc.contains("statuses("))
        // DAR-BE-453: except an order's basic facts, read whatever is asked.
        assertTrue(doc.contains("shipGroups(first: 3)") && doc.contains("billToCustomer {"), doc)
    }

    @Test
    void askingForIdentificationsShrinksThePageToStayUnderBudget() {
        Map plan = OmsGqlQueries.orderGrainPagePlan(PRESENCE_KEEP + (["identifications"] as Set))
        assertTrue((plan.document as String).contains("identifications(first: 5)"))
        assertTrue((plan.pageSize as int) < 50)
        assertTrue((plan.reservation as int) <= 1000)
    }

    @Test
    void requiredFieldsRejectsAnUnknownFilterField() {
        // REST calls it currencyUom; GraphQL calls it currencyUomId. A filter written against the REST
        // name must not quietly become a no-op on GraphQL.
        IllegalArgumentException e = assertThrows(IllegalArgumentException) {
            OmsGqlQueries.orderGrainPagePlan(PRESENCE_KEEP + (["currencyUom"] as Set))
        }
        assertTrue(e.message.contains("currencyUom"))
    }

    @Test
    void requiredFieldsUnionsKeepFieldsWithTheKeepRuleFields() {
        Set<String> got = OmsGqlQueries.requiredFields(["orderId"] as Set, ["productStoreId", OmsExtractSupport.IS_EXCHANGE_ORDER_FIELD])
        assertEquals(["orderId", "productStoreId"] as Set, got, "DAR-BE-318: the extract writes the exchange flag; it never asks for it")
        assertEquals(["orderId"] as Set, OmsGqlQueries.requiredFields(["orderId", OmsExtractSupport.IS_EXCHANGE_ORDER_FIELD] as Set, null))
        assertNull(OmsGqlQueries.requiredFields(null, [OmsExtractSupport.IS_EXCHANGE_ORDER_FIELD]), "the flag alone asks nothing: the whole record")
    }

    @Test
    void noProjectionMeansTheDefaultShapeNotEveryNestedList() {
        assertNull(OmsGqlQueries.requiredFields(null, []))
        Map plan = OmsGqlQueries.orderGrainPagePlan(null)
        assertEquals(OmsGqlQueries.orderGrainPagePlan(PRESENCE_KEEP).pageSize, plan.pageSize)
        assertFalse((plan.document as String).contains("identifications"))
    }

    @Test
    void theWindowFilterIsAVariableValueAndScopesToSalesOrders() {
        String f = OmsGqlQueries.windowFilter("2026-09-01T00:00:00Z", "2026-09-02T00:00:00Z")
        assertEquals("orderDate:>=2026-09-01T00:00:00Z orderDate:<2026-09-02T00:00:00Z orderTypeId:SALES_ORDER", f)
        assertFalse((OmsGqlQueries.orderGrainPagePlan(PRESENCE_KEEP).document as String).contains("<"))
    }

    @Test
    void theExchangePassAndsTheOrderIdsWithTheAssocType() {
        assertEquals("orderId:M1,M2 orderItemAssocTypeId:EXCHANGE",
                OmsGqlQueries.exchangeAssocsVariables(["M1", "M2"], null).q)
        assertTrue(OmsGqlQueries.exchangeAssocsDocument().contains("orderItemAssocs("))
    }

    @Test
    void theCostModelReproducesTheFourShapesMeasuredLiveOnGorjana() {
        // P0, 2026-10-01: requested == actual cost, so the model must hit these exactly: 700, 1100 and 600 for the seven
        // header fields then read. 50 x k3 = 1100 is the shape that came back COST_EXCEEDED. DAR-BE-453 reads an eighth
        // (salesChannelEnumId) on every order, charged at the conservative scalar cost on top of what was measured.
        double extra = OmsGqlQueries.EXTRA_SCALAR_COST
        assertEquals(8.0d, OmsGqlQueries.MEASURED_HEADER_COST)
        assertEquals((int) Math.ceil(700 + 50 * extra), OmsGqlQueries.estimatedPageCost(50, 1, 0, []))
        assertEquals((int) Math.ceil(1100 + 50 * extra), OmsGqlQueries.estimatedPageCost(50, 3, 0, []))
        assertEquals((int) Math.ceil(600 + 25 * extra), OmsGqlQueries.estimatedPageCost(25, 3, 0, []))
        assertEquals((int) Math.ceil(400 + 25 * extra), OmsGqlQueries.estimatedPageCost(25, 1, 0, []))
    }

    @Test
    void requiredFieldsKeepsKeepRuleFieldsWhenThereIsNoProjection() {
        // Review C1: with no projection the filter fields were discarded, so a filter on a field the
        // document never selected excluded nothing. DAR-BE-318: the same for the fields Spark Keep reads.
        assertEquals(["productStoreId"] as Set, OmsGqlQueries.requiredFields(null, ["productStoreId"]))
        // DAR-BE-453: and the page reads an order's basic facts all the same.
        String doc = OmsGqlQueries.orderGrainPagePlan(["productStoreId"] as Set).document as String
        assertTrue(doc.contains("salesChannelEnumId") && doc.contains("billToCustomer {") && doc.contains("shipGroups(first: 3)"), doc)
    }

    /** DAR-BE-129: an order read the shared orders read covers joins it; one needing a field it lacks reads alone. */
    @Test
    void theSharedOrdersReadCoversAReadOfItsFieldsAndTheDerivedOnes() {
        assertTrue(OmsGqlQueries.sharedOrdersCover(null))
        assertTrue(OmsGqlQueries.sharedOrdersCover(["orderId", "externalId", "hasPaymentPreference", "isCompleted"] as Set))
        assertTrue(OmsGqlQueries.sharedOrdersCover(OmsGqlQueries.SHARED_ORDER_FIELDS))
        assertFalse(OmsGqlQueries.sharedOrdersCover(["orderId", "productStoreId"] as Set))
        assertFalse(OmsGqlQueries.sharedOrdersCover(["orderId", "identifications"] as Set))
    }

    @Test
    void theReturnsOriginOrderLookupSelectsTheStoreWithinItsReservation() {
        // DAR-BE-068: one more scalar on a lookup already made, so the store costs no extra call.
        String doc = OmsGqlQueries.orderExternalIdsDocument()
        assertTrue(doc.contains("productStoreId"), doc)
        // DAR-UI-080: and the order's date, for the return's audit finding (live: 680 of 950 reserved before it).
        assertTrue(doc.contains("orderDate"), doc)
        assertTrue(doc.contains("billToCustomer { firstName lastName }"), doc)
        // DAR-BE-129: the unit read reads its orders through the shared orders document.
        assertTrue((OmsGqlQueries.sharedOrdersPlan().document as String).contains("billToCustomer { firstName lastName }"))
        assertTrue(100 + OmsGqlQueries.ORDERS_ID_CHUNK * 3 <= OmsGqlQueries.ORDERS_RESERVATION,
                "100 per page + 3 scalars x ${OmsGqlQueries.ORDERS_ID_CHUNK} rows must fit the reservation")
    }

    /** DAR-BE-446: the origin order's sales channel rides on the lookup already made (gorjana 2026-12-02: 60 orders 870 -> 930 of 950). */
    @Test
    void theReturnsOriginOrderLookupSelectsTheSalesChannel() {
        assertTrue(OmsGqlQueries.orderExternalIdsDocument().contains("salesChannelEnumId"))
    }

    /**
     * DAR-BE-446: an orderless return's customer, by the party it is from. HotWax answers a party once per role (up to 7,
     * gorjana 1133911), so the lookup asks the CUSTOMER role only: one row a party (16 of 16 probed), 100 a call.
     */
    @Test
    void thePartiesLookupReadsEachCustomersNameOnce() {
        String doc = OmsGqlQueries.customerPartiesDocument()
        assertTrue(doc.contains('parties(query: $q, first: $first, after: $after)'), doc)
        assertTrue(doc.contains("edges { node { partyId firstName lastName } }"), doc)
        assertEquals("roleTypeId:CUSTOMER partyId", OmsGqlQueries.CUSTOMER_PARTY_KEY)
        assertTrue(OmsGqlQueries.PARTIES_ID_CHUNK <= 100, "the parties root refuses first above 100 (FIRST_TOO_LARGE)")
        assertTrue(100 + OmsGqlQueries.PARTIES_ID_CHUNK * 2 <= OmsGqlQueries.PARTIES_RESERVATION, "measured 310 for 100")
    }

    /** Aditi 2026-10-24 (R1 F-100794): "this is a duplicate order": HotWax marks it with an order note, read only when asked. */
    @Test
    void anOrdersNotesAreReadOnlyWhenAsked() {
        assertTrue(OmsGqlQueries.orderGrainPagePlan(["orderId", "notes"] as Set).document.contains("notes(first: 5) { note { noteInfo } }"))
        assertFalse(OmsGqlQueries.orderGrainPagePlan(["orderId"] as Set).document.contains("notes("))
        assertTrue(OmsGqlQueries.orderGrainPagePlan(["orderId", "statuses"] as Set).document.contains("statuses(first: 12) { statusId statusDatetime orderItemSeqId }"))
    }

    /** DAR-BE-151: the brain's order-payments question reads raw OPP rows: a taken and a given-back row per tender. */
    @Test
    void askingForPaymentPreferencesWidensTheSlotsUnderTheQueryCap() {
        Map plan = OmsGqlQueries.orderGrainPagePlan(["orderId", "grandTotal", "paymentPreferences"] as Set)
        assertEquals(OmsGqlQueries.REFNUM_PAYMENT_PREF_SLOTS, plan.paymentSlots)
        assertTrue((plan.document as String).contains("paymentPreferences(first: ${OmsGqlQueries.REFNUM_PAYMENT_PREF_SLOTS}) { paymentMethodTypeId statusId maxAmount }".toString()))
        assertTrue((plan.reservation as int) <= OmsGqlQueries.QUERY_COST_BUDGET + 50)
        assertEquals(OmsGqlQueries.PAYMENT_PREF_SLOTS, OmsGqlQueries.orderGrainPagePlan(["orderId", "notes"] as Set).paymentSlots)
    }

    @Test
    void aReadOfRawPaymentsNeverJoinsTheTwoSlotSharedRead() {
        assertFalse(OmsGqlQueries.sharedOrdersCover(["orderId", "externalId", "paymentPreferences"] as Set))
    }

    /**
     * DAR-BE-239, the prod shape (DOLLS_KILL daily, 2026-11-10): no projection, no filter, a rule on paymentRefNums. It
     * took the two-slot shared read and the rule passed 1,608 of 1,608. Now it reads its own five slots of manualRefNum
     * and keeps the shared read's whole record; a run whose rules read only covered fields stays on the shared read, and a
     * name the read cannot select is left out rather than failing a scheduled run.
     */
    @Test
    void aRunsRuleFieldsAreReadEvenWithoutAProjection() {
        Set<String> required = OmsGqlQueries.withReadFields(OmsGqlQueries.requiredFields(null, null),
                ["isCompleted", "paymentRefNums"])
        assertTrue(required.containsAll(OmsGqlQueries.SHARED_ORDER_FIELDS), required.toString())
        assertFalse(OmsGqlQueries.sharedOrdersCover(required))
        Map plan = OmsGqlQueries.orderGrainPagePlan(required)
        assertEquals(true, plan.paymentRefNums)
        assertTrue((plan.document as String).contains("manualRefNum"), plan.document as String)

        assertTrue(OmsGqlQueries.sharedOrdersCover(OmsGqlQueries.withReadFields(null, ["isCompleted", "hasPaymentPreference"])))
        // DAR-BE-434: derived from statusId like isCompleted, so a rule on it stays on the shared read.
        assertTrue(OmsGqlQueries.withReadFields(null, ["isCancelled"])?.contains("isCancelled"))
        assertTrue(OmsGqlQueries.sharedOrdersCover(OmsGqlQueries.withReadFields(null, ["isCancelled", "isCompleted"])))
        assertNull(OmsGqlQueries.withReadFields(null, ["isFulfilled"]))
        assertEquals(["productStoreId", "paymentRefNums"] as Set,
                OmsGqlQueries.withReadFields(["productStoreId"] as Set, ["paymentRefNums", "\$.records[*].nope", "nope"]))
    }

    @Test
    void keepingPaymentPreferencesKeepsTheSlotsFullFlag() {
        assertTrue(OmsGqlQueries.keepWithCompanions(["orderId", "paymentPreferences"] as Set).contains("paymentPreferenceSlotsFull"))
        // DAR-BE-453: and an order's basic facts, the ship groups with their full flag.
        assertEquals(["orderId", "billToCustomer", "salesChannelEnumId", "shipGroups", "shipGroupsFull"],
                OmsGqlQueries.keepWithCompanions(["orderId"] as Set) as List)
        assertNull(OmsGqlQueries.keepWithCompanions(null))
    }


    /**
     * DAR-BE-153: a rule on the OPPs' Shopify transaction ids reads manualRefNum alone from five slots (an order holding the probe's most, four, is not cut short). HotWax bills every
     * slot asked for, at 1 + its fields, so the page stays within 15% of the two-slot presence read's (47 against 53
     * orders), where the full four-field row at six slots fit 22.
     */
    @Test
    void askingForPaymentRefNumsReadsOnlyManualRefNumFromFiveSlots() {
        Map plan = OmsGqlQueries.orderGrainPagePlan(PRESENCE_KEEP + ["paymentRefNums"] as Set)
        Map lean = OmsGqlQueries.orderGrainPagePlan(PRESENCE_KEEP)
        assertEquals(5, OmsGqlQueries.REFNUM_PAYMENT_PREF_SLOTS)
        assertEquals(OmsGqlQueries.REFNUM_PAYMENT_PREF_SLOTS, plan.paymentSlots)
        assertEquals(true, plan.paymentRefNums)
        assertTrue((plan.document as String).contains("paymentPreferences(first: 5) { manualRefNum }"), plan.document as String)
        assertTrue((plan.pageSize as int) * 100 >= (lean.pageSize as int) * 85, "${plan.pageSize} vs ${lean.pageSize}")
        assertTrue((plan.reservation as int) <= OmsGqlQueries.QUERY_COST_BUDGET + 50)

        assertEquals(OmsGqlQueries.PAYMENT_PREF_SLOTS, lean.paymentSlots)
        assertTrue((lean.document as String).contains("paymentPreferences(first: 2) { paymentMethodTypeId statusId maxAmount }"))
    }

    @Test
    void anotherPaymentFieldBesideTheIdsReadsTheFullRow() {
        String doc = OmsGqlQueries.orderGrainPagePlan(PRESENCE_KEEP + ["paymentRefNums", "paymentMethodTypeIds"] as Set).document
        assertTrue(doc.contains("paymentPreferences(first: 5) { paymentMethodTypeId statusId maxAmount manualRefNum }"), doc)
    }

    /** A slot costs 1 + its fields: 3 fields -> 4 measured (DAR-BE-064); 7 fields: 25 x 6 COST_EXCEEDED, 15 x 4 not (2026-10-28). */
    @Test
    void aSlotCostsOnePlusItsFields() {
        assertEquals(4.0d, OmsGqlQueries.slotCost(["paymentMethodTypeId", "statusId", "maxAmount"]))
        assertEquals(2.0d, OmsGqlQueries.slotCost(["manualRefNum"]))
        // The measured pages, through the cost model itself (these were literal arithmetic, touching no code).
        double seven = OmsGqlQueries.slotCost(["a", "b", "c", "d", "e", "f", "g"])
        // DAR-BE-453: plus the eighth header field on every order.
        double extra = OmsGqlQueries.EXTRA_SCALAR_COST
        assertEquals((int) Math.ceil(1500 + 25 * extra), OmsGqlQueries.estimatedPageCost(25, 6, 0, [], seven), "25 x 6 slots was refused at the 1000 cap")
        assertEquals((int) Math.ceil(700 + 15 * extra), OmsGqlQueries.estimatedPageCost(15, 4, 0, [], seven), "15 x 4 slots went through")
    }

    @Test
    void theSharedOrdersReadDoesNotCoverPaymentRefNums() {
        // It reads two slots without manualRefNum, so a run that needs the ids reads its own.
        assertFalse(OmsGqlQueries.sharedOrdersCover(["orderId", "externalId", "paymentRefNums"] as Set))
    }

    // DAR-BE-157: the whole-catalogue product sweeps read what sellability and the key need, nothing nested.
    @Test
    void theProductSweepsReadTheSellabilityFieldsAndTheNetsuiteId() {
        String products = OmsGqlQueries.productsSweepDocument()
        ["productId", "productTypeId", "isVirtual", "salesDiscontinuationDate"].each { assertTrue(products.contains(it), it) }
        assertTrue(products.startsWith("query ") && products.contains("pageInfo { hasNextPage endCursor }"))
        String ids = OmsGqlQueries.netsuiteIdsSweepDocument()
        assertTrue(ids.contains("goodIdentifications(") && ids.contains("idValue thruDate"))
        assertEquals("goodIdentificationTypeId:NETSUITE_PRODUCT_ID", OmsGqlQueries.NETSUITE_PRODUCT_ID_FILTER)
        assertEquals(100, OmsGqlQueries.PRODUCT_PAGE_SIZE)
    }

    // DAR-BE-251: the daily order runs' item-count rule (Shopify units = HotWax units). Like paymentRefNums, a rule naming
    // itemQuantity on a run with no projection must reach its own read, which sums the items; nothing is nested.
    @Test
    void aRuleOnItemQuantityGetsItsOwnReadThatAsksTheItems() {
        Set<String> required = OmsGqlQueries.withReadFields(OmsGqlQueries.requiredFields(null, null), ["isCompleted", "itemQuantity"])
        assertTrue(required.contains("itemQuantity"))
        assertFalse(OmsGqlQueries.sharedOrdersCover(required), "the shared read never sums items")
        Map plan = OmsGqlQueries.orderGrainPagePlan(required)
        assertEquals(true, plan.itemQuantity)
        assertFalse((plan.document as String).contains("orderItems"), "summed from the items read, not nested: ${plan.document}")
        assertEquals(false, OmsGqlQueries.orderGrainPagePlan(OmsGqlQueries.SHARED_ORDER_FIELDS).itemQuantity)
        assertTrue(OmsGqlQueries.orderItemQuantitiesDocument().contains("quantity"))
    }

    /**
     * S99-025 (OC224): a <list>Full flag is computed from its list, so asking for the flag reads the list at the same first: N,
     * keeping the list keeps its flag, and the shared read covers a flag only when it reads the list (shipGroups, not notes).
     */
    @Test
    void aListsFullFlagReadsItsListAndTravelsWithIt() {
        OmsGqlQueries.NESTED_FULL_FLAGS.each { String list, String flag ->
            Map field = OmsGqlQueries.NESTED_FIELDS[list]
            assertTrue((field.selection as String).startsWith("${list}(first: ${field.limit})".toString()), "${list}: ${field.selection}")
            String document = OmsGqlQueries.orderGrainPagePlan(["orderId", flag] as Set).document
            assertTrue(document.contains(field.selection as String), "asking ${flag} reads ${list}")
            assertTrue(OmsGqlQueries.keepWithCompanions(["orderId", list] as Set).contains(flag), "keeping ${list} keeps ${flag}")
        }
        assertTrue(OmsGqlQueries.sharedOrdersCover(["orderId", "shipGroupsFull"] as Set), "the shared read reads shipGroups")
        assertFalse(OmsGqlQueries.sharedOrdersCover(["orderId", "notesFull"] as Set), "the shared read reads no notes")
    }

    /**
     * DAR-BE-445: moqui-gql refuses `first` above MAX_PAGE_SIZE on every root (FIRST_TOO_LARGE). returnAdjustments at 250
     * failed R9's UAT play on 2026-12-02 ("'first: 250' on 'returnAdjustments' exceeds maxFirst 100"); the unit fakes have
     * no ceiling, so every page size is held to it here, including a root added later.
     */
    @Test
    void everyPageSizeStaysWithinMoquiGqlsFirstCeiling() {
        Map<String, Integer> sizes = OmsGqlQueries.declaredFields
                .findAll { java.lang.reflect.Modifier.isStatic(it.modifiers) && it.name.endsWith("_PAGE_SIZE") }
                .collectEntries { java.lang.reflect.Field f -> f.accessible = true; [(f.name): (f.get(null) as Integer)] }
        assertTrue(sizes.size() >= 10, "the page sizes were found: ${sizes.keySet()}")
        sizes.each { String name, Integer size ->
            assertTrue(size > 0 && size <= OmsGqlQueries.MAX_PAGE_SIZE, "${name} = ${size}, outside 1..${OmsGqlQueries.MAX_PAGE_SIZE}")
        }
    }

    /**
     * DAR-BE-455. The open-order snapshot asks only what every HotWax build filters on (orderTypeId, statusId as an OR list,
     * orderDate) and selects three scalars, priced on the requested first under the 1000 cap.
     */
    @Test
    void theOpenOrdersReadNamesTheOpenStatusesAndStaysUnderTheCap() {
        assertEquals("orderTypeId:SALES_ORDER statusId:ORDER_CREATED,ORDER_PROCESSING,ORDER_APPROVED,ORDER_SENT,ORDER_HOLD " +
                "orderDate:>=2026-12-01T05:00:00Z orderDate:<2026-12-05T12:00:00Z",
                OmsGqlQueries.openOrdersFilter("2026-12-01T05:00:00Z", "2026-12-05T12:00:00Z"))
        assertFalse(OmsGqlQueries.openOrdersFilter("a", "b").contains("-statusId"), "a negated status is refused by HotWax")
        assertTrue(OmsGqlQueries.openOrdersDocument().contains("edges { node { orderId statusId orderDate } }"))
        assertTrue(OmsGqlQueries.OPEN_ORDERS_RESERVATION >= 100 + OmsGqlQueries.OPEN_ORDERS_PAGE_SIZE * 3 &&
                OmsGqlQueries.OPEN_ORDERS_RESERVATION <= OmsGqlQueries.QUERY_COST_BUDGET)
        assertEquals("orderDate:>=a orderDate:<b", OmsGqlQueries.placedInFilter("a", "b"))
    }

    /**
     * DAR-BE-181: the exchange fold runs where isCompleted is kept, and always on the shared read, so every caller of one
     * read sees the same isCompleted and a read keeping it still joins the shared one.
     */
    @Test
    void theExchangeFoldRunsWhereIsCompletedIsKeptAndAlwaysOnTheSharedRead() {
        assertEquals(true, OmsGqlQueries.sharedOrdersPlan().exchangeCompletion)
        assertEquals(true, OmsGqlQueries.orderGrainPagePlan(["orderId", "isCompleted"] as Set<String>).exchangeCompletion)
        assertEquals(true, OmsGqlQueries.orderGrainPagePlan(null).exchangeCompletion, "no projection keeps every field")
        assertEquals(false, OmsGqlQueries.orderGrainPagePlan(["orderId", "statusId"] as Set<String>).exchangeCompletion)
        assertTrue(OmsGqlQueries.sharedOrdersCover(["orderId", "isCompleted"] as Set<String>))
    }
}
