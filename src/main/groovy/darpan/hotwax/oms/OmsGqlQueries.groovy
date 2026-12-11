package darpan.hotwax.oms

/**
 * The order-grain GraphQL documents and their variables.
 *
 * COST IS MEASURED, NOT CHOSEN. moqui-gql charges on every REQUESTED list slot, requested cost equals
 * actual cost, and the budget is 1000 hard. Measured on gorjana prod (DAR-BE-064 P0, 2026-10-01):
 *     cost = 100 per page + n x (8 for the always-fields + 4 per paymentPreferences slot)
 *     50 x k1 = 700, 50 x k3 = 1100 (COST_EXCEEDED), 25 x k3 = 600, 25 x k1 = 400
 * Nested lists (2026-09-30 probe, conservative): identifications(5) ~18, shipGroups(3) ~12.5 per order.
 * So the page size is DERIVED from what the run reads; the DAR-BE-052 pass-1 shape (identifications +
 * shipGroups at 50) is always rejected.
 */
class OmsGqlQueries {

    /** moqui-gql's `first` ceiling (FIRST_REQUIRED, max 100). */
    static final int MAX_PAGE_SIZE = 100
    /**
     * DAR-BE-116: the per-query cost a page is sized to. Live gorjana 2026-10-23: the BUCKET was raised to
     * 20000 at 2000/s, but one query is still capped at 1000 (60 returns -> 1260 COST_EXCEEDED, 100
     * returnItems -> 1110). The page sources halve the page on COST_EXCEEDED, so a lower cap costs one call.
     */
    static final int QUERY_COST_BUDGET = 950
    /** Two slots: 1-2 OPPs cover 97% of gorjana orders, and k=3 would force the page down to 40. */
    static final int PAYMENT_PREF_SLOTS = 2
    /**
     * DAR-BE-153: a rule on the OPPs' Shopify transaction ids reads five. An exchange adds OPPs to its ORIGINAL order (the
     * card capture, a top-up, and the exchange tenders that move them), so gorjana's #GOR197298413 holds four, the most
     * in the 300-order probe; a read that fills every slot cannot tell whether one more exists, so four would leave it
     * unchecked.
     */
    static final int REFNUM_PAYMENT_PREF_SLOTS = 5
    static final double PAGE_OVERHEAD = 100d
    static final double EXTRA_SCALAR_COST = 1.5d     // each further header scalar, per order (conservative)
    /** The seven ALWAYS_FIELDS before DAR-BE-453, per order, as measured live (gorjana 2026-10-01). */
    static final double MEASURED_HEADER_COST = 8.0d
    /** The ALWAYS_FIELDS, per order: the measured seven, and salesChannelEnumId (DAR-BE-453) at the conservative scalar cost. */
    static final double HEADER_COST = MEASURED_HEADER_COST + EXTRA_SCALAR_COST
    static final double PER_SLOT_COST = 4.0d
    /** The OPP fields the presence read has always asked. */
    static final List<String> PAYMENT_SLOT_FIELDS = ["paymentMethodTypeId", "statusId", "maxAmount"].asImmutable()
    static final int ASSOC_PAGE_SIZE = 50
    static final int ASSOC_RESERVATION = 350         // measured 300 at first: 50

