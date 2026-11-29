package darpan.hotwax.oms

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull

/**
 * DAR-OPS-029 (OC242, security). An OMS answer's number goes through darpan's BoundedDecimal: 1E999999999 is never summed
 * or written out (a billion digits) and NaN never aborts the read (NumberFormatException). Each test opens with a NaN case,
 * which ran red and stopped it there; the 1E999999999 cases are red by construction, not run red (about 1 GB each).
 */
@Timeout(10)
class OmsBoundedNumberTests {

    private static Map refunded(String id, Object amount) {
        return [orderPaymentPreferenceId: id, paymentPreference: [statusId: "PAYMENT_REFUNDED", maxAmount: amount]]
    }

    @Test
    void aReturnCreditCountsOnlyAmountsItCanBound() {
        assertEquals(new BigDecimal("60.00"), OmsGqlReturnAssembler.creditOf([refunded("P1", "NaN"), refunded("P2", "60.00")]))
        assertEquals(new BigDecimal("60.00"), OmsGqlReturnAssembler.creditOf([refunded("P1", new BigDecimal("1E999999999")), refunded("P2", "60.00")]))
        assertEquals(new BigDecimal("60.00"), OmsGqlReturnAssembler.creditOf([refunded("P1", new BigDecimal("100E2147483647")), refunded("P2", "60.00")]))
    }

    @Test
    void aReturnLineNumberItCannotBoundIsNoNumber() {
        Map node = [returnId: "M1", statusId: "RETURN_COMPLETED", entryDate: "2026-10-02T14:04:00.688Z", identifications: []]
        Map item = [returnId: "M1", returnItemSeqId: "01", orderId: "GR1", orderItemSeqId: "00101", returnQuantity: 1, receivedQuantity: 0,
                    returnPrice: 140.000, statusId: "RETURN_COMPLETED", returnTypeId: "RTN_REFUND"]
        Map nan = (Map) ((List) OmsGqlReturnAssembler.build(node, [item + [returnPrice: Double.NaN]], [:]).items)[0]
        assertNull(nan.returnPrice)
        assertEquals(0, BigDecimal.ZERO.compareTo((BigDecimal) nan.lineAmount), "a price it cannot read adds nothing")
        Map huge = (Map) ((List) OmsGqlReturnAssembler.build(node, [item + [returnQuantity: new BigDecimal("1E999999999")]], [:]).items)[0]
        assertNull(huge.returnQuantity)
        Map plain = (Map) ((List) OmsGqlReturnAssembler.build(node, [item], [:]).items)[0]
        assertEquals("140", plain.returnPrice.toString())
    }

    @Test
    void anOrderTotalItCannotBoundIsNoTotal() {
        Map order = [orderId: "M153320", orderName: "#GOR1", externalId: "6678687481987",
                     shipGroups: [[items: [[orderItemSeqId: "01", externalId: "1", quantity: 1, statusId: "ITEM_COMPLETED", productId: "11454"]]]]]
        assertNull(((Map) ((List) OmsOrderLineUnitSupport.flattenOrderToUnits(order + [grandTotal: "NaN"]).units)[0]).orderGrandTotal)
        assertNull(((Map) ((List) OmsOrderLineUnitSupport.flattenOrderToUnits(order + [grandTotal: "1E999999999"]).units)[0]).orderGrandTotal)
        assertEquals("140", ((Map) ((List) OmsOrderLineUnitSupport.flattenOrderToUnits(order + [grandTotal: "140.00"]).units)[0]).orderGrandTotal.toString())
    }

    @Test
    void anItemQuantityItCannotBoundCountsNothing() {
        List<Map> orders = [[orderId: "M1"]]
        OmsGqlOrderGrainAssembler.putItemQuantities(orders, [[orderId: "M1", orderItemSeqId: "01", quantity: Double.NaN],
                                                             [orderId: "M1", orderItemSeqId: "02", quantity: 2]])
        assertEquals("2", orders[0].itemQuantity)
        OmsGqlOrderGrainAssembler.putItemQuantities(orders, [[orderId: "M1", orderItemSeqId: "01", quantity: "1E999999999"],
                                                             [orderId: "M1", orderItemSeqId: "02", quantity: new BigDecimal("1E999999999")],
                                                             [orderId: "M1", orderItemSeqId: "03", quantity: "1.000000"]])
        assertEquals("1", orders[0].itemQuantity)
    }

    @Test
    void anOrderGrandTotalItCannotBoundIsKeptAsItCame() {
        Map base = [orderId: "M1", orderName: "#GM1", externalId: "SHM1", statusId: "ORDER_COMPLETED", orderTypeId: "SALES_ORDER",
                    orderDate: "2026-09-24T17:00:00Z", paymentPreferences: []]
        assertEquals("NaN", OmsGqlOrderGrainAssembler.assemble([base + [grandTotal: "NaN"]], [])[0].grandTotal)
        assertEquals("1E999999999", OmsGqlOrderGrainAssembler.assemble([base + [grandTotal: "1E999999999"]], [])[0].grandTotal)
        assertEquals(new BigDecimal("96.90"), OmsGqlOrderGrainAssembler.assemble([base + [grandTotal: "96.90"]], [])[0].grandTotal)
        assertEquals(2, ((BigDecimal) OmsGqlOrderGrainAssembler.assemble([base + [grandTotal: "96.90"]], [])[0].grandTotal).scale())
    }
}
