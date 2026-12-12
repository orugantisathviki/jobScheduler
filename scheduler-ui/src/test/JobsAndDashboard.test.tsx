import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from '../App';
import { AuthProvider } from '../context/AuthContext';
import { saveStoredSession } from '../services/authStorage';
import { jobService } from '../services/jobService';
import type { AuthSession } from '../types/auth';
import type { JobExecutionAttemptResponse, JobResponse } from '../types/job';

const USER_SESSION: AuthSession = {
  accessToken: 'user-jwt',
  expiresAt: new Date(Date.now() + 3_600_000).toISOString(),
  userId: '11111111-1111-1111-1111-111111111111',
  email: 'operator@example.com',
  role: 'ROLE_USER',
};

const SAMPLE_JOBS: JobResponse[] = [
  {
    id: 'aaaa1111-1111-1111-1111-111111111111',
    ownerId: USER_SESSION.userId,
    name: 'nightly-etl',
    jobType: 'DATA_SYNC',
    payload: '{"source":"orders"}',
    status: 'FAILED',
    priority: 8,
    estimatedDurationMs: 1200,
    submittedAt: '2026-12-12T10:00:00Z',
    scheduledAt: '2026-12-12T10:00:00Z',
    deadline: null,
    startedAt: '2026-12-12T10:00:01Z',
    completedAt: null,
    retryCount: 1,
    maxRetries: 3,
    timeoutMs: 5000,
    lastError: 'Connection timeout talking to upstream',
    dependencyIds: [],
  },
  {
    id: 'bbbb2222-2222-2222-2222-222222222222',
    ownerId: USER_SESSION.userId,
    name: 'daily-invoice',
    jobType: 'REPORT',
    payload: '{"format":"pdf"}',
    status: 'COMPLETED',
    priority: 5,
    estimatedDurationMs: 400,
    submittedAt: '2026-12-12T09:00:00Z',
    scheduledAt: '2026-12-12T09:00:00Z',
    deadline: null,
    startedAt: '2026-12-12T09:00:01Z',
    completedAt: '2026-12-12T09:00:02Z',
    retryCount: 0,
    maxRetries: 2,
    timeoutMs: 3000,
    lastError: null,
    dependencyIds: [],
  },
  {
    id: 'cccc3333-3333-3333-3333-333333333333',
    ownerId: USER_SESSION.userId,
    name: 'queued-cleanup',
    jobType: 'MAINTENANCE',
    payload: '',
    status: 'READY',
    priority: 3,
    estimatedDurationMs: 300,
    submittedAt: '2026-12-12T11:00:00Z',
    scheduledAt: '2026-12-12T11:00:00Z',
    deadline: null,
    startedAt: null,
    completedAt: null,
    retryCount: 0,
    maxRetries: 1,
    timeoutMs: 30000,
    lastError: null,
    dependencyIds: [],
  },
];

const SAMPLE_ATTEMPTS: JobExecutionAttemptResponse[] = [
  {
    attemptNumber: 1,
    retry: false,
    workerId: 'worker-1',
    startedAt: '2026-12-12T10:00:01Z',
    finishedAt: '2026-12-12T10:00:06Z',
    durationMs: 5000,
    outcomeStatus: 'FAILED',
    timedOut: true,
    failureReason: 'Execution timed out after 5000ms',
    retryDecision: 'EXHAUSTED_RETRIES',
    nextRetryAt: null,
  },
];

function renderApp(initialEntries: string[]) {
  return render(
    <MemoryRouter initialEntries={initialEntries}>
      <AuthProvider>
        <App />
      </AuthProvider>
    </MemoryRouter>
  );
}