    /**
     * Top-level scalars proven to exist on the deployed Order type (OmsGraphQlLiveProbe, 2026-09-30). salesChannelEnumId
     * since the 2026-10-28 moqui-gql upgrade (smus-maarg and gorjana SDL): Steve Madden's run excludes POS on it.
     */
    static final Set<String> HEADER_FIELDS = ["orderId", "orderName", "externalId", "statusId", "statusFlowId",
            "orderTypeId", "orderDate", "grandTotal", "currencyUomId", "productStoreId", "salesChannelEnumId",
            "orderItemCount", "lastUpdatedTxStamp"] as Set
    /**
     * Always selected: the compare key, the built-in non-sales filter, and the REST keepFieldsBase. DAR-BE-453: and the
     * order's sales channel, a basic fact of every order (a unit carries its order's), on every tenant's Order type
     * (public SDL, 2026-12-03: gorjana, rails, dollskill, malbon, newera, mephisto and smus-maarg).
     */
    static final List<String> ALWAYS_FIELDS = ["orderId", "orderName", "externalId", "statusId", "orderTypeId",
            "orderDate", "grandTotal", "salesChannelEnumId"]
    /**
     * S99-025 (OC224): each nested list read with first: N (NESTED_FIELDS' limit) and its flag, true when the list holds N
     * rows and so may be cut short. Written only on a list that came back non-empty; asking for a flag reads its list.
     */
    static final Map<String, String> NESTED_FULL_FLAGS = [identifications: "identificationsFull", shipGroups: "shipGroupsFull",
                                                          notes: "notesFull", statuses: "statusesFull"].asImmutable()
    /**
     * Computed by OmsGqlOrderGrainAssembler: from paymentPreferences and statusId, which are always selected, from the items
     * read by order id (itemQuantity, orderItems), and from a nested list (NESTED_FULL_FLAGS).
     */
    static final Set<String> DERIVED_FIELDS = (["hasPaymentPreference", "paymentMethodTypeIds", "paymentPreferenceSlotsFull",
            "isCompleted", "isCancelled", "paymentRefNums", ITEM_QUANTITY_FIELD, ORDER_ITEMS_FIELD, COMPLETED_LINE_IDS_FIELD] +
            NESTED_FULL_FLAGS.values()) as Set
    /**
     * DAR-BE-251: the order's units, the sum of its item rows' quantities (HotWax keeps one row per unit where Shopify has
     * one line of several: #42424EU, 1 line of 8, 8 rows). Equal to Shopify subtotalLineItemsQuantity on 590 of 590 RAILS
     * orders (2026-11-12); orderItemCount is not (it repeats Shopify's line count, 7 of 590 differ). Read from the items by
     * order id, once per page, only when a rule reads it: nested in the orders read it cost a page of 2 orders.
     */
    static final String ITEM_QUANTITY_FIELD = "itemQuantity"
    /**
     * DAR-BE-368 (Aditi: "include the line item details, expecially the SKU", "show both shopify and HW"): the order's
     * items, each with its Shopify line id (externalId), SKU (its product's internalName), quantity and status, for an
     * audit finding to show. Read by order id once per page, only when a read asks for it, like itemQuantity.
     */
    static final String ORDER_ITEMS_FIELD = "orderItems"
    /**
     * DAR-BE-457 (Aditi: "you should check item fulfilments too"): the Shopify lines HotWax has finished shipping, from
     * the same items read as orderItems (OmsGqlOrderGrainAssembler.completedLineIds), compared against Shopify
     * closedLineIds so a partly shipped order's shipped lines are checked too.
     */
    static final String COMPLETED_LINE_IDS_FIELD = "completedLineIds"
    /**
     * DAR-BE-151: the raw OPP rows themselves, kept for the conclusion brain's order-payments question (a tender taken and
     * given back is two rows). Always selected; asking for them widens the read to six slots, like paymentRefNums.
     */
    static final String RAW_PAYMENTS_FIELD = "paymentPreferences"
    /** Nested lists, selected only when something reads them, with their measured per-order cost. */
    static final Map<String, Map> NESTED_FIELDS = [
            identifications: [selection: "identifications(first: 5) { orderIdentificationTypeId idValue }", cost: 18.0d, limit: 5],
            shipGroups     : [selection: "shipGroups(first: 3) { edges { node { shipGroupSeqId facilityId shipmentMethodTypeId } } }", cost: 12.5d, limit: 3],
            // DAR-UI-081 (Aditi: "all findings should have basic order info"): the bill-to customer's name (gorjana
            // 2026-10-26: 60 orders 780 -> 910 requested, ~2.2 an order).
            billToCustomer : [selection: "billToCustomer { firstName lastName }", cost: 2.2d],
            // Aditi 2026-10-24 (R1 F-100794): HotWax marks a duplicate order with a note ("duplicate order"). Estimated.
            notes          : [selection: "notes(first: 5) { note { noteInfo } }", cost: 25.0d, limit: 5],
            // Aditi 2026-10-24: NetSuite bills a fulfilled item within 24 hours; the order's statuses say when it was fulfilled.
            statuses       : [selection: "statuses(first: 12) { statusId statusDatetime orderItemSeqId }", cost: 50.0d, limit: 12],
    ]

    /**
     * The fields the run reads: the projection plus every field the side's Keep reads (DAR-BE-318: darpan's keepRuleFields,
     * where the source-filter fields were). Keep fields are added EVEN WITHOUT a projection (review C1): Spark's Keep on a
     * field the document never selected sets nothing aside. The exchange flag (OmsExtractSupport.IS_EXCHANGE_ORDER_FIELD) is
     * written by the extract after its read, so it is never asked. Null only when there is neither a projection nor a Keep
     * field to ask.
     */
    static Set<String> requiredFields(Set<String> keepFieldSet, Collection<String> keepRuleFields) {
        Set<String> required = new LinkedHashSet<String>(keepFieldSet ?: [])
        (keepRuleFields ?: []).each { String field ->
            if (field?.trim()) required.add(field.trim())
        }
        required.remove(OmsExtractSupport.IS_EXCHANGE_ORDER_FIELD)
        return (keepFieldSet == null && required.isEmpty()) ? null : required
    }

    /**
     * DAR-BE-453 (Aditi 2026-12-03: "dashes are unexeptable for information that is expected when order is created"). What
     * every order read carries, whatever its run asked for: the customer, the sales channel and the ship groups (each
     * group's method), so a finding's card names them. Before, a run's projection decided: Gorjana RS_100518 asked them,
     * Rails RS_100612 and Malbon RS_100562 did not, and their cards drew dashes. Costs a read that asked none of them 16.2
     * an order (ship groups 12.5, bill-to 2.2, sales channel 1.5): a presence-only page holds 26 orders, not 50.
     */
    static final List<String> BASIC_FACT_FIELDS = ["billToCustomer", "salesChannelEnumId", "shipGroups"].asImmutable()

    /**
     * DAR-BE-239: the required fields plus the ones the run's rules read (readFields), so a field this document selects
     * only when asked is asked for. Before, a scheduled run sent no projection, its read was the shared one, and
     * paymentRefNums never came back: the transaction rule passed every order. Not a projection: a run with neither a
     * projection nor a filter keeps the shared read's whole record, and a name this read cannot select is left out (its
     * rule reads a blank, as before), never a failed run.
     */
    static Set<String> withReadFields(Set<String> required, Object readFields) {
        Set<String> asked = (readFields instanceof Collection ? (Collection) readFields : []).collect { (it as String)?.trim() }
                .findAll { String f -> f && orderFieldSelectable(f) } as Set<String>
        if (!asked) return required
        return new LinkedHashSet<String>(required == null ? SHARED_ORDER_FIELDS : required) + asked
    }

