package cn.lean.journal;

import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Owned by one ledger screen. Never run network requests on the local writer. */
final class LocalActionQueue {
    private final ExecutorService local=Executors.newSingleThreadExecutor();
    Executor forRequest(String operation,Executor network){
        // The login bridge only validates arguments and posts the form to the UI.
        // Submission, verification and account changes stay on the account queue.
        if("syncLogin".equals(operation))return Runnable::run;
        if("openMealDeletion".equals(operation)||"deleteRecord".equals(operation)||
            "deleteExercise".equals(operation))return local;
        return network;
    }
    void close(){local.shutdown();}
}
