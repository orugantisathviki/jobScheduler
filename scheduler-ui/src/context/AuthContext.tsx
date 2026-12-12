import React, { createContext, useCallback, useContext, useEffect, useMemo, useState } from 'react';
import { authService } from '../services/authService';
import {
  clearStoredSession,
  isSessionExpired,
  loadStoredSession,
  saveStoredSession,
} from '../services/authStorage';
import { setUnauthorizedListener } from '../services/httpClient';
import type { AuthSession, LoginRequest, RegisterRequest, RegisterResponse } from '../types/auth';

interface AuthContextValue {
  session: AuthSession | null;
  isAuthenticated: boolean;
  isAdmin: boolean;
  sessionNotice: string | null;
  suppressReturnRedirect: boolean;
  login: (credentials: LoginRequest) => Promise<AuthSession>;
  register: (payload: RegisterRequest) => Promise<RegisterResponse>;
  logout: (notice?: string | null) => void;
  clearNotice: () => void;
}

const AuthContext = createContext<AuthContextValue | null>(null);

export function AuthProvider({ children }: { children: React.ReactNode }) {
  const [session, setSession] = useState<AuthSession | null>(() => loadStoredSession());
  const [sessionNotice, setSessionNotice] = useState<string | null>(null);
  const [suppressReturnRedirect, setSuppressReturnRedirect] = useState(false);

  const logout = useCallback((notice: string | null = null) => {
    clearStoredSession();
    setSession(null);
    setSessionNotice(notice);
    setSuppressReturnRedirect(notice === null);
  }, []);

  const clearNotice = useCallback(() => {
    setSessionNotice(null);
  }, []);

  useEffect(() => {
    setUnauthorizedListener((reason) => {
      logout(reason);
    });
    return () => setUnauthorizedListener(null);
  }, [logout]);

  useEffect(() => {
    if (!session) {
      return;
    }
    if (isSessionExpired(session)) {
      logout('Your session expired. Please sign in again.');
      return;
    }
    const msUntilExpiry = Date.parse(session.expiresAt) - Date.now();
    if (msUntilExpiry <= 0) {
      logout('Your session expired. Please sign in again.');
      return;
    }
    const timer = window.setTimeout(() => {
      logout('Your session expired. Please sign in again.');
    }, Math.min(msUntilExpiry, 2_147_483_647));
    return () => window.clearTimeout(timer);
  }, [session, logout]);

  const login = useCallback(async (credentials: LoginRequest): Promise<AuthSession> => {
    const response = await authService.login(credentials);
    const nextSession: AuthSession = {
      accessToken: response.accessToken,
      expiresAt: response.expiresAt,
      userId: response.userId,
      email: response.email,
      role: response.role,
    };
    saveStoredSession(nextSession);
    setSession(nextSession);
    setSessionNotice(null);
    setSuppressReturnRedirect(false);
    return nextSession;
  }, []);

  const register = useCallback(async (payload: RegisterRequest): Promise<RegisterResponse> => {
    return authService.register(payload);
  }, []);

  const value = useMemo<AuthContextValue>(
    () => ({
      session,
      isAuthenticated: session !== null && !isSessionExpired(session),
      isAdmin: session?.role === 'ROLE_ADMIN',
      sessionNotice,
      suppressReturnRedirect,
      login,
      register,
      logout,
      clearNotice,
    }),
    [session, sessionNotice, suppressReturnRedirect, login, register, logout, clearNotice]
  );

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth(): AuthContextValue {
  const ctx = useContext(AuthContext);
  if (!ctx) {
    throw new Error('useAuth must be used inside AuthProvider');
  }
  return ctx;
}