    /**
     * Whether the order document can supply this field: a header scalar, a derived field, a nested list, or the raw payment
     * rows. orderGrainPagePlan refuses any other; DAR-BE-318's kept-copy union keeps only these (OmsKeptRecordsServing).
     */
    static boolean orderFieldSelectable(String f) {
        return HEADER_FIELDS.contains(f) || DERIVED_FIELDS.contains(f) || NESTED_FIELDS.containsKey(f) || f == RAW_PAYMENTS_FIELD
    }

    static Map orderGrainPagePlan(Set<String> requiredFields) {
        // DAR-BE-453: whatever a run asks, the page reads an order's basic facts (the shared read always has).
        Set<String> wanted = new LinkedHashSet<String>(requiredFields ?: ([] as Set<String>))
        wanted.addAll(BASIC_FACT_FIELDS)
        List<String> unknown = wanted.findAll { String f -> !orderFieldSelectable(f) }.sort()
        if (unknown) {
            throw new IllegalArgumentException("The OMS GraphQL order extract cannot supply field(s) ${unknown}. " +
                    "A filter or projection on a field the document does not carry would silently not apply " +
                    "(an exclusion filter on a missing field excludes nothing). Known fields: " +
                    "${(HEADER_FIELDS + DERIVED_FIELDS + NESTED_FIELDS.keySet()).sort()}. " +
                    "Add the field to OmsGqlQueries.")
        }
        LinkedHashSet<String> scalars = new LinkedHashSet<String>(ALWAYS_FIELDS)
        wanted.findAll { HEADER_FIELDS.contains(it) }.each { scalars.add(it) }
        List<String> nested = NESTED_FIELDS.keySet().findAll { wanted.contains(it) || wanted.contains(NESTED_FULL_FLAGS[it]) } as List<String>

        int extraScalars = scalars.size() - ALWAYS_FIELDS.size()
        boolean refNums = wanted.contains("paymentRefNums")
        // DAR-BE-151: a read keeping the raw OPP rows asks the wider slots too.
        boolean rawPayments = wanted.contains(RAW_PAYMENTS_FIELD)
        int slots = refNums || rawPayments ? REFNUM_PAYMENT_PREF_SLOTS : PAYMENT_PREF_SLOTS
        // DAR-BE-153: HotWax bills every slot asked for, filled or not, so a read of the ids alone asks manualRefNum alone;
        // anything else that reads a payment row's fields (raw rows included) keeps the full row.
        List<String> slotFields = refNums && !wanted.contains("paymentMethodTypeIds") && !rawPayments ? ["manualRefNum"] :
                (PAYMENT_SLOT_FIELDS + (refNums ? ["manualRefNum"] : []))
        double slotCost = slotCost(slotFields)
        double perOrder = perOrderCost(slots, extraScalars, nested, slotCost)
        int budget = QUERY_COST_BUDGET
        int pageSize = Math.max(1, Math.min(MAX_PAGE_SIZE, (int) Math.floor((budget - PAGE_OVERHEAD) / perOrder)))
        int reservation = Math.min(budget + 50, estimatedPageCost(pageSize, slots, extraScalars, nested, slotCost) + 50)

        String selection = (scalars as List).join(" ") +
                "\n      paymentPreferences(first: ${slots}) { ${slotFields.join(' ')} }" +
                nested.collect { "\n      " + NESTED_FIELDS[it].selection }.join("")
        String document = """query OmsOrderGrain(\$q: String, \$first: Int, \$after: String) {
  orders(query: \$q, sortKey: ORDER_DATE, reverse: false, first: \$first, after: \$after) {
    edges { node {
      ${selection}
    } }
    pageInfo { hasNextPage endCursor }
  }
}"""
        return [document: document, pageSize: pageSize, reservation: reservation, paymentSlots: slots, paymentRefNums: refNums,
                itemQuantity: wanted.contains(ITEM_QUANTITY_FIELD),
                orderItems: wanted.contains(ORDER_ITEMS_FIELD) || wanted.contains(COMPLETED_LINE_IDS_FIELD),
                // DAR-BE-181: isCompleted folds in the order's EXC- orders where a read keeps it (none named: every field).
                exchangeCompletion: requiredFields == null || wanted.contains("isCompleted")]
    }

    /**
     * What one requested payment slot costs: 1 + its fields. Measured: 3 fields -> 4 (DAR-BE-064); 7 fields, 25 orders x 6
     * slots COST_EXCEEDED and 15 x 4 not (gorjana 2026-10-28).
     */
    static double slotCost(List<String> fields) {
        return 1.0d + (fields ?: []).size()
    }

    /**
     * DAR-BE-151: a projection keeping the raw OPP rows also keeps paymentPreferenceSlotsFull, or a read the slots cut
     * short would look complete to whoever reads the rows. Null stays null (no projection).
     */
    static Set<String> keepWithCompanions(Set<String> keepFieldSet) {
        // DAR-BE-318 (ruling P3b1-9): the companions live in the projection the kept-copy projection service also trims with
        if (keepFieldSet == null) return null
        // DAR-BE-453: and an order's basic facts, as OmsKeptFieldsProjection.keptBy keeps them.
        return OmsKeptFieldsProjection.withCompanions(new LinkedHashSet<String>(keepFieldSet) + OmsKeptFieldsProjection.OMS_ORDERS.alwaysKept,
                OmsKeptFieldsProjection.OMS_ORDERS.companions)
    }

