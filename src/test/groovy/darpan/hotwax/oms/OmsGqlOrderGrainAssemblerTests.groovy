package darpan.hotwax.oms

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-064 Task 4. A SHAPE contract: the output is fed to the same shapePageRecords the REST path
 * uses, so the decisive tests run the REAL REST shaper over the assembled documents.
 */
class OmsGqlOrderGrainAssemblerTests {

    private static Map order(String id, List opps = []) {
        return [orderId: id, orderName: "#G" + id, externalId: "SH" + id, statusId: "ORDER_COMPLETED",
                orderTypeId: "SALES_ORDER", orderDate: "2026-09-24T17:00:00Z", grandTotal: 10, paymentPreferences: opps]
    }

    private static Map opp(String method, String status = "PAYMENT_SETTLED") {
        return [paymentMethodTypeId: method, statusId: status, maxAmount: 10]
    }

    private static Map exch(String fromOrderId, String toOrderId) {
        return [orderId: fromOrderId, orderItemSeqId: "00101", toOrderId: toOrderId, toOrderItemSeqId: "_NA_",
                orderItemAssocTypeId: "EXCHANGE"]
    }

    @Test
    void anOrderWithAnOppReadsY() {
        Map o = OmsGqlOrderGrainAssembler.assemble([order("M1", [opp("CREDIT_CARD")])], [])[0]
        assertEquals("Y", o.hasPaymentPreference)
        assertEquals("CREDIT_CARD", o.paymentMethodTypeIds)
    }

    @Test
    void anOrderWithNoOppReadsN() {
        Map o = OmsGqlOrderGrainAssembler.assemble([order("M1", [])], [])[0]
        assertEquals("N", o.hasPaymentPreference)
        assertEquals("", o.paymentMethodTypeIds)
    }

    @Test
    void onlyACompletedOrderReadsCompleted() {
        // DAR-BE-125 (R20): compared against Shopify isFulfilled, so both sides emit "Y"/"N".
        Map completed = OmsGqlOrderGrainAssembler.assemble([order("M1")], [])[0]
        Map approved = OmsGqlOrderGrainAssembler.assemble([order("M2") + [statusId: "ORDER_APPROVED"]], [])[0]
        assertEquals("Y", completed.isCompleted)
        assertEquals("N", approved.isCompleted)
    }

    @Test
    void onlyACancelledOrderReadsCancelled() {
        // DAR-BE-434 (RAILS R13): compared against Shopify isCancelled ("isCancelled requires isCancelled").
        Map cancelled = OmsGqlOrderGrainAssembler.assemble([order("M1") + [statusId: "ORDER_CANCELLED"]], [])[0]
        Map completed = OmsGqlOrderGrainAssembler.assemble([order("M2")], [])[0]
        Map approved = OmsGqlOrderGrainAssembler.assemble([order("M3") + [statusId: "ORDER_APPROVED"]], [])[0]
        assertEquals("Y", cancelled.isCancelled)
        assertEquals("N", completed.isCancelled)
        assertEquals("N", approved.isCancelled)
    }

    @Test
    void aCancelledOppStillCountsAsPresentInV1() {
        // Spec D4: "missing" means zero rows; a cancelled OPP is a different finding, sized by P0.
        Map o = OmsGqlOrderGrainAssembler.assemble([order("M1", [opp("CREDIT_CARD", "PAYMENT_CANCELLED")])], [])[0]
        assertEquals("Y", o.hasPaymentPreference)
    }

    @Test
    void anOrderAtTheSlotCapStillReadsAsHavingAnOpp() {
        List opps = (1..OmsGqlQueries.PAYMENT_PREF_SLOTS).collect { opp("GIFT_CARD") }
        Map o = OmsGqlOrderGrainAssembler.assemble([order("M1", opps)], [])[0]
        assertEquals("Y", o.hasPaymentPreference)
        assertEquals(true, o.paymentPreferenceSlotsFull)
    }

    @Test
    void methodsAreDistinctAndSorted() {
        Map o = OmsGqlOrderGrainAssembler.assemble([order("M1", [opp("GIFT_CARD"), opp("CREDIT_CARD"), opp("GIFT_CARD")])], [])[0]
        assertEquals("CREDIT_CARD,GIFT_CARD", o.paymentMethodTypeIds)
    }

