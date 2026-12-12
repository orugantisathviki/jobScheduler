import axios from 'axios';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  clearStoredSession,
  isSessionExpired,
  loadStoredSession,
  saveStoredSession,
} from '../services/authStorage';
import { createHttpClient, setUnauthorizedListener, toApiClientError } from '../services/httpClient';
import { ApiClientError } from '../types/api';
import type { AuthSession } from '../types/auth';

const VALID_SESSION: AuthSession = {
  accessToken: 'jwt-header.payload.signature',
  expiresAt: new Date(Date.now() + 60 * 60 * 1000).toISOString(),
  userId: '11111111-1111-1111-1111-111111111111',
  email: 'operator@example.com',
  role: 'ROLE_USER',
};

describe('authStorage and httpClient helpers', () => {
  afterEach(() => {
    clearStoredSession();
    setUnauthorizedListener(null);
    vi.restoreAllMocks();
  });

  it('persists and loads a non-expired session without storing passwords', () => {
    saveStoredSession(VALID_SESSION);
    const loaded = loadStoredSession();
    expect(loaded).toEqual(VALID_SESSION);
    const raw = window.localStorage.getItem('scheduler.auth.session') ?? '';
    expect(raw).not.toContain('password');
  });

  it('rejects and clears expired sessions automatically', () => {
    const expiredSession: AuthSession = {
      ...VALID_SESSION,
      expiresAt: new Date(Date.now() - 5_000).toISOString(),
    };
    saveStoredSession(expiredSession);

    expect(isSessionExpired(expiredSession)).toBe(true);
    expect(loadStoredSession()).toBeNull();
    expect(window.localStorage.getItem('scheduler.auth.session')).toBeNull();
  });

  it('clears malformed session entries safely', () => {
    window.localStorage.setItem('scheduler.auth.session', '{broken-json');
    expect(loadStoredSession()).toBeNull();
    expect(window.localStorage.getItem('scheduler.auth.session')).toBeNull();
  });

  it('normalizes backend ApiErrorResponse payloads into ApiClientError', () => {
    const err = new axios.AxiosError(
      'Request failed',
      'ERR_BAD_REQUEST',
      undefined,
      undefined,
      {
        status: 400,
        statusText: 'Bad Request',
        headers: {},
        config: { headers: new axios.AxiosHeaders() },
        data: {
          status: 400,
          error: 'Bad Request',
          message: 'Validation failed',
          fieldErrors: { priority: 'Priority must be between 1 and 10' },
        },
      }
    );

    const normalized = toApiClientError(err);
    expect(normalized).toBeInstanceOf(ApiClientError);
    expect(normalized.status).toBe(400);
    expect(normalized.message).toBe('Validation failed');
    expect(normalized.fieldErrors.priority).toBe('Priority must be between 1 and 10');
  });

  it('triggers unauthorized listener on 401 from protected endpoints but skips /api/auth/login', async () => {
    const listener = vi.fn();
    setUnauthorizedListener(listener);
    const client = createHttpClient();

    const make401Adapter = (url: string) =>
      async () => {
        throw new axios.AxiosError(
          'Unauthorized',
          'ERR_BAD_REQUEST',
          { url, headers: new axios.AxiosHeaders() },
          undefined,
          {
            status: 401,
            statusText: 'Unauthorized',
            headers: {},
            config: { url, headers: new axios.AxiosHeaders() },
            data: { message: 'Invalid or expired JWT token' },
          }
        );
      };

    await expect(client.get('/api/jobs', { adapter: make401Adapter('/api/jobs') })).rejects.toMatchObject({
      status: 401,
    });
    expect(listener).toHaveBeenCalledTimes(1);

    listener.mockClear();
    await expect(
      client.post('/api/auth/login', {}, { adapter: make401Adapter('/api/auth/login') })
    ).rejects.toMatchObject({
      status: 401,
    });
    expect(listener).not.toHaveBeenCalled();
  });
});