    /** Requested (= actual) cost of one orders page under the measured model. */
    static int estimatedPageCost(int pageSize, int slots, int extraScalars, List<String> nested, double slotCost = PER_SLOT_COST) {
        return (int) Math.ceil(PAGE_OVERHEAD + pageSize * perOrderCost(slots, extraScalars, nested, slotCost))
    }

    private static double perOrderCost(int slots, int extraScalars, List<String> nested, double slotCost = PER_SLOT_COST) {
        return HEADER_COST + extraScalars * EXTRA_SCALAR_COST + slots * slotCost +
                ((nested ?: []).collect { (NESTED_FIELDS[it].cost as double) }.sum() ?: 0d)
    }

    /** The search string. It MAY contain `<`: it travels as a variable, never inside the document. */
    static String windowFilter(String fromIso, String thruIso) {
        return "orderDate:>=${fromIso} orderDate:<${thruIso} orderTypeId:SALES_ORDER".toString()
    }

    /** DAR-BE-119: keys per search when records are read by key (an older open finding's order or return). */
    static final int LOOKUP_KEYS_CHUNK = 100

    /**
     * DAR-BE-119. The search for records named by key, e.g. `returnId:M1,M2`; orders keep their type. A key travels inside
     * the search string, so it may hold only id characters: a space or a colon would add a condition of its own.
     */
    static String keysFilter(String field, List<String> keys) {
        requireIdKeys(keys)
        String filter = "${field}:${keys.join(',')}".toString()
        // Orders by id or by Shopify id are sales orders only, as the window read's are (DAR-BE-156: externalId).
        return field in ["orderId", "externalId"] ? "${filter} orderTypeId:SALES_ORDER".toString() : filter
    }

    /** Keys that travel inside a search string: id characters only (DAR-BE-119; DAR-BE-352 for the ones asked through inVariables). */
    static void requireIdKeys(List<String> keys) {
        keys.each { if (!(it ==~ /[A-Za-z0-9_\-]{1,40}/)) throw new IllegalArgumentException("An OMS key holds letters, digits, _ and - only, got: ${it}") }
    }

    static Map pageVariables(String filter, int pageSize, String after) {
        Map vars = [q: filter, first: pageSize]
        if (after) vars.put("after", after)
        return vars
    }

    static String exchangeAssocsDocument() {
        return '''query OmsExchangeAssocs($q: String, $first: Int, $after: String) {
  orderItemAssocs(query: $q, first: $first, after: $after) {
    edges { node { orderId orderItemSeqId toOrderId toOrderItemSeqId orderItemAssocTypeId } }
    pageInfo { hasNextPage endCursor }
  }
}'''
    }

    static Map exchangeAssocsVariables(List<String> orderIds, String after) {
        return pageVariables("orderId:${orderIds.join(',')} orderItemAssocTypeId:EXCHANGE".toString(), ASSOC_PAGE_SIZE, after)
    }

    /** DAR-BE-300: the EXCHANGE assocs pointing AT these orders (toOrderId), naming each original's EXC- orders. */
    static Map exchangeAssocsToVariables(List<String> orderIds, String after) {
        return pageVariables("toOrderId:${orderIds.join(',')} orderItemAssocTypeId:EXCHANGE".toString(), ASSOC_PAGE_SIZE, after)
    }

    // --- DAR-BE-040: returns by-id lookup ------------------------------------------------------

    /**
     * Identification types that name the Shopify return. SHOPIFY_RETURN_ID is the enum going forward;
     * returns created before the switch keep SHOPIFY_RTN_ID. Both were live on gorjana 2026-10-03.
     */
    static final Set<String> SHOPIFY_RETURN_IDENTIFICATION_TYPES = ["SHOPIFY_RETURN_ID", "SHOPIFY_RTN_ID"] as Set
    static final int RETURN_LOOKUP_CHUNK_SIZE = 50
    /** Two slots per id: a return can carry the same id under both types. */
    static final int RETURN_LOOKUP_PAGE_SIZE = 100
    static final int RETURN_LOOKUP_RESERVATION = 450  // ~100 per page + 3 scalars x 100 slots, flat

    static String returnIdsDocument() {
        return '''query OmsReturnIds($q: String, $first: Int, $after: String) {
  returns(query: $q, first: $first, after: $after) {
    edges { node { returnId externalId } }
    pageInfo { hasNextPage endCursor }
  }
}'''
    }

    static String returnIdentificationsDocument() {
        return '''query OmsReturnIdentifications($q: String, $first: Int) {
  returnIdentifications(query: $q, first: $first) {
    edges { node { returnId returnIdentificationTypeId idValue } }
    pageInfo { hasNextPage }
  }
}'''
    }

    /** `idValue:` takes a comma-separated `in` — 20 ids, 20 hits, one call (live 2026-10-03). */
    static Map returnIdentificationsVariables(List<String> idValues) {
        return [q: "idValue:${idValues.join(',')}".toString(), first: RETURN_LOOKUP_PAGE_SIZE]
    }

