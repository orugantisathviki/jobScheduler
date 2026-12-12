export type UserRole = 'ROLE_USER' | 'ROLE_ADMIN';

export interface RegisterRequest {
  email: string;
  password: string;
}

export interface RegisterResponse {
  id: string;
  email: string;
  role: UserRole;
  createdAt: string;
}

export interface LoginRequest {
  email: string;
  password: string;
}

export interface LoginResponse {
  accessToken: string;
  tokenType: string;
  expiresInSeconds: number;
  expiresAt: string;
  userId: string;
  email: string;
  role: UserRole;
}

export interface AuthSession {
  accessToken: string;
  expiresAt: string;
  userId: string;
  email: string;
  role: UserRole;
}