    /** DAR-BE-318: the real exchange scan finds a grafted order; a window read writes it flagged, a read by key leaves it out. */
    @Test
    void theRealExchangeScanFlagsAGraftedOrder() {
        List assembled = OmsGqlOrderGrainAssembler.assemble(
                [order("M1", [opp("CREDIT_CARD")]), order("M2", [opp("CREDIT_CARD")])], [exch("M2", "M0")])
        Map shaped = OmsExtractSupport.shapePageRecords(assembled, null, null, null)
        assertEquals(1, shaped.excludedExchangeOrderCount)
        assertEquals(1, shaped.flaggedExchangeOrderCount)
        assertEquals("M0", ((Map) ((List) shaped.excludedExchangeOrders)[0]).toOrderId)
        assertTrue((shaped.serializedRecords as String).contains("\"orderId\":\"M1\""))
        assertTrue((shaped.serializedRecords as String).contains("\"isExchangeOrder\":\"Y\""))

        Map keyed = OmsExtractSupport.shapePageRecords(assembled, [exchangeExclusionAtRead: true], null, null)
        assertEquals(1, keyed.excludedExchangeOrderCount)
        assertTrue(!(keyed.serializedRecords as String).contains("\"orderId\":\"M2\""))
        assertTrue((keyed.serializedRecords as String).contains("\"isExchangeOrder\":\"N\""), "a read by key says N on what it keeps")
        assertTrue(!(keyed.serializedRecords as String).contains("\"isExchangeOrder\":\"Y\""))
    }

    @Test
    void aNonExchangeAssocOrOneForAnotherOrderIsNeverGrafted() {
        // If the two-term query does not AND server-side, the type is still enforced here.
        List assembled = OmsGqlOrderGrainAssembler.assemble([order("M1")],
                [exch("M1", "M0") + [orderItemAssocTypeId: "REPLACEMENT"], exch("M9", "M0")])
        Map shaped = OmsExtractSupport.shapePageRecords(assembled, null, null, null)
        assertEquals(0, shaped.excludedExchangeOrderCount)
    }

    @Test
    void theDerivedFieldsSurviveTheRealProjection() {
        List assembled = OmsGqlOrderGrainAssembler.assemble([order("M1", [])], [])
        Map shaped = OmsExtractSupport.shapePageRecords(assembled, null, null,
                ["orderId", "externalId", "hasPaymentPreference"] as Set)
        assertEquals('{"orderId":"M1","externalId":"SHM1","hasPaymentPreference":"N","isExchangeOrder":"N"}', shaped.serializedRecords)
    }

    @Test
    void shipGroupsBecomeAPlainListWhenSelected() {
        Map node = order("M1") + [shipGroups: [edges: [[node: [shipGroupSeqId: "00001", facilityId: "99"]]]]]
        Map o = OmsGqlOrderGrainAssembler.assemble([node], [])[0]
        assertTrue(o.shipGroups instanceof List)
        assertEquals("99", ((Map) ((List) o.shipGroups)[0]).facilityId)
    }

    @Test
    void orderDateAndGrandTotalTakeTheRestTypes() {
        // Review I5: REST emits orderDate as epoch millis and grandTotal as a number; GraphQL sends an
        // ISO instant and a decimal string. The extract promises REST's record shape.
        Map o = OmsGqlOrderGrainAssembler.assemble([order("M1") + [orderDate: "2026-09-24T17:00:00Z", grandTotal: "96.98"]], [])[0]
        assertEquals(java.time.Instant.parse("2026-09-24T17:00:00Z").toEpochMilli(), o.orderDate)
        assertEquals(new BigDecimal("96.98"), o.grandTotal)
    }

    @Test
    void valuesThatDoNotParseAreLeftAsTheyCame() {
        Map o = OmsGqlOrderGrainAssembler.assemble([order("M1") + [orderDate: "not-a-date", grandTotal: null]], [])[0]
        assertEquals("not-a-date", o.orderDate)
        assertEquals(null, o.grandTotal)
    }

    // DAR-BE-153. Each case is a gorjana prod order's OPPs (probe 2026-10-28): manualRefNum is the Shopify transaction id.
    private static Map ref(String method, String status, String refNum) {
        return [paymentMethodTypeId: method, statusId: status, maxAmount: 1, manualRefNum: refNum]
    }

    @Test
    void paymentRefNumsAreTheOppsShopifyTransactionIdsSortedAndDistinct() {
        // #GOR197298413's original order M1058338: the card capture, an exchange top-up taken a month later, and the
        // exchange tenders that moved both to EXC-#GOR197298413-1 (one with an EPRA- id, one with none).
        List opps = [ref("EXT_SHOP_PAYMENTS", "PAYMENT_SETTLED", "20766330257539"), ref("EXCHANGE_CREDIT", "PAYMENT_REFUNDED", null),
                     ref("EXCHANGE_PAYMENT", "PAYMENT_REFUNDED", "EPRA-20853219360899"), ref("EXT_SHOP_PAYMENTS", "PAYMENT_SETTLED", "20853219360899")]
        Map o = OmsGqlOrderGrainAssembler.assemble([order("M1058338", opps)], [], OmsGqlQueries.REFNUM_PAYMENT_PREF_SLOTS, true)[0]
        assertEquals("20766330257539,20853219360899,EPRA-20853219360899", o.paymentRefNums)
        assertEquals(false, o.paymentPreferenceSlotsFull)
    }