    // --- DAR-BE-040 fix 3: the returns EXTRACT over GraphQL ---------------------------------------
    // Costs measured on gorjana prod 2026-10-03: returns with identifications(4) ~27 per row
    // (first: 50 -> 1450, COST_EXCEEDED); returnItems at 14 fields x 100 -> 1500 (COST_EXCEEDED).
    // Flat passes keyed by id, never nested lists, so cost stays linear and a full page pages again.

    // Cost is charged on the REQUESTED page size, so each lookup covers a whole returns page in ONE call
    // where it fits under the 1000 cap (a return averages ~1 item, an order ~3), paging only on overflow.
    // DAR-BE-116 (2026-10-23): sized to the 1000 one-query cap from costs logged live on gorjana (returns
    // 30 -> 690, 60 -> 1260; returnItems 50 -> 560, 100 -> 1110; the by-id lookups 100 -> 210-310). The
    // bigger bucket is spent by parallel slices, not by bigger pages.
    // DAR-BE-129: 45 asked 1020 on gorjana 2026-10-26 (over the 1000 cap: each such page was refused, halved and asked again).
    static final int RETURNS_PAGE_SIZE = 43
    static final int RETURNS_RESERVATION = 1000      // ~60 + 43 x 21.3
    static final int RETURN_ITEMS_ID_CHUNK = 85
    static final int RETURN_ITEMS_PAGE_SIZE = 85
    static final int RETURN_ITEMS_RESERVATION = 1000 // ~10 + 85 x 11
    static final int ORDERS_ID_CHUNK = 60
    static final int ORDERS_RESERVATION = 950        // 100 + 60 x ~14 (productStoreId, DAR-BE-068; identifications(3), DAR-BE-116); live 930 with salesChannelEnumId (DAR-BE-446, gorjana 2026-12-02)
    static final int ORDER_ITEMS_ID_CHUNK = 100
    static final int ORDER_ITEMS_PAGE_SIZE = 100
    static final int ORDER_ITEMS_RESERVATION = 450   // 100 + 100 x 3
    /**
     * DAR-BE-455. The order statuses an open-order snapshot reads (OmsOpenOrderSnapshots): every status an order can still
     * leave. A `statusId:A,B` list is OR on every HotWax build (NEC, 2026-12-05); `-statusId` is refused, so the open
     * statuses are named, not the final ones excluded.
     */
    static final List<String> OPEN_STATUS_IDS = ["ORDER_CREATED", "ORDER_PROCESSING", "ORDER_APPROVED", "ORDER_SENT",
                                                 "ORDER_HOLD"].asImmutable()
    static final int OPEN_ORDERS_PAGE_SIZE = MAX_PAGE_SIZE
    static final int OPEN_ORDERS_RESERVATION = 400   // 100 + 100 x 3 scalars, priced on the requested first

    /** DAR-BE-455. The open orders' ids, with the status and date asked only to check HotWax honoured the filter. */
    static String openOrdersDocument() {
        return '''query OmsOpenOrders($q: String, $first: Int, $after: String) {
  orders(query: $q, first: $first, after: $after) {
    edges { node { orderId statusId orderDate } }
    pageInfo { hasNextPage endCursor }
  }
}'''
    }

    /** DAR-BE-455. The window's open sales orders: placed in [from, thru), in one of OPEN_STATUS_IDS. */
    static String openOrdersFilter(String fromIso, String thruIso) {
        return "orderTypeId:SALES_ORDER statusId:${OPEN_STATUS_IDS.join(',')} orderDate:>=${fromIso} orderDate:<${thruIso}".toString()
    }

    /** DAR-BE-455. Added to a read by orderId, so a read of what changed holds only orders placed in the window. */
    static String placedInFilter(String fromIso, String thruIso) {
        return "orderDate:>=${fromIso} orderDate:<${thruIso}".toString()
    }

    static final int ORDER_STATUSES_ID_CHUNK = 50
    static final int ORDER_STATUSES_RESERVATION = 150 // 100 + 50 x 1, three scalar fields (live RAILS 2026-10-22)
    static final int PRODUCTS_ID_CHUNK = 100
    static final int PRODUCTS_RESERVATION = 350      // 100 + 100 x 2
    /** DAR-BE-454: the product names read also asks productTypeId (an eGC or warranty is DIGITAL_GOOD): 100 + 100 x 3. */
    static final int PRODUCT_NAMES_RESERVATION = 450
    /**
     * DAR-BE-446. The customers orderless returns are from, by party id. HotWax answers a party once per role (up to 7), so
     * the CUSTOMER role alone: one row a party (16 of 16 probed on gorjana 2026-12-02, its placeholder accounts included).
     * The parties root refuses first above 100.
     */
    static final String CUSTOMER_PARTY_KEY = "roleTypeId:CUSTOMER partyId"
    static final int PARTIES_ID_CHUNK = 100
    static final int PARTIES_RESERVATION = 310       // live 310 for 100 (gorjana 2026-12-02)

    static String customerPartiesDocument() {
        return '''query OmsCustomerParties($q: String, $first: Int, $after: String) {
  parties(query: $q, first: $first, after: $after) {
    edges { node { partyId firstName lastName } }
    pageInfo { hasNextPage endCursor }
  }
}'''
    }

