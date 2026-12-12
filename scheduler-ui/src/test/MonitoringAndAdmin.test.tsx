import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from '../App';
import { AuthProvider } from '../context/AuthContext';
import { saveStoredSession } from '../services/authStorage';
import { jobService } from '../services/jobService';
import { monitoringService } from '../services/monitoringService';
import type { AuthSession } from '../types/auth';
import type { JobResponse } from '../types/job';

const ADMIN_SESSION: AuthSession = {
  accessToken: 'admin-jwt',
  expiresAt: new Date(Date.now() + 3_600_000).toISOString(),
  userId: '22222222-2222-2222-2222-222222222222',
  email: 'admin@example.com',
  role: 'ROLE_ADMIN',
};

const SUMMARY = {
  capturedAt: '2026-12-12T10:00:00Z',
  activePolicy: 'HYBRID' as const,
  engineRunning: true,
  cumulative: {
    submittedJobs: 24,
    completedJobs: 18,
    failedJobs: 2,
    cancelledJobs: 1,
    retriedJobs: 4,
    timedOutJobs: 1,
  },
  current: {
    readyQueueSize: 3,
    waitingQueueSize: 2,
    activeWorkers: 2,
    availableWorkers: 2,
    totalWorkers: 4,
    workerUtilization: 0.5,
  },
};

const WORKERS = {
  totalWorkers: 4,
  activeWorkers: 2,
  availableWorkers: 2,
  utilization: 0.5,
  workers: [
    {
      workerId: 'worker-1',
      state: 'BUSY' as const,
      currentJobId: 'aaaa1111-1111-1111-1111-111111111111',
      busySince: '2026-12-12T10:00:00Z',
      completedCount: 10,
      failedCount: 1,
      cancelledCount: 0,
    },
    {
      workerId: 'worker-2',
      state: 'IDLE' as const,
      currentJobId: null,
      busySince: null,
      completedCount: 8,
      failedCount: 1,
      cancelledCount: 1,
    },
  ],
};

const QUEUE = {
  activePolicy: 'HYBRID' as const,
  readyQueueSize: 3,
  waitingQueueSize: 2,
  capturedAt: '2026-12-12T10:00:00Z',
  readyJobs: [],
};

const METRICS = {
  capturedAt: '2026-12-12T10:00:00Z',
  activePolicy: 'HYBRID' as const,
  cumulative: {
    submittedJobs: 24,
    completedJobs: 18,
    failedJobs: 2,
    cancelledJobs: 1,
    retriedJobs: 4,
    timedOutJobs: 1,
    executionAttemptsRecorded: 25,
    averageExecutionDurationMs: 145.5,
    maxExecutionDurationMs: 820,
    queueWaitSamplesRecorded: 20,
    averageQueueWaitDurationMs: 32.2,
    maxQueueWaitDurationMs: 150,
  },
  current: SUMMARY.current,
};

const LEGACY_JOB: JobResponse = {
  id: 'dddd4444-4444-4444-4444-444444444444',
  ownerId: null,
  name: 'legacy-system-job',
  jobType: 'CLEANUP',
  payload: '',
  status: 'COMPLETED',
  priority: 5,
  estimatedDurationMs: 100,
  submittedAt: '2026-12-10T08:00:00Z',
  scheduledAt: '2026-12-10T08:00:00Z',
  deadline: null,
  startedAt: '2026-12-10T08:00:01Z',
  completedAt: '2026-12-10T08:00:02Z',
  retryCount: 0,
  maxRetries: 0,
  timeoutMs: 1000,
  lastError: null,
  dependencyIds: [],
};

function renderApp(initialEntries: string[]) {
  return render(
    <MemoryRouter initialEntries={initialEntries}>
      <AuthProvider>
        <App />
      </AuthProvider>
    </MemoryRouter>
  );
}

describe('Admin monitoring and admin console', () => {
  beforeEach(() => {
    saveStoredSession(ADMIN_SESSION);
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('displays worker utilization, queue sizes, counters, execution/wait durations, and Prometheus scrape', async () => {
    const user = userEvent.setup();
    vi.spyOn(monitoringService, 'getSummary').mockResolvedValue(SUMMARY);
    vi.spyOn(monitoringService, 'getWorkers').mockResolvedValue(WORKERS);
    vi.spyOn(monitoringService, 'getQueue').mockResolvedValue(QUEUE);
    vi.spyOn(monitoringService, 'getMetrics').mockResolvedValue(METRICS);
    vi.spyOn(monitoringService, 'getPrometheusMetrics').mockResolvedValue(
      '# HELP scheduler_jobs_completed_total Completed jobs\nscheduler_jobs_completed_total 18'
    );

    renderApp(['/monitoring']);

    expect(await screen.findByText('Scheduler Monitoring')).toBeInTheDocument();
    expect(screen.getByText('50.0%')).toBeInTheDocument();
    expect(screen.getByText('2 active / 2 available (4 total)')).toBeInTheDocument();
    expect(screen.getByText('146 ms')).toBeInTheDocument();
    expect(screen.getByText('worker-1')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Inspect /actuator/prometheus' }));
    expect(await screen.findByText(/scheduler_jobs_completed_total 18/)).toBeInTheDocument();
  });

  it('switches scheduling policy after confirmation and lists legacy ownerless jobs for admins', async () => {
    const user = userEvent.setup();
    vi.spyOn(monitoringService, 'getSummary').mockResolvedValue(SUMMARY);
    vi.spyOn(monitoringService, 'getHealth').mockResolvedValue({
      status: 'UP',
      components: { db: { status: 'UP' } },
    });
    vi.spyOn(jobService, 'listJobs').mockResolvedValue([LEGACY_JOB]);
    const switchSpy = vi.spyOn(monitoringService, 'switchPolicy').mockResolvedValue({
      ...SUMMARY,
      activePolicy: 'SJF',
    });

    renderApp(['/admin']);

    expect(await screen.findByText('Administrator Console')).toBeInTheDocument();
    expect(screen.getByText('legacy-system-job')).toBeInTheDocument();
    expect(screen.getByText('Ownerless (Legacy)')).toBeInTheDocument();

    await user.selectOptions(screen.getByLabelText('Scheduling policy'), 'SJF');
    await user.click(screen.getByRole('button', { name: 'Apply Policy' }));
    expect(await screen.findByRole('dialog')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Switch to SJF' }));

    await waitFor(() => {
      expect(switchSpy).toHaveBeenCalledWith({ policy: 'SJF' });
    });
  });
});