describe('User dashboard and job management', () => {
  beforeEach(() => {
    saveStoredSession(USER_SESSION);
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('renders backend summary totals (beyond the recent slice) and recent jobs on the user dashboard', async () => {
    vi.spyOn(jobService, 'getSummary').mockResolvedValue({
      totalJobs: 27,
      created: 1,
      waiting: 2,
      ready: 4,
      running: 3,
      completed: 12,
      failed: 3,
      cancelled: 2,
    });
    vi.spyOn(jobService, 'listJobsPaged').mockResolvedValue({
      content: SAMPLE_JOBS,
      page: 0,
      size: 8,
      totalElements: 27,
      totalPages: 4,
      first: true,
      last: false,
    });

    renderApp(['/dashboard']);

    expect(await screen.findByText('My Job Dashboard')).toBeInTheDocument();
    expect(await screen.findByText('Total Submitted Jobs')).toBeInTheDocument();
    expect(screen.getByText('27')).toBeInTheDocument();
    expect(screen.getByText('12')).toBeInTheDocument();
    expect(screen.getByText('nightly-etl')).toBeInTheDocument();
    expect(screen.getByText('daily-invoice')).toBeInTheDocument();
  });

  it('supports retrying a failed job, confirmed cancellation, and paginated job navigation', async () => {
    const user = userEvent.setup();
    const pagedSpy = vi.spyOn(jobService, 'listJobsPaged').mockResolvedValue({
      content: SAMPLE_JOBS,
      page: 0,
      size: 10,
      totalElements: 13,
      totalPages: 2,
      first: true,
      last: false,
    });
    const retrySpy = vi.spyOn(jobService, 'retryJob').mockResolvedValue({
      ...SAMPLE_JOBS[0],
      status: 'READY',
    });
    const cancelSpy = vi.spyOn(jobService, 'cancelJob').mockResolvedValue({
      ...SAMPLE_JOBS[2],
      status: 'CANCELLED',
    });

    renderApp(['/jobs']);

    expect(await screen.findByText('nightly-etl')).toBeInTheDocument();
    expect(screen.getByText('Page 1 of 2 · 13 total jobs')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Previous' })).toBeDisabled();
    expect(screen.getByRole('button', { name: 'Next' })).toBeEnabled();

    await user.click(screen.getByRole('button', { name: 'Next' }));
    await waitFor(() => {
      expect(pagedSpy).toHaveBeenCalledWith(expect.objectContaining({ page: 1, size: 10 }));
    });

    await user.click(screen.getByRole('button', { name: 'Retry' }));
    await waitFor(() => {
      expect(retrySpy).toHaveBeenCalledWith(SAMPLE_JOBS[0].id, { reason: 'Retried via UI' });
    });

    const cancelButtons = screen.getAllByRole('button', { name: 'Cancel' });
    await user.click(cancelButtons[0]);
    expect(await screen.findByRole('dialog')).toBeInTheDocument();
    expect(cancelSpy).not.toHaveBeenCalled();

    await user.click(screen.getByRole('button', { name: 'Cancel Job' }));
    await waitFor(() => {
      expect(cancelSpy).toHaveBeenCalledWith(SAMPLE_JOBS[0].id, { reason: 'Cancelled via UI' });
    });
  });

  it('submits a new job through SubmitJobPage', async () => {
    const user = userEvent.setup();
    const createSpy = vi.spyOn(jobService, 'createJob').mockResolvedValue(SAMPLE_JOBS[2]);
    vi.spyOn(jobService, 'getJob').mockResolvedValue(SAMPLE_JOBS[2]);
    vi.spyOn(jobService, 'getExecutions').mockResolvedValue([]);

    renderApp(['/jobs/new']);

    await user.type(await screen.findByLabelText('Job Name'), 'queued-cleanup');
    await user.click(screen.getByRole('button', { name: 'Submit Job' }));

    await waitFor(() => {
      expect(createSpy).toHaveBeenCalledTimes(1);
    });
    expect(await screen.findByText('Execution Attempts (0)')).toBeInTheDocument();
  });

  it('displays job detail metadata, lastError safely, and execution attempts table', async () => {
    vi.spyOn(jobService, 'getJob').mockResolvedValue(SAMPLE_JOBS[0]);
    vi.spyOn(jobService, 'getExecutions').mockResolvedValue(SAMPLE_ATTEMPTS);

    renderApp([`/jobs/${SAMPLE_JOBS[0].id}`]);

    expect(await screen.findByText('nightly-etl')).toBeInTheDocument();
    expect(screen.getByText('Connection timeout talking to upstream')).toBeInTheDocument();
    expect(screen.getByText('Execution Attempts (1)')).toBeInTheDocument();
    expect(screen.getByText('worker-1')).toBeInTheDocument();
    expect(screen.getByText('TIMEOUT')).toBeInTheDocument();
    expect(screen.getByText('Execution timed out after 5000ms')).toBeInTheDocument();
  });
});
