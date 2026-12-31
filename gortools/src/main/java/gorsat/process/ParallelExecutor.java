/*
 *  BEGIN_COPYRIGHT
 *
 *  Copyright (C) 2011-2013 deCODE genetics Inc.
 *  Copyright (C) 2013-2019 WuXi NextCode Inc.
 *  All Rights Reserved.
 *
 *  GORpipe is free software: you can redistribute it and/or modify
 *  it under the terms of the AFFERO GNU General Public License as published by
 *  the Free Software Foundation.
 *
 *  GORpipe is distributed "AS-IS" AND WITHOUT ANY WARRANTY OF ANY KIND,
 *  INCLUDING ANY IMPLIED WARRANTY OF MERCHANTABILITY,
 *  NON-INFRINGEMENT, OR FITNESS FOR A PARTICULAR PURPOSE. See
 *  the AFFERO GNU General Public License for the complete license terms.
 *
 *  You should have received a copy of the AFFERO GNU General Public License
 *  along with GORpipe.  If not, see <http://www.gnu.org/licenses/agpl-3.0.html>
 *
 *  END_COPYRIGHT
 */

package gorsat.process;

import scala.Function0;
import scala.Unit;

import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * This class encapsulates a general execution in parallel of the pgor command when a
 * standard parallel query handler is not used.
 */
public class ParallelExecutor {

    private Throwable firstException;
    private final Thread[] threads;
    private final Function0<Unit>[] commands;
    private final AtomicBoolean cancelled;

    public ParallelExecutor(int workers, Function0<Unit>[] commands) {
        this(workers, commands, new AtomicBoolean(false));
    }

    /**
     * @param cancelled set when any command fails, before the other workers are interrupted. Commands can check
     *                  it to avoid committing partial results, since the interrupt flag alone is easily lost.
     */
    public ParallelExecutor(int workers, Function0<Unit>[] commands, AtomicBoolean cancelled) {
        this.commands = commands;
        this.threads = new Thread[workers];
        this.firstException = null;
        this.cancelled = cancelled;
    }

    /**
     * Runs all the commands and returns when every worker has stopped, also when a command fails. A failure cancels
     * the run and interrupts the other workers, so the first exception is thrown once they have finished.
     */
    @SuppressWarnings("squid:S00112") // We need to handle Throwable here, sorry
    public void parallelExecute() throws Throwable {
        ConcurrentLinkedQueue<Function0<Unit>> clq = new ConcurrentLinkedQueue<>(Arrays.asList(commands));
        for( int i = 0; i < threads.length; i++ ) {
            Thread t = new Thread(() -> {
                Function0<Unit> func = clq.poll();
                while( func != null && !cancelled.get() ) {
                    func.apply();
                    func = clq.poll();
                }
            }, "ParallelExecutorThread-" + i);
            t.setUncaughtExceptionHandler(this::parallelExcecuteUncaughtExceptionHandler);
            threads[i] = t;
        }
        // Start only after all threads are created, the exception handler goes through all of them.
        for( Thread t : threads ) {
            t.start();
        }
        for( Thread t : threads ) {
            t.join();
        }
        if (firstException != null) {
            throw firstException;
        }
    }

    private synchronized void parallelExcecuteUncaughtExceptionHandler(Thread thread, Throwable throwable) {
        if (firstException == null) {
            firstException = throwable;
            cancelled.set(true);
            for (Thread t : threads) {
                if (t != thread) {
                    t.interrupt();
                }
            }
        }
    }

}
