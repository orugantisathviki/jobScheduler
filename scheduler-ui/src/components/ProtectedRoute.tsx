import { ShieldAlert } from 'lucide-react';
import { Link, Navigate, Outlet, useLocation } from 'react-router-dom';
import { useAuth } from '../context/AuthContext';

export function ProtectedRoute({ requireAdmin = false }: { requireAdmin?: boolean }) {
  const { isAuthenticated, isAdmin, suppressReturnRedirect } = useAuth();
  const location = useLocation();

  if (!isAuthenticated) {
    return (
      <Navigate
        to="/login"
        replace
        state={suppressReturnRedirect ? undefined : { from: location.pathname }}
      />
    );
  }

  if (requireAdmin && !isAdmin) {
    return (
      <div className="mx-auto max-w-lg rounded-xl border border-amber-200 bg-white p-8 text-center shadow-sm">
        <div className="mx-auto flex h-11 w-11 items-center justify-center rounded-full bg-amber-50 text-amber-600">
          <ShieldAlert className="h-6 w-6" aria-hidden="true" />
        </div>
        <h2 className="mt-4 text-lg font-semibold text-slate-900">Administrator access required</h2>
        <p className="mt-2 text-sm text-slate-600">
          Your account role (<span className="font-mono">ROLE_USER</span>) is scoped to your own jobs.
          System-wide monitoring and configuration require <span className="font-mono">ROLE_ADMIN</span>.
        </p>
        <Link
          to="/dashboard"
          className="mt-5 inline-flex items-center rounded-lg bg-slate-900 px-4 py-2 text-sm font-medium text-white hover:bg-slate-800"
        >
          Return to Dashboard
        </Link>
      </div>
    );
  }

  return <Outlet />;
}