    /** Half-open on entryDate, like REST. It MAY contain `<`: it travels as a variable, never inside the document. */
    static String returnsWindowFilter(String fromIso, String thruIso) {
        return "entryDate:>=${fromIso} entryDate:<${thruIso}".toString()
    }

    static String returnsDocument() {
        return '''query OmsReturns($q: String, $first: Int, $after: String) {
  returns(query: $q, sortKey: RETURN_ID, first: $first, after: $after) {
    edges { node { returnId statusId entryDate returnDate externalId currencyUomId returnChannelEnumId fromPartyId destinationFacilityId
      identifications(first: 4) { returnIdentificationTypeId idValue thruDate } } }
    pageInfo { hasNextPage endCursor }
  }
}'''
    }

    /** Aditi 2026-10-24 (R8 F-100860): an exchange return's replacement order, from its responses; exchange returns only. */
    static String returnResponsesDocument() {
        return '''query OmsReturnResponses($q: String, $first: Int, $after: String) {
  returns(query: $q, first: $first, after: $after) {
    edges { node { returnId responses(first: 3) { replacementOrderId } } }
    pageInfo { hasNextPage endCursor }
  }
}'''
    }

    static final int RETURN_RESPONSES_CHUNK = 50
    static final int RETURN_RESPONSES_RESERVATION = 400

    /**
     * DAR-BE-192 (Aditi 2026-11-04: "HotWax credit is the truth"): the payments a return's responses refund, so the read
     * can say what credit HotWax gave the return. Asked only when a run sets withReturnCredit.
     */
    static String returnCreditsDocument() {
        return '''query OmsReturnCredits($q: String, $first: Int, $after: String) {
  returns(query: $q, first: $first, after: $after) {
    edges { node { returnId responses(first: 6) { orderPaymentPreferenceId paymentPreference { paymentMethodTypeId statusId maxAmount } } } }
    pageInfo { hasNextPage endCursor }
  }
}'''
    }

    // Nested paymentPreference under six responses: kept to 20 returns a page; COST_EXCEEDED halves the page anyway.
    static final int RETURN_CREDITS_CHUNK = 20
    static final int RETURN_CREDITS_RESERVATION = 600

    /**
     * DAR-BE-445 (Aditi 2026-12-02: "the return total is correct in OMS"): a return's adjustments (promotion, tax, shipping,
     * the Shopify refund discrepancy), so the read can give the return's total. Their own root and cursor, as items have:
     * nested under a return a fixed first would cut a large return's tax lines.
     */
    static String returnAdjustmentsDocument() {
        return '''query OmsReturnAdjustments($q: String, $first: Int, $after: String) {
  returnAdjustments(query: $q, first: $first, after: $after) {
    edges { node { returnId returnItemSeqId returnAdjustmentTypeId amount } }
    pageInfo { hasNextPage endCursor }
  }
}'''
    }

    // ~4.5 adjustments a return on gorjana (616 probed, at most 20): 100 returns a query, so ~5 pages of MAX_PAGE_SIZE rows
    // (moqui-gql refuses more: 250 failed R9's UAT play, FIRST_TOO_LARGE).
    static final int RETURN_ADJUSTMENTS_ID_CHUNK = 100
    static final int RETURN_ADJUSTMENTS_PAGE_SIZE = MAX_PAGE_SIZE
    static final int RETURN_ADJUSTMENTS_RESERVATION = 410 // ~10 + 100 x 4 (the item a line is on: cancelled items are left out)

    static String returnItemsDocument() {
        return '''query OmsReturnItems($q: String, $first: Int, $after: String) {
  returnItems(query: $q, first: $first, after: $after) {
    edges { node { returnId returnItemSeqId orderId orderItemSeqId productId returnQuantity receivedQuantity
      returnPrice returnReasonId statusId returnTypeId } }
    pageInfo { hasNextPage endCursor }
  }
}'''
    }

    static String orderExternalIdsDocument() {
        return '''query OmsOrderExternalIds($q: String, $first: Int, $after: String) {
  orders(query: $q, first: $first, after: $after) {
    edges { node { orderId orderName externalId productStoreId grandTotal orderDate salesChannelEnumId billToCustomer { firstName lastName } identifications(first: 3) { orderIdentificationTypeId idValue } } }
    pageInfo { hasNextPage endCursor }
  }
}'''
    }

    /** DAR-BE-129. The exchange pair verify's orders by Shopify externalId: every type, every date. */
    static final int PAIR_ORDERS_RESERVATION = 550   // 100 + 60 x 7 scalars

    static String pairOrdersDocument() {
        return '''query OmsPairOrders($q: String, $first: Int, $after: String) {
  orders(query: $q, first: $first, after: $after) {
    edges { node { orderId externalId orderName orderTypeId statusId grandTotal orderDate } }
    pageInfo { hasNextPage endCursor }
  }
}'''
    }

    /** DAR-BE-111. An order's status by OMS order id: NetSuite's never-shipped, never-billed orders asked of HotWax. */
    static String orderStatusesDocument() {
        return '''query OmsOrderStatuses($q: String, $first: Int, $after: String) {
  orders(query: $q, first: $first, after: $after) {
    edges { node { orderId statusId orderDate } }
    pageInfo { hasNextPage endCursor }
  }
}'''
    }

