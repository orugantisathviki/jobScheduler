import axios, { AxiosError, type AxiosInstance } from 'axios';
import { getApiBaseUrl } from '../config/env';
import { ApiClientError, type ApiErrorResponse } from '../types/api';
import { loadStoredSession } from './authStorage';

type UnauthorizedListener = (reason: string) => void;

let unauthorizedListener: UnauthorizedListener | null = null;

export function setUnauthorizedListener(listener: UnauthorizedListener | null): void {
  unauthorizedListener = listener;
}

export function toApiClientError(err: unknown): ApiClientError {
  if (err instanceof ApiClientError) {
    return err;
  }
  if (axios.isAxiosError(err)) {
    const axiosErr = err as AxiosError<Partial<ApiErrorResponse>>;
    const status = axiosErr.response?.status ?? 0;
    const data = axiosErr.response?.data;
    if (data && typeof data === 'object') {
      const message =
        typeof data.message === 'string' && data.message.trim().length > 0
          ? data.message
          : typeof data.error === 'string' && data.error.trim().length > 0
            ? data.error
            : `Request failed with status ${status}`;
      const fieldErrors =
        data.fieldErrors && typeof data.fieldErrors === 'object' ? data.fieldErrors : {};
      return new ApiClientError(message, status, fieldErrors);
    }
    if (status > 0) {
      return new ApiClientError(`Request failed with status ${status}`, status);
    }
    return new ApiClientError(
      axiosErr.message || 'Unable to reach scheduler backend API',
      0
    );
  }
  if (err instanceof Error) {
    return new ApiClientError(err.message);
  }
  return new ApiClientError('Unexpected error occurred');
}

export function createHttpClient(): AxiosInstance {
  const client = axios.create({
    baseURL: getApiBaseUrl(),
    headers: {
      'Content-Type': 'application/json',
    },
    timeout: 15_000,
  });

  client.interceptors.request.use((config) => {
    const session = loadStoredSession();
    if (session?.accessToken) {
      config.headers.Authorization = `Bearer ${session.accessToken}`;
    }
    return config;
  });

  client.interceptors.response.use(
    (response) => response,
    (error) => {
      const normalized = toApiClientError(error);
      const requestUrl = axios.isAxiosError(error) ? error.config?.url ?? '' : '';
      const isPublicAuthAttempt =
        requestUrl.includes('/api/auth/login') || requestUrl.includes('/api/auth/register');

      if (normalized.status === 401 && !isPublicAuthAttempt && unauthorizedListener) {
        unauthorizedListener('Session expired or invalid. Please sign in again.');
      }
      return Promise.reject(normalized);
    }
  );

  return client;
}

export const httpClient = createHttpClient();
