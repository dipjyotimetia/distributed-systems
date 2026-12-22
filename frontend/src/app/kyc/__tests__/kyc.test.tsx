import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import type { ReactNode } from 'react';
import KycPage from '../page';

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

const fetchMock = jest.fn();
const originalFetch = global.fetch;

beforeEach(() => {
  fetchMock.mockReset();
  global.fetch = fetchMock;
});

afterAll(() => {
  global.fetch = originalFetch;
});

it('loads KYC status when the page opens', async () => {
  fetchMock.mockResolvedValue({
    ok: true,
    json: async () => ({
      status: 'APPROVED',
      latest: { fullName: 'Ada Lovelace', documentReference: 'DOC-1' },
    }),
  });

  render(<KycPage />);

  expect(await screen.findByText('Approved')).toBeInTheDocument();
  expect(screen.getByText('Ada Lovelace · DOC-1')).toBeInTheDocument();
  expect(fetchMock).toHaveBeenCalledWith('/api/v1/kyc');
  expect(screen.queryByText('not loaded')).not.toBeInTheDocument();
});

it.each([
  ['PASSPORT', 'Passport number', 'pa 1234567', 'PA1234567'],
  ['LICENCE', 'Licence number', '12 345 678', 'AU12345678'],
])(
  'sends a %s as the reference the service screens',
  async (type, label, typed, reference) => {
    fetchMock.mockResolvedValue({
      ok: true,
      json: async () => ({ status: 'NONE' }),
    });
    render(<KycPage />);
    expect(await screen.findByText('Not started')).toBeInTheDocument();
    fireEvent.change(screen.getByLabelText('Document'), {
      target: { value: type },
    });
    fireEvent.change(screen.getByLabelText('Full name'), {
      target: { value: 'Ada Lovelace' },
    });
    fireEvent.change(screen.getByLabelText(label), {
      target: { value: typed },
    });
    fireEvent.click(screen.getByRole('button', { name: 'Submit' }));
    await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(2));
    expect(JSON.parse(fetchMock.mock.calls[1][1].body)).toEqual({
      fullName: 'Ada Lovelace',
      documentReference: reference,
    });
  },
);
