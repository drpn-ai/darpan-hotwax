package darpan.hotwax.oms

import java.util.concurrent.LinkedBlockingQueue

/**
 * DRP-181: a parallel read's pages reach its consumer on the thread that started the read. That thread carries the
 * run's user and tenant; a pool thread carries neither, so the consumer's progress heartbeat and cancel check
 * (RunObservability) failed authz there: prod called healthy runs stuck, and a cancel never landed.
 *
 * Workers hand pages over through a bounded queue (a full queue holds them back, so a slow consumer never piles a month
 * up in memory); OmsGqlOrderPageSource.runEach drains it on the calling thread while it waits for them.
 */
class OmsCallerHandoff {

    private final Thread caller = Thread.currentThread()
    private final Closure consumer
    private final LinkedBlockingQueue<Object> pages

    OmsCallerHandoff(Closure consumer, int capacity) {
        this.consumer = consumer
        this.pages = new LinkedBlockingQueue<>(capacity)
    }

    /** The consumer as a read calls it: at once on the calling thread, queued from any other. */
    void accept(Object page) {
        if (Thread.currentThread().is(caller)) consumer.call(page) else pages.put(page)
    }

    /** Hands every queued page to the consumer, on the calling thread. A consumer's exception (a cancel) is the caller's. */
    void drain() {
        if (!Thread.currentThread().is(caller)) throw new IllegalStateException("drain runs on the thread that started the read")
        Object page
        while ((page = pages.poll()) != null) consumer.call(page)
    }
}