    @Test
    void anOrderWithNoOppOrNoIdsHasNoPaymentRefNums() {
        // EXC-#GOR197405957-1 (M1188468): paid only by exchange credit, which names no Shopify transaction.
        assertEquals("", OmsGqlOrderGrainAssembler.assemble([order("M1188468", [ref("EXCHANGE_CREDIT", "PAYMENT_SETTLED", "")])], [],
                OmsGqlQueries.REFNUM_PAYMENT_PREF_SLOTS, true)[0].paymentRefNums)
        assertEquals("", OmsGqlOrderGrainAssembler.assemble([order("M1")], [], OmsGqlQueries.REFNUM_PAYMENT_PREF_SLOTS, true)[0].paymentRefNums)
    }

    @Test
    void aReadOfTheIdsAloneClaimsNoPaymentMethods() {
        // The page asked manualRefNum only, so the rows carry no method: paymentMethodTypeIds is left out, not "".
        Map o = OmsGqlOrderGrainAssembler.assemble([order("M1", [[manualRefNum: "2"], [manualRefNum: "1"], [manualRefNum: "2"]])], [],
                OmsGqlQueries.REFNUM_PAYMENT_PREF_SLOTS, true)[0]
        assertEquals("1,2", o.paymentRefNums)
        assertEquals("Y", o.hasPaymentPreference)
        assertFalse(o.containsKey("paymentMethodTypeIds"))
        assertEquals("", OmsGqlOrderGrainAssembler.assemble([order("M2")], [])[0].paymentMethodTypeIds)
    }

    @Test
    void aReadThatDidNotAskForTheIdsCarriesNoPaymentRefNums() {
        assertFalse(OmsGqlOrderGrainAssembler.assemble([order("M1", [opp("CREDIT_CARD")])], [])[0].containsKey("paymentRefNums"))
    }

    @Test
    void aReadThatFilledEverySlotLeavesPaymentRefNumsUnread() {
        // A seventh OPP may hold the id the rule looks for, so the list is not claimed: null, not a short list.
        List opps = (1..OmsGqlQueries.REFNUM_PAYMENT_PREF_SLOTS).collect { ref("EXT_SHOP_PAYMENTS", "PAYMENT_SETTLED", "${100 + it}") }
        Map o = OmsGqlOrderGrainAssembler.assemble([order("M1", opps)], [], OmsGqlQueries.REFNUM_PAYMENT_PREF_SLOTS, true)[0]
        assertEquals(true, o.paymentPreferenceSlotsFull)
        assertNull(o.paymentRefNums)
        assertTrue(o.containsKey("paymentRefNums"))
    }

    // DAR-BE-251. RAILS #42424EU (POS, 2026-11-12): one Shopify line of 8 is eight HotWax rows of 1, so the order's units
    // are summed from its rows, never taken from orderItemCount (1).
    @Test
    void itemQuantityIsTheSumOfTheOrdersItemRows() {
        List<Map> orders = [[orderId: "M1"], [orderId: "M2"], [orderId: "M3"]]
        // HotWax answers quantity as a JSON number (live RAILS 2026-11-12: every order read 0 while only text was summed).
        List<Map> rows = (1..8).collect { [orderId: "M1", orderItemSeqId: String.format("%02d", it), quantity: it % 2 ? 1 : 1.0d] } +
                [[orderId: "M2", orderItemSeqId: "01", quantity: "2"], [orderId: "M2", orderItemSeqId: "01", quantity: "2"],
                 [orderId: "OTHER", orderItemSeqId: "01", quantity: "5"]]
        OmsGqlOrderGrainAssembler.putItemQuantities(orders, rows)
        assertEquals(["8", "2", "0"], orders.collect { it.itemQuantity },
                "eight rows of 1 are 8; a row a page repeats counts once; an order with no item row is 0, never blank")
    }

    // DAR-BE-300. MALBON #931985 (2026-11-18): Shopify 6 units on the original, HotWax 2 on it + 4 on its EXC- orders.
    @Test
    void anExchangeOrdersUnitsCountOnItsOriginal() {
        List<Map> orders = [[orderId: "M1"], [orderId: "M2"]]
        List<Map> rows = [[orderId: "M1", orderItemSeqId: "01", quantity: 1], [orderId: "M1", orderItemSeqId: "02", quantity: 1],
                          [orderId: "E1", orderItemSeqId: "01", quantity: 3], [orderId: "E2", orderItemSeqId: "01", quantity: 1],
                          [orderId: "E3", orderItemSeqId: "01", quantity: 9]]
        OmsGqlOrderGrainAssembler.putItemQuantities(orders, rows, [E1: "M1", E2: "M1", E3: "M9", E4: "M2"])
        assertEquals(["6", "0"], orders.collect { it.itemQuantity },
                "both exchanges add to M1; an exchange of an order not on the page, or with no item row, adds nothing")
    }

