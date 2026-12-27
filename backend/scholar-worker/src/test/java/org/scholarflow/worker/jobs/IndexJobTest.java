package org.scholarflow.worker.jobs;

import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.scholarflow.search.api.IndexSync;
import org.scholarflow.search.api.IndexSync.Result;
import org.springframework.mock.env.MockEnvironment;

class IndexJobTest {
    private final IndexSync sync = mock(IndexSync.class);
    private final MockEnvironment env = new MockEnvironment();

    @Test
    void leavesTasksUntouchedBeforeTheServiceIsConfigured() {
        var job = new IndexJob(sync, env);
        job.poll();
        job.verify();
        verifyNoInteractions(sync);
    }

    @Test
    void limitsEachPollAndStopsOnFailureOrEmptyQueue() {
        var job =
                new IndexJob(sync, env.withProperty("scholarflow.search.url", "http://localhost"));
        when(sync.processNext())
                .thenReturn(
                        Result.OBSOLETE, Result.FAILED, Result.PAUSED, Result.IDLE, Result.DONE);
        job.poll();
        verify(sync, times(2)).processNext();
        job.poll();
        job.poll();
        verify(sync, times(4)).processNext();
        job.poll();
        verify(sync, times(24)).processNext();
        job.verify();
        verify(sync).verify();
        verify(sync, never()).rebuild();
    }
}
