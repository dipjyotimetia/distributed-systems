import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import type { ReactNode } from 'react';
import ProfilePage from '../page';

const refreshToken = jest.fn();
jest.mock(
  '@/components/auth/ProtectedRoute',
  () =>
    ({ children }: { children: ReactNode }) =>
      children,
);
jest.mock(
  '@/components/layout/AuthenticatedLayout',
  () =>
    ({ children }: { children: ReactNode }) =>
      children,
);
jest.mock('@/lib/auth/context', () => ({
  useAuth: () => ({
    refreshToken,
    user: {
      id: 7,
      username: 'ada',
      email: 'ada@example.com',
      roles: ['USER'],
      createdAt: '2026-11-01T00:00:00Z',
      updatedAt: '2026-11-02T00:00:00Z',
    },
  }),
}));

const fetchMock = jest.fn();
const originalFetch = global.fetch;
beforeEach(() => {
  refreshToken.mockReset().mockResolvedValue(true);
  fetchMock.mockReset();
  global.fetch = fetchMock;
});
afterAll(() => {
  global.fetch = originalFetch;
});

const type = (label: string, value: string) =>
  fireEvent.change(screen.getByLabelText(label), { target: { value } });

it('shows the customer details without internal roles', () => {
  render(<ProfilePage />);
  expect(screen.getByText('ada')).toBeInTheDocument();
  expect(screen.getByText('ada@example.com')).toBeInTheDocument();
  expect(screen.getByText('1 Nov 2026')).toBeInTheDocument();
  expect(screen.queryByText('USER')).not.toBeInTheDocument();
});

it('saves an Australian mobile and address in the form the service stores', async () => {
  fetchMock.mockResolvedValue({
    ok: true,
    status: 200,
    json: async () => ({}),
  });
  render(<ProfilePage />);
  fireEvent.click(screen.getByRole('button', { name: 'Edit' }));
  type('Legal name', 'Ada Lovelace');
  type('Mobile', '0400 000 000');
  type('Street address', '1 Example Street');
  type('Suburb', 'Carlton');
  type('State', 'VIC');
  type('Postcode', '3053');
  fireEvent.click(screen.getByRole('button', { name: 'Save details' }));
  await waitFor(() => expect(refreshToken).toHaveBeenCalled());
  expect(fetchMock.mock.calls[0][0]).toBe('/api/v1/users/profile');
  expect(JSON.parse(fetchMock.mock.calls[0][1].body)).toEqual({
    legalName: 'Ada Lovelace',
    phone: '+61400000000',
    addressLine1: '1 Example Street',
    locality: 'Carlton',
    region: 'VIC',
    postalCode: '3053',
    country: 'AU',
  });
});

it('asks for the rest of a half-filled address', () => {
  render(<ProfilePage />);
  fireEvent.click(screen.getByRole('button', { name: 'Edit' }));
  type('Suburb', 'Carlton');
  fireEvent.click(screen.getByRole('button', { name: 'Save details' }));
  expect(screen.getByRole('alert')).toHaveTextContent(
    'every part of your address',
  );
  expect(fetchMock).not.toHaveBeenCalled();
});
