package org.qaqrevival.amr.hd;

import org.qaqrevival.amr.hd.IHdProgress;

interface IHdWorker {
    /** Computes one page into the store under a number of its own. False when it was stopped; a failure is an IllegalStateException. */
    boolean compute(long page, String job, String store, String key, int mode, IHdProgress progress);
    /** The device the last page was computed on. */
    String device();
    /** Ends that page, also when it is still to begin. Others go on. */
    oneway void stop(long page);
    oneway void pause(boolean paused);
}