    /**
     * S99-025 (OC224): identifications, shipGroups, notes and statuses are read with first: N, so a list holding N rows may
     * be cut short. Its <list>Full flag says so; a list below N is complete, and an empty or unread list carries no flag.
     */
    @Test
    void aNestedListThatFillsItsFirstNIsFlaggedFull() {
        Map full = order("F1") + [identifications: (1..5).collect { [orderIdentificationTypeId: "T", idValue: "${it}"] },
                notes: (1..5).collect { [note: [noteInfo: "n${it}"]] }, statuses: (1..12).collect { [statusId: "S${it}"] },
                shipGroups: [edges: (1..3).collect { [node: [shipGroupSeqId: "0000${it}"]] }]]
        Map part = order("P1") + [identifications: [[idValue: "1"]], notes: (1..4).collect { [note: [noteInfo: "n"]] },
                statuses: (1..11).collect { [statusId: "S"] }, shipGroups: [edges: [[node: [shipGroupSeqId: "00001"]]]]]
        Map none = order("N1") + [identifications: [], notes: null, shipGroups: [edges: []]]
        List<Map> out = OmsGqlOrderGrainAssembler.assemble([full, part, none], [])
        assertEquals([true, true, true, true], ["identificationsFull", "shipGroupsFull", "notesFull", "statusesFull"].collect { out[0].get(it) })
        assertEquals([false, false, false, false], ["identificationsFull", "shipGroupsFull", "notesFull", "statusesFull"].collect { out[1].get(it) })
        assertTrue(["identificationsFull", "shipGroupsFull", "notesFull", "statusesFull"].every { !out[2].containsKey(it) },
                "an empty list is not cut short, and an unread one claims nothing: ${out[2]}")
    }
}

/**
 * DAR-BE-457 (Aditi: "you should check item fulfilments too"): the Shopify lines HotWax has finished shipping, from the
 * order's items (externalId = the Shopify line id), compared by "closedLineIds contains all completedLineIds".
 */
class OmsCompletedLineIdsTests {

    private static Map item(Object line, String status, String seq = null) {
        return [externalId: line, statusId: status, orderItemSeqId: seq]
    }

    @Test void aLineWhoseItemsAreAllCompletedIsCompleted() {
        assertEquals("11,12", OmsGqlOrderGrainAssembler.completedLineIds([item("12", "ITEM_COMPLETED"), item("11", "ITEM_COMPLETED")]))
    }

    @Test void anOpenItemKeepsItsLineOut() {
        assertEquals("11", OmsGqlOrderGrainAssembler.completedLineIds([item("11", "ITEM_COMPLETED"), item("12", "ITEM_APPROVED")]))
    }

    @Test void aSplitLineStillShippingIsNotClaimed() {
        // HotWax split line 11 into two items: one shipped, one still approved. Shopify shows it partly fulfilled, rightly.
        assertEquals("", OmsGqlOrderGrainAssembler.completedLineIds([item("11", "ITEM_COMPLETED", "00101"), item("11", "ITEM_APPROVED", "00102")]))
    }

    @Test void aCancelledItemBesideACompletedOneLeavesTheLineCompleted() {
        assertEquals("11", OmsGqlOrderGrainAssembler.completedLineIds([item("11", "ITEM_COMPLETED", "00101"), item("11", "ITEM_CANCELLED", "00102")]))
    }

    @Test void aLineWithOnlyCancelledItemsIsNotCompleted() {
        assertEquals("", OmsGqlOrderGrainAssembler.completedLineIds([item("11", "ITEM_CANCELLED")]))
    }

    @Test void anItemWithNoShopifyLineIsLeftOut() {
        assertEquals("11", OmsGqlOrderGrainAssembler.completedLineIds([item("11", "ITEM_COMPLETED"), item(null, "ITEM_COMPLETED"), item(" ", "ITEM_COMPLETED")]))
    }

    @Test void noItemIsEmptyAndItemsNotReadClaimNothing() {
        assertEquals("", OmsGqlOrderGrainAssembler.completedLineIds([]))
        assertNull(OmsGqlOrderGrainAssembler.completedLineIds(null))
    }

    @Test void aRuleReadingCompletedLineIdsReadsTheItems() {
        // One items read by order id serves it: the plan turns on the same orderItems read, never a second one.
        Map plan = OmsGqlQueries.orderGrainPagePlan(["completedLineIds"] as Set<String>)
        assertTrue(plan.orderItems as boolean)
        assertFalse((plan.document as String).contains("completedLineIds"))
        assertFalse(OmsGqlQueries.sharedOrdersCover(["completedLineIds"] as Set<String>))
    }
}
