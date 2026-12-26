package org.scholarflow.worker.jobs;

import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.scholarflow.collection.api.CollectionFailure;
import org.scholarflow.collection.api.CollectionRunner;
import org.scholarflow.collection.api.TaskLeases;
import org.scholarflow.collection.api.TaskLeases.Lease;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/** 领取事务在执行器访问外部来源前结束。续期与读取使用独立线程。 */
public final class CollectionJob implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(CollectionJob.class);
    private final TaskLeases leases;
    private final Optional<CollectionRunner> runner;
    private final Semaphore slots = new Semaphore(2);
    private final ScheduledExecutorService heartbeats;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private volatile boolean closed;

    public CollectionJob(TaskLeases leases, Optional<CollectionRunner> runner) {
        this(leases, runner, Executors.newScheduledThreadPool(2));
    }

    CollectionJob(
            TaskLeases leases,
            Optional<CollectionRunner> runner,
            ScheduledExecutorService heartbeats) {
        this.leases = leases;
        this.runner = runner;
        this.heartbeats = heartbeats;
        if (runner.isEmpty()) {
            LOG.warn("No CollectionRunner configured. Collection tasks will remain queued.");
        }
    }

    @Scheduled(fixedDelay = 1000)
    public void poll() {
        if (closed || runner.isEmpty()) return;
        leases.recoverOne();
        if (!slots.tryAcquire()) {
            return;
        }
        boolean dispatched = false;
        try {
            var next = leases.claim();
            if (next.isPresent()) {
                workers.execute(() -> run(next.get()));
                dispatched = true;
            }
        } finally {
            if (!dispatched) {
                slots.release();
            }
        }
    }

    private void run(Lease lease) {
        try {
            new Execution(lease).execute();
        } catch (RuntimeException failure) {
            // 不记录外部响应或任务参数。结果不明时由数据库中的执行期限决定能否接手。
            LOG.error(
                    "Collection task {} lost execution: {}",
                    lease.taskId(),
                    failure.getClass().getSimpleName());
        } finally {
            slots.release();
        }
    }

    private final class Execution {
        private final Lease lease;
        private final Thread worker = Thread.currentThread();
        private volatile boolean ended;

        Execution(Lease lease) {
            this.lease = lease;
        }

        private boolean active() {
            return !closed && !ended && !worker.isInterrupted() && leases.active(lease);
        }

        private synchronized void renew() {
            if (closed || ended) return;
            try {
                if (leases.renew(lease)) return;
            } catch (RuntimeException failure) {
                LOG.warn("Could not renew collection task {}", lease.taskId());
            }
            ended = true;
            worker.interrupt();
        }

        // 等待已经开始的续期返回。失去执行权后，即使读取程序忽略中断也不得提交。
        private synchronized boolean finish() {
            if (closed || ended || worker.isInterrupted()) return false;
            ended = true;
            return true;
        }

        void execute() {
            if (!active()) return;
            var renewal = heartbeats.scheduleWithFixedDelay(this::renew, 30, 30, TimeUnit.SECONDS);
            boolean success;
            TaskLeases.Failure classified = null;
            try {
                runner.orElseThrow().run(lease, this::active);
                success = true;
            } catch (InterruptedException interrupted) {
                worker.interrupt();
                return;
            } catch (CollectionFailure failure) {
                classified = failure.failure();
                success = false;
            } catch (RuntimeException failure) {
                success = false;
            } finally {
                renewal.cancel(false);
            }
            if (!finish()) return;
            if (success) leases.complete(lease);
            else if (classified != null) leases.fail(lease, classified);
            else leases.fail(lease);
        }
    }

    @Override
    public void close() {
        closed = true;
        workers.shutdownNow();
        heartbeats.shutdownNow();
    }
}
