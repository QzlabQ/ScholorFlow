package org.scholarflow.worker.jobs;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.scholarflow.collection.api.CollectionFailure;
import org.scholarflow.collection.api.CollectionRunner;
import org.scholarflow.collection.api.TaskLeases;
import org.scholarflow.collection.api.TaskLeases.Lease;

@Timeout(15)
class CollectionJobTest {
    private final TaskLeases leases = mock(TaskLeases.class);
    private final Lease lease =
            new Lease(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null);
    private final ScheduledExecutorService timer = mock(ScheduledExecutorService.class);
    private final ScheduledFuture<?> renewal = mock(ScheduledFuture.class);
    private final ArgumentCaptor<Runnable> tick = ArgumentCaptor.forClass(Runnable.class);

    private CollectionJob job(CollectionRunner runner) {
        when(leases.claim()).thenReturn(Optional.of(lease));
        when(leases.active(lease)).thenReturn(true);
        doReturn(renewal)
                .when(timer)
                .scheduleWithFixedDelay(tick.capture(), eq(30L), eq(30L), eq(SECONDS));
        return new CollectionJob(leases, Optional.of(runner), timer);
    }

    @Test
    void noRunnerLeavesTasksQueued() {
        try (var job = new CollectionJob(leases, Optional.empty())) {
            job.poll();
            verifyNoInteractions(leases);
        }
    }

    @Test
    void renewsUntilRunnerCompletes() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(leases.renew(lease)).thenReturn(true);
        try (var job =
                job(
                        (current, active) -> {
                            assertThat(current).isEqualTo(lease);
                            assertThat(active.getAsBoolean()).isTrue();
                            started.countDown();
                            release.await();
                        })) {
            job.poll();
            assertThat(started.await(5, SECONDS)).isTrue();
            tick.getValue().run();
            verify(leases).renew(lease);
            verify(leases, never()).complete(lease);
            release.countDown();
            verify(leases, timeout(5000)).complete(lease);
            verify(renewal).cancel(false);
            verify(leases, never()).fail(lease);
        }
    }

    @Test
    void reportsExecutionFailure() {
        try (var job =
                job(
                        (current, active) -> {
                            throw new IllegalStateException();
                        })) {
            job.poll();
            verify(leases, timeout(5000)).fail(lease);
            verify(leases, never()).complete(lease);
        }
    }

    @Test
    void passesClassifiedFailureToLeaseManager() {
        var failure = new TaskLeases.Failure(TaskLeases.FailureKind.RATE_LIMITED, "90");
        try (var job =
                job(
                        (current, active) -> {
                            throw new CollectionFailure(failure);
                        })) {
            job.poll();
            verify(leases, timeout(5000)).fail(lease, failure);
            verify(leases, never()).fail(lease);
        }
    }

    // T-25：即使执行器捕获了中断并正常返回，也不能再续期或提交。
    @ParameterizedTest
    @ValueSource(strings = {"rejected", "exception", "shutdown"})
    void lossOfOwnershipInterruptsRunner(String cause) throws Exception {
        var started = new CountDownLatch(1);
        var thread = new AtomicReference<Thread>();
        var inactive = new AtomicBoolean();
        if (cause.equals("exception"))
            when(leases.renew(lease)).thenThrow(new IllegalStateException());
        try (var job =
                job(
                        (current, active) -> {
                            thread.set(Thread.currentThread());
                            started.countDown();
                            try {
                                new CountDownLatch(1).await();
                            } catch (InterruptedException expected) {
                                inactive.set(!active.getAsBoolean());
                            }
                        })) {
            job.poll();
            assertThat(started.await(5, SECONDS)).isTrue();
            if (cause.equals("shutdown")) job.close();
            else tick.getValue().run();
            thread.get().join();
            assertThat(inactive).isTrue();
            tick.getValue().run();
            verify(leases, times(cause.equals("shutdown") ? 0 : 1)).renew(lease);
            verify(leases, never()).complete(lease);
            verify(leases, never()).fail(lease);
        }
    }
}
