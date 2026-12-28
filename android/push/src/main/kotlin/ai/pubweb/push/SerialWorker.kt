package ai.pubweb.push

import android.os.Process
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** One background thread. A task that throws is dropped by the executor and never reaches the app. */
internal class SerialWorker(name: String) : Worker {
    private val executor = ScheduledThreadPoolExecutor(1) { task ->
        val body = Runnable {
            // A thread born from the main one inherits its priority.
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            task.run()
        }
        Thread(body, name).apply { isDaemon = true }
    }

    override fun execute(task: () -> Unit) {
        executor.execute(task)
    }

    override fun schedule(delayMs: Long, task: () -> Unit): Cancellable {
        val future = executor.schedule(task, delayMs, TimeUnit.MILLISECONDS)
        return Cancellable { future.cancel(false) }
    }
}
