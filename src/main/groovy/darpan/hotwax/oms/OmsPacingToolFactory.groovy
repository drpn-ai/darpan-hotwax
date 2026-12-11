package darpan.hotwax.oms

import darpan.datasource.SharedPacing
import org.moqui.context.ExecutionContextFactory
import org.moqui.context.ToolFactory

/**
 * DAR-BE-308 T3. Lends the HotWax share (OmsGqlSharedPacer) to data-defined reads while this component is loaded
 * (MoquiConf.xml), and takes it back at destroy. Without this component no definition names HOTWAX.
 */
class OmsPacingToolFactory implements ToolFactory<Void> {
    @Override
    void init(ExecutionContextFactory ecf) { SharedPacing.register(OmsGqlSharedPacer.KEY, new OmsGqlSharedPacer()) }

    @Override
    Void getInstance(Object... parameters) { return null }

    @Override
    void destroy() { SharedPacing.unregister(OmsGqlSharedPacer.KEY) }
}
