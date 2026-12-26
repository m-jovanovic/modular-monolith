package io.modularmonolith.common;

import java.util.concurrent.Semaphore;

/**
 * Lets two searches that read a whole table run at the same time. The scan is parallel, so two of them already use
 * most of a database server's processors, and more would only slow down everything else.
 */
public final class TableScans {
    private static final Semaphore PLACES = new Semaphore(2, true);

    private TableScans() {
    }

    /** Runs {@code scan}, which takes its connection only after the wait, or waiting searches would empty the pool. */
    public static void run(Runnable scan) {
        PLACES.acquireUninterruptibly();
        try {
            scan.run();
        } finally {
            PLACES.release();
        }
    }
}
