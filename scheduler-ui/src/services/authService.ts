import type { LoginRequest, LoginResponse, RegisterRequest, RegisterResponse } from '../types/auth';
import { httpClient } from './httpClient';

export const authService = {
  async register(request: RegisterRequest): Promise<RegisterResponse> {
    const { data } = await httpClient.post<RegisterResponse>('/api/auth/register', request);
    return data;
  },

  async login(request: LoginRequest): Promise<LoginResponse> {
    const { data } = await httpClient.post<LoginResponse>('/api/auth/login', request);
    return data;
  },
};
