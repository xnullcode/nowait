import { render, screen, fireEvent, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { MemoryRouter, Route, Routes, useLocation } from 'react-router-dom';
import LoginPage from '../pages/LoginPage';
import RegisterPage from '../pages/RegisterPage';
import HubPage from '../pages/HubPage';
import AdminPage from '../pages/AdminPage';
import DashboardPage from '../pages/DashboardPage';

vi.mock('../api/axiosConfig', () => ({
  default: {
    get: vi.fn(),
    post: vi.fn(),
    put: vi.fn(),
    patch: vi.fn(),
    delete: vi.fn(),
  },
}));

import api from '../api/axiosConfig';

function RouteStateProbe({ label }) {
  const location = useLocation();
  return (
    <div>
      <span>{label}</span>
      <span data-testid="panel-token">{location.state?.panelToken || ''}</span>
      <span data-testid="panel-scope">{location.state?.scope || ''}</span>
    </div>
  );
}

describe('Authentication and panel unlock flows', () => {
  beforeEach(() => {
    localStorage.clear();
    vi.clearAllMocks();
  });

  it('logs a user in and never stores raw passcodes in localStorage', async () => {
    api.post.mockResolvedValueOnce({
      data: {
        token: 'kiosk-token-abc',
        cafeName: 'Rocket Cafe',
        hasAdminPasscode: true,
        hasOrderPasscode: true,
        scope: 'KIOSK',
      },
    });

    render(
      <MemoryRouter initialEntries={['/login']}>
        <Routes>
          <Route path="/login" element={<LoginPage />} />
          <Route path="/hub" element={<div>Hub Screen</div>} />
        </Routes>
      </MemoryRouter>
    );

    fireEvent.change(screen.getByPlaceholderText(/enter username/i), {
      target: { value: 'owner1' },
    });
    fireEvent.change(screen.getByPlaceholderText(/enter password/i), {
      target: { value: 'secret123' },
    });
    fireEvent.click(screen.getByRole('button', { name: /sign in/i }));

    await waitFor(() => {
      expect(api.post).toHaveBeenCalledWith('/api/auth/login', {
        username: 'owner1',
        password: 'secret123',
      });
      expect(localStorage.getItem('cafe_token')).toBe('kiosk-token-abc');
      expect(localStorage.getItem('cafe_name')).toBe('Rocket Cafe');
      expect(localStorage.getItem('cafe_admin_passcode')).toBeNull();
      expect(localStorage.getItem('cafe_order_passcode')).toBeNull();
      expect(screen.getByText(/hub screen/i)).toBeInTheDocument();
    });
  });

  it('registers a new cafe and never stores raw passcodes in localStorage', async () => {
    api.post.mockResolvedValueOnce({
      data: {
        token: 'kiosk-token-new',
        cafeName: 'Moonlight Cafe',
        hasAdminPasscode: true,
        hasOrderPasscode: true,
        scope: 'KIOSK',
      },
    });

    render(
      <MemoryRouter initialEntries={['/register']}>
        <Routes>
          <Route path="/register" element={<RegisterPage />} />
          <Route path="/hub" element={<div>Hub Screen</div>} />
        </Routes>
      </MemoryRouter>
    );

    fireEvent.change(screen.getByPlaceholderText(/e\.g\. the daily grind/i), {
      target: { value: 'Moonlight Cafe' },
    });
    fireEvent.change(screen.getByPlaceholderText(/enter username/i), {
      target: { value: 'newowner' },
    });
    fireEvent.change(screen.getByPlaceholderText(/enter password/i), {
      target: { value: 'welcome123' },
    });
    fireEvent.change(screen.getByPlaceholderText(/admin pin/i), {
      target: { value: '1234' },
    });
    fireEvent.change(screen.getByPlaceholderText(/staff pin/i), {
      target: { value: '5678' },
    });
    fireEvent.click(screen.getByRole('button', { name: /get started/i }));

    await waitFor(() => {
      expect(api.post).toHaveBeenCalledWith('/api/auth/register', {
        username: 'newowner',
        password: 'welcome123',
        cafeName: 'Moonlight Cafe',
        adminPasscode: '1234',
        orderPasscode: '5678',
      });
      expect(localStorage.getItem('cafe_token')).toBe('kiosk-token-new');
      expect(localStorage.getItem('cafe_name')).toBe('Moonlight Cafe');
      expect(localStorage.getItem('cafe_admin_passcode')).toBeNull();
      expect(localStorage.getItem('cafe_order_passcode')).toBeNull();
      expect(screen.getByText(/hub screen/i)).toBeInTheDocument();
    });
  });

  it('unlocks admin panel via /api/auth/unlock and shows error on 401 without writing passcodes to localStorage', async () => {
    localStorage.setItem('cafe_token', 'kiosk-token-base');
    localStorage.setItem('cafe_name', 'Rocket Cafe');

    api.post
      .mockRejectedValueOnce({ response: { status: 401, data: 'Invalid passcode' } })
      .mockResolvedValueOnce({
        data: {
          token: 'admin-ephemeral-token',
          cafeName: 'Rocket Cafe',
          hasAdminPasscode: true,
          hasOrderPasscode: true,
          scope: 'ADMIN',
        },
      });

    render(
      <MemoryRouter initialEntries={['/hub']}>
        <Routes>
          <Route path="/hub" element={<HubPage />} />
          <Route path="/admin" element={<RouteStateProbe label="Admin Unlocked" />} />
        </Routes>
      </MemoryRouter>
    );

    const launchButtons = screen.getAllByRole('button', { name: /launch/i });
    fireEvent.click(launchButtons[2]); // Admin Panel

    fireEvent.change(screen.getByPlaceholderText(/enter passcode/i), {
      target: { value: 'wrong-pin' },
    });
    fireEvent.click(screen.getByRole('button', { name: /unlock/i }));

    expect(await screen.findByText(/incorrect passcode/i)).toBeInTheDocument();

    fireEvent.change(screen.getByPlaceholderText(/enter passcode/i), {
      target: { value: 'admin-pin' },
    });
    fireEvent.click(screen.getByRole('button', { name: /unlock/i }));

    await waitFor(() => {
      expect(api.post).toHaveBeenLastCalledWith('/api/auth/unlock', {
        panel: 'ADMIN',
        passcode: 'admin-pin',
      });
      expect(screen.getByText('Admin Unlocked')).toBeInTheDocument();
      expect(screen.getByTestId('panel-token')).toHaveTextContent('admin-ephemeral-token');
      expect(screen.getByTestId('panel-scope')).toHaveTextContent('ADMIN');
      expect(localStorage.getItem('cafe_token')).toBe('kiosk-token-base');
      expect(localStorage.getItem('cafe_admin_passcode')).toBeNull();
      expect(localStorage.getItem('cafe_order_passcode')).toBeNull();
    });
  });

  it('redirects AdminPage and DashboardPage to /hub when no in-memory panelToken exists', async () => {
    localStorage.setItem('cafe_token', 'kiosk-token-base');

    const { unmount } = render(
      <MemoryRouter initialEntries={[{ pathname: '/admin' }]}>
        <Routes>
          <Route path="/admin" element={<AdminPage />} />
          <Route path="/hub" element={<div>Hub Redirected</div>} />
        </Routes>
      </MemoryRouter>
    );

    expect(await screen.findByText('Hub Redirected')).toBeInTheDocument();
    unmount();

    render(
      <MemoryRouter initialEntries={[{ pathname: '/staff' }]}>
        <Routes>
          <Route path="/staff" element={<DashboardPage />} />
          <Route path="/hub" element={<div>Hub Redirected Staff</div>} />
        </Routes>
      </MemoryRouter>
    );

    expect(await screen.findByText('Hub Redirected Staff')).toBeInTheDocument();
  });

  it('uses in-memory elevated token for AdminPage settings and keeps localStorage kiosk token intact', async () => {
    localStorage.setItem('cafe_token', 'kiosk-token-base');
    localStorage.setItem('cafe_name', 'Rocket Cafe');

    api.get.mockResolvedValueOnce({ data: [] });
    api.put.mockResolvedValueOnce({
      data: {
        token: 'refreshed-admin-token',
        cafeName: 'Rocket Cafe 2',
        hasAdminPasscode: true,
        hasOrderPasscode: true,
        scope: 'ADMIN',
      },
    });

    render(
      <MemoryRouter
        initialEntries={[{ pathname: '/admin', state: { authorized: true, panelToken: 'admin-ephemeral-token', scope: 'ADMIN' } }]}
      >
        <Routes>
          <Route path="/admin" element={<AdminPage />} />
          <Route path="/hub" element={<div>Hub Screen</div>} />
        </Routes>
      </MemoryRouter>
    );

    await waitFor(() => {
      expect(api.get).toHaveBeenCalledWith('/api/menu', {
        headers: { Authorization: 'Bearer admin-ephemeral-token' },
      });
    });

    fireEvent.click(screen.getByRole('button', { name: /settings/i }));
    fireEvent.change(screen.getByDisplayValue('Rocket Cafe'), {
      target: { value: 'Rocket Cafe 2' },
    });
    fireEvent.click(screen.getByRole('button', { name: /save changes/i }));
    fireEvent.change(screen.getByPlaceholderText(/^password$/i), {
      target: { value: 'current-secret' },
    });
    fireEvent.click(screen.getByRole('button', { name: /confirm/i }));

    await waitFor(() => {
      expect(api.put).toHaveBeenCalledWith(
        '/api/user/settings',
        { currentPassword: 'current-secret', cafeName: 'Rocket Cafe 2' },
        { headers: { Authorization: 'Bearer admin-ephemeral-token' } }
      );
      expect(localStorage.getItem('cafe_token')).toBe('kiosk-token-base');
      expect(localStorage.getItem('cafe_name')).toBe('Rocket Cafe 2');
      expect(localStorage.getItem('cafe_admin_passcode')).toBeNull();
      expect(localStorage.getItem('cafe_order_passcode')).toBeNull();
    });
  });

  it('uses in-memory elevated token for DashboardPage order polling', async () => {
    localStorage.setItem('cafe_token', 'kiosk-token-base');
    api.get.mockResolvedValueOnce({ data: [] });

    render(
      <MemoryRouter
        initialEntries={[{ pathname: '/staff', state: { authorized: true, panelToken: 'orders-ephemeral-token', scope: 'ORDERS' } }]}
      >
        <Routes>
          <Route path="/staff" element={<DashboardPage />} />
          <Route path="/hub" element={<div>Hub Screen</div>} />
        </Routes>
      </MemoryRouter>
    );

    await waitFor(() => {
      expect(api.get).toHaveBeenCalledWith('/api/orders', {
        headers: { Authorization: 'Bearer orders-ephemeral-token' },
      });
    });
  });
});
