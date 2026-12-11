package darpan.hotwax.oms

import darpan.datasource.ChangeReaders
import darpan.datasource.SharedPacing
import org.moqui.context.ExecutionContextFactory
import org.moqui.context.ToolFactory

/**
 * DAR-BE-308. What HotWax lends its data-defined reads while this component is loaded (MoquiConf.xml), taken back at
 * destroy: the tenant's peak share (T3, OmsGqlSharedPacer as HOTWAX) and the open-order change reader (T4,
 * OmsOpenOrderChangeReader as HOTWAX_OPEN_ORDERS). Without this component no definition names either.
 */
class OmsDataDefinitionToolFactory implements ToolFactory<Void> {
    @Override
    void init(ExecutionContextFactory ecf) {
        SharedPacing.register(OmsGqlSharedPacer.KEY, new OmsGqlSharedPacer())
        ChangeReaders.register(OmsOpenOrderChangeReader.KEY, new OmsOpenOrderChangeReader())
    }

    @Override
    Void getInstance(Object... parameters) { return null }

    @Override
    void destroy() {
        SharedPacing.unregister(OmsGqlSharedPacer.KEY)
        ChangeReaders.unregister(OmsOpenOrderChangeReader.KEY)
    }
}