    /**
     * DAR-BE-129: the orders read one audit run shares between its order checks and its order-line checks: the OMS_GQL
     * connector's keepFieldsBase, which already carries everything a unit reads from its order (header, bill-to customer,
     * ship groups with facility and method). An order read whose own plan is this one joins the shared read.
     */
    static final Set<String> SHARED_ORDER_FIELDS = ["orderId", "orderName", "externalId", "grandTotal", "orderDate", "statusId",
            "currencyUomId", "billToCustomer", "shipGroups"] as Set

    /**
     * DAR-BE-181: the shared read always folds the exchange into isCompleted, so every order read it covers (isCompleted
     * is a DERIVED_FIELD) sees one answer, whether it joined the shared read or read on its own.
     */
    static Map sharedOrdersPlan() { return orderGrainPagePlan(SHARED_ORDER_FIELDS) + [exchangeCompletion: true] }

    /**
     * True when the shared orders read carries every field an order read needs (null: no projection and no filter).
     * Such a read joins the shared one: a page of 26 full orders costs more than its own 53 lean ones, but in an audit
     * run the order-line check reads the shared one anyway (2026-10-26: gorjana's paid-has-OPP read the month again,
     * 1,948 calls, because it asked only for the always-read fields).
     */
    static boolean sharedOrdersCover(Set<String> requiredFields) {
        // DAR-BE-153: paymentRefNums needs manualRefNum from six slots, which the shared read does not ask for.
        // DAR-BE-251: nor itemQuantity, read from the items only by a read that asks for it.
        // DAR-BE-368: nor orderItems, read the same way; DAR-BE-457: nor completedLineIds, derived from them.
        // S99-025: a list's full flag is covered exactly when its list is.
        Map<String, String> listOfFlag = NESTED_FULL_FLAGS.collectEntries { k, v -> [(v): k] }
        return (requiredFields ?: []).collect { listOfFlag[it] ?: it }.every { it != "paymentRefNums" && it != ITEM_QUANTITY_FIELD &&
                it != ORDER_ITEMS_FIELD && it != COMPLETED_LINE_IDS_FIELD && (ALWAYS_FIELDS.contains(it) || SHARED_ORDER_FIELDS.contains(it) || DERIVED_FIELDS.contains(it)) }
    }

    // DAR-BE-116: the items an ORDER_LINE_UNIT extract flattens, asked by orderId in batches (nesting
    // shipGroups.orderItems costs ~6400 a page, live 2026-09-30). Seven scalars x 100 + 100.
    static final int UNIT_ITEMS_RESERVATION = 850

    static String unitOrderItemsDocument() {
        return '''query OmsUnitOrderItems($q: String, $first: Int, $after: String) {
  orderItems(query: $q, first: $first, after: $after) {
    edges { node { orderId orderItemSeqId externalId productId quantity statusId shipGroupSeqId } }
    pageInfo { hasNextPage endCursor }
  }
}'''
    }

    /**
     * DAR-BE-190. Each item's status by OMS order id: the NetSuite sales order lines NetSuite shipped, asked of HotWax
     * line by line (an order stays approved while another line waits, so the order's status cannot say a shipped
     * line was imported). Three scalars, sized like ORDER_ITEMS.
     */
    static String orderItemStatusesDocument() {
        return '''query OmsOrderItemStatuses($q: String, $first: Int, $after: String) {
  orderItems(query: $q, first: $first, after: $after) {
    edges { node { orderId orderItemSeqId statusId shipGroupSeqId } }
    pageInfo { hasNextPage endCursor }
  }
}'''
    }

    // DAR-BE-245: each asked order's ship groups and where each ships from, by facility externalId (the NetSuite location
    // id on RAILS). Asked only of the few orders whose completed ship groups outnumber NetSuite's fulfillments.
    // DAR-BE-294: and how each ships (shipmentMethodTypeId), for an open line's own group.
    static final int SHIP_GROUP_FACILITIES_ID_CHUNK = 20
    static final int SHIP_GROUP_FACILITIES_RESERVATION = 600
    /** The ship groups read per order; an order that fills it may have more (DAR-OPS-029 S40b: the lookup then fails). */
    static final int SHIP_GROUPS_PER_ORDER = 10

    static String shipGroupFacilitiesDocument() {
        return """query OmsShipGroupFacilities(\$q: String, \$first: Int, \$after: String) {
  orders(query: \$q, first: \$first, after: \$after) {
    edges { node { orderId shipGroups(first: ${SHIP_GROUPS_PER_ORDER}) { edges { node { shipGroupSeqId facilityId shipmentMethodTypeId facility { externalId } } } } } }
    pageInfo { hasNextPage endCursor }
  }
}""".toString()
    }

    // DAR-BE-329: each asked order's shipments, by primaryOrderId, for the count of NetSuite fulfillments against HotWax
    // shipments per location (Malbon/RAILS R10). About one shipment an order (Malbon 2026-11-20: 33 orders, 43 rows).
    // Five scalars x 100 + 100.
    static final int SHIPMENTS_ID_CHUNK = 50
    static final int SHIPMENTS_PAGE_SIZE = 100
    static final int SHIPMENTS_RESERVATION = 600

    static String orderShipmentsDocument() {
        return '''query OmsOrderShipments($q: String, $first: Int, $after: String) {
  shipments(query: $q, first: $first, after: $after) {
    edges { node { shipmentId primaryOrderId originFacilityId statusId shipmentTypeId } }
    pageInfo { hasNextPage endCursor }
  }
}'''
    }

