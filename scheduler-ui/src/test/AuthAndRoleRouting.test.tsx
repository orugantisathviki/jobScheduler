import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { App } from '../App';
import { AuthProvider } from '../context/AuthContext';
import { authService } from '../services/authService';
import { jobService } from '../services/jobService';
import { monitoringService } from '../services/monitoringService';
import { saveStoredSession } from '../services/authStorage';
import type { AuthSession } from '../types/auth';

function renderApp(initialEntries: string[]) {
  return render(
    <MemoryRouter initialEntries={initialEntries}>
      <AuthProvider>
        <App />
      </AuthProvider>
    </MemoryRouter>
  );
}

const USER_SESSION: AuthSession = {
  accessToken: 'user-jwt',
  expiresAt: new Date(Date.now() + 3_600_000).toISOString(),
  userId: '11111111-1111-1111-1111-111111111111',
  email: 'user@example.com',
  role: 'ROLE_USER',
};

const ADMIN_SESSION: AuthSession = {
  accessToken: 'admin-jwt',
  expiresAt: new Date(Date.now() + 3_600_000).toISOString(),
  userId: '22222222-2222-2222-2222-222222222222',
  email: 'admin@example.com',
  role: 'ROLE_ADMIN',
};

describe('Authentication and role-aware routing', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('redirects unauthenticated visitors from /dashboard to /login', async () => {
    renderApp(['/dashboard']);
    expect(await screen.findByText('Sign in to Job Scheduler')).toBeInTheDocument();
  });

  it('logs in a user via authService and navigates to dashboard', async () => {
    const user = userEvent.setup();
    vi.spyOn(authService, 'login').mockResolvedValue({
      accessToken: 'signed-token-value',
      tokenType: 'Bearer',
      expiresInSeconds: 3600,
      expiresAt: USER_SESSION.expiresAt,
      userId: USER_SESSION.userId,
      email: USER_SESSION.email,
      role: 'ROLE_USER',
    });
    vi.spyOn(jobService, 'getSummary').mockResolvedValue({
      totalJobs: 0,
      created: 0,
      waiting: 0,
      ready: 0,
      running: 0,
      completed: 0,
      failed: 0,
      cancelled: 0,
    });
    vi.spyOn(jobService, 'listJobsPaged').mockResolvedValue({
      content: [],
      page: 0,
      size: 8,
      totalElements: 0,
      totalPages: 0,
      first: true,
      last: true,
    });

    renderApp(['/login']);
    await user.type(await screen.findByLabelText('Email address'), 'user@example.com');
    await user.type(screen.getByLabelText('Password'), 'Password123');
    await user.click(screen.getByRole('button', { name: 'Sign in' }));

    await waitFor(() => {
      expect(authService.login).toHaveBeenCalledWith({
        email: 'user@example.com',
        password: 'Password123',
      });
    });
    expect(await screen.findByText('My Job Dashboard')).toBeInTheDocument();
  });

  it('registers a user via authService without exposing role selection', async () => {
    const user = userEvent.setup();
    vi.spyOn(authService, 'register').mockResolvedValue({
      id: USER_SESSION.userId,
      email: 'newuser@example.com',
      role: 'ROLE_USER',
      createdAt: new Date().toISOString(),
    });

    renderApp(['/register']);
    expect(await screen.findByText(/Standard accounts receive ROLE_USER access/i)).toBeInTheDocument();

    await user.type(screen.getByLabelText('Email address'), 'newuser@example.com');
    await user.type(screen.getByLabelText('Password'), 'SecurePass1');
    await user.click(screen.getByRole('button', { name: 'Create account' }));

    expect(await screen.findByText('Account registered for newuser@example.com')).toBeInTheDocument();
  });

  it('hides Monitoring and Admin Console from ROLE_USER and blocks direct navigation', async () => {
    saveStoredSession(USER_SESSION);
    vi.spyOn(jobService, 'getSummary').mockResolvedValue({
      totalJobs: 0,
      created: 0,
      waiting: 0,
      ready: 0,
      running: 0,
      completed: 0,
      failed: 0,
      cancelled: 0,
    });
    vi.spyOn(jobService, 'listJobsPaged').mockResolvedValue({
      content: [],
      page: 0,
      size: 8,
      totalElements: 0,
      totalPages: 0,
      first: true,
      last: true,
    });

    renderApp(['/monitoring']);

    expect(await screen.findByText('Administrator access required')).toBeInTheDocument();
    expect(screen.queryByRole('link', { name: 'Monitoring' })).not.toBeInTheDocument();
    expect(screen.queryByRole('link', { name: 'Admin Console' })).not.toBeInTheDocument();
  });

  it('displays Monitoring and Admin Console navigation for ROLE_ADMIN and supports logout', async () => {
    const user = userEvent.setup();
    saveStoredSession(ADMIN_SESSION);
    vi.spyOn(jobService, 'getSummary').mockResolvedValue({
      totalJobs: 0,
      created: 0,
      waiting: 0,
      ready: 0,
      running: 0,
      completed: 0,
      failed: 0,
      cancelled: 0,
    });
    vi.spyOn(jobService, 'listJobsPaged').mockResolvedValue({
      content: [],
      page: 0,
      size: 8,
      totalElements: 0,
      totalPages: 0,
      first: true,
      last: true,
    });
    vi.spyOn(monitoringService, 'getSummary').mockResolvedValue({
      capturedAt: new Date().toISOString(),
      activePolicy: 'HYBRID',
      engineRunning: true,
      cumulative: {
        submittedJobs: 0,
        completedJobs: 0,
        failedJobs: 0,
        cancelledJobs: 0,
        retriedJobs: 0,
        timedOutJobs: 0,
      },
      current: {
        readyQueueSize: 0,
        waitingQueueSize: 0,
        activeWorkers: 0,
        availableWorkers: 4,
        totalWorkers: 4,
        workerUtilization: 0,
      },
    });

    renderApp(['/dashboard']);

    expect(await screen.findByText('Scheduler Overview')).toBeInTheDocument();
    expect(screen.getAllByRole('link', { name: 'Monitoring' }).length).toBeGreaterThan(0);
    expect(screen.getAllByRole('link', { name: 'Admin Console' }).length).toBeGreaterThan(0);

    await user.click(screen.getByRole('button', { name: /Logout/i }));
    expect(await screen.findByText('Sign in to Job Scheduler')).toBeInTheDocument();
    expect(window.localStorage.getItem('scheduler.auth.session')).toBeNull();
  });
});
