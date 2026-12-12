import type { AuthSession } from '../types/auth';

const STORAGE_KEY = 'scheduler.auth.session';

export function isSessionExpired(session: AuthSession, nowMs: number = Date.now()): boolean {
  const expiresMs = Date.parse(session.expiresAt);
  if (Number.isNaN(expiresMs)) {
    return true;
  }
  return nowMs >= expiresMs;
}

export function loadStoredSession(nowMs: number = Date.now()): AuthSession | null {
  try {
    const raw = window.localStorage.getItem(STORAGE_KEY);
    if (!raw) {
      return null;
    }
    const parsed = JSON.parse(raw) as Partial<AuthSession>;
    if (
      typeof parsed.accessToken !== 'string' ||
      typeof parsed.expiresAt !== 'string' ||
      typeof parsed.userId !== 'string' ||
      typeof parsed.email !== 'string' ||
      (parsed.role !== 'ROLE_USER' && parsed.role !== 'ROLE_ADMIN')
    ) {
      clearStoredSession();
      return null;
    }
    const session: AuthSession = {
      accessToken: parsed.accessToken,
      expiresAt: parsed.expiresAt,
      userId: parsed.userId,
      email: parsed.email,
      role: parsed.role,
    };
    if (isSessionExpired(session, nowMs)) {
      clearStoredSession();
      return null;
    }
    return session;
  } catch {
    clearStoredSession();
    return null;
  }
}

export function saveStoredSession(session: AuthSession): void {
  window.localStorage.setItem(STORAGE_KEY, JSON.stringify(session));
}

export function clearStoredSession(): void {
  window.localStorage.removeItem(STORAGE_KEY);
}