    // DAR-BE-329: the externalId (the NetSuite location id) of the facilities those shipments leave from; a handful a run.
    static String facilityExternalIdsDocument() {
        return '''query OmsFacilityExternalIds($q: String, $first: Int, $after: String) {
  facilities(query: $q, first: $first, after: $after) {
    edges { node { facilityId externalId } }
    pageInfo { hasNextPage endCursor }
  }
}'''
    }

    // DAR-BE-251: each item row's quantity, summed per order into itemQuantity.
    static String orderItemQuantitiesDocument() {
        return '''query OmsOrderItemQuantities($q: String, $first: Int, $after: String) {
  orderItems(query: $q, first: $first, after: $after) {
    edges { node { orderId orderItemSeqId quantity } }
    pageInfo { hasNextPage endCursor }
  }
}'''
    }

    static String orderItemExternalIdsDocument() {
        return '''query OmsOrderItemExternalIds($q: String, $first: Int, $after: String) {
  orderItems(query: $q, first: $first, after: $after) {
    edges { node { orderId orderItemSeqId externalId } }
    pageInfo { hasNextPage endCursor }
  }
}'''
    }

    // DAR-UI-081: the names of the facilities a page's ship groups name, by id (gorjana 2026-10-26: 100 asked, 210 requested).
    static final int FACILITIES_ID_CHUNK = 100
    static final int FACILITIES_RESERVATION = 350

    static String facilityNamesDocument() {
        return '''query OmsFacilityNames($q: String, $first: Int, $after: String) {
  facilities(query: $q, first: $first, after: $after) {
    edges { node { facilityId facilityName } }
    pageInfo { hasNextPage endCursor }
  }
}'''
    }

    /** A product's SKU (internalName) and, DAR-BE-454, its type, read together so an order line's type costs no extra call. */
    static String productNamesDocument() {
        return '''query OmsProductNames($q: String, $first: Int, $after: String) {
  products(query: $q, first: $first, after: $after) {
    edges { node { productId internalName productTypeId } }
    pageInfo { hasNextPage endCursor }
  }
}'''
    }

    /**
     * DAR-BE-116 R8: a product's NETSUITE_PRODUCT_ID. The type filter rides in front of the id key, so inVariables builds
     * `goodIdentificationTypeId:NETSUITE_PRODUCT_ID productId:a,b`; the server applies both (probed 2026-10-23, cost 170).
     */
    static final String NETSUITE_PRODUCT_ID_KEY = "goodIdentificationTypeId:NETSUITE_PRODUCT_ID productId"

    static String productNetsuiteIdsDocument() {
        return '''query OmsProductNetsuiteIds($q: String, $first: Int, $after: String) {
  goodIdentifications(query: $q, first: $first, after: $after) {
    edges { node { productId idValue thruDate } }
    pageInfo { hasNextPage endCursor }
  }
}'''
    }

    /** DAR-BE-157: a whole-catalogue sweep's page. gorjana's moqui-gql refuses `first` above 100 on these roots (maxFirst). */
    static final int PRODUCT_PAGE_SIZE = 100

    /** DAR-BE-157: every product, with what decides whether it is sellable. */
    static String productsSweepDocument() {
        return '''query OmsProductsSweep($q: String, $first: Int, $after: String) {
  products(query: $q, first: $first, after: $after) {
    edges { node { productId internalName productTypeId isVirtual isVariant createdDate salesDiscontinuationDate } }
    pageInfo { hasNextPage endCursor }
  }
}'''
    }

    /** DAR-BE-157: every NETSUITE_PRODUCT_ID identification (the NetSuite item internal id), swept rather than looked up. */
    static final String NETSUITE_PRODUCT_ID_FILTER = "goodIdentificationTypeId:NETSUITE_PRODUCT_ID"

    static String netsuiteIdsSweepDocument() {
        return '''query OmsNetsuiteIdsSweep($q: String, $first: Int, $after: String) {
  goodIdentifications(query: $q, first: $first, after: $after) {
    edges { node { productId idValue thruDate } }
    pageInfo { hasNextPage endCursor }
  }
}'''
    }

    /** `key:a,b,c` — the comma `in` every flat lookup above relies on. */
    /**
     * DAR-BE-181: the status of each EXC- order the reverse exchange pass named that the read itself did not hold, by id,
     * so its original's isCompleted can say whether the exchange line has shipped. Two scalars an order (9.5 + 1.5).
     */
    static String exchangeOrderStatusesDocument() {
        return '''query OmsExchangeOrderStatuses($q: String, $first: Int, $after: String) {
  orders(query: $q, first: $first, after: $after) {
    edges { node { orderId statusId } }
    pageInfo { hasNextPage endCursor }
  }
}'''
    }

    /** DAR-BE-181: EXC- orders per status search, and its reservation: 100 + 50 x 11. */
    static final int EXCHANGE_STATUS_CHUNK = 50
    static final int EXCHANGE_STATUS_RESERVATION = 650
    /** DAR-BE-181: an EXC- order in either status has nothing left to ship on its original's Shopify order. */
    static final Set<String> EXCHANGE_CLOSED_STATUSES = ["ORDER_COMPLETED", "ORDER_CANCELLED"] as Set<String>

    static Map inVariables(String key, List<String> ids, int first, String after) {
        return pageVariables("${key}:${ids.join(',')}".toString(), first, after)
    }
}
