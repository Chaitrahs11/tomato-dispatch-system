package com.tomato.dispatch.service;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

class DispatchSchedulerTests {

	@Test
	void stopsWhenNoJobsRemain() {
		DispatchWorker worker = mock(DispatchWorker.class);
		when(worker.poll()).thenReturn(true, true, false);
		new DispatchScheduler(worker).poll();
		verify(worker, times(3)).poll();
	}

	@Test
	void limitsTheBatchWhenJobsKeepArriving() {
		DispatchWorker worker = mock(DispatchWorker.class);
		when(worker.poll()).thenReturn(true);
		new DispatchScheduler(worker).poll();
		verify(worker, times(25)).poll();
	}
}
