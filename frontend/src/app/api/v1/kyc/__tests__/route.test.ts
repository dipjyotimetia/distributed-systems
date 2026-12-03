/** @jest-environment node */

import { NextRequest } from 'next/server';
import { call } from '@/lib/grpc/banking';
import { GET, POST } from '../route';
import { POST as decide } from '../../operations/kyc/route';

jest.mock('@/lib/grpc/banking', () => ({ call: jest.fn() }));

const callMock = call as jest.Mock;
const proposal = {
  pendingApproval: false,
  proposedBy: '0',
  proposedDecision: '',
  proposedAt: '',
};

afterEach(() => callMock.mockReset());

test('customer status drops the operator-only proposal fields', async () => {
  callMock.mockResolvedValue({
    status: 'PENDING',
    latest: { id: 'c1', fullName: 'Ada', status: 'PENDING', ...proposal },
  });

  const response = await GET(
    new NextRequest('http://localhost/api/v1/kyc', {
      headers: { authorization: 'Bearer fixture' },
    }),
  );

  expect(await response.json()).toEqual({
    status: 'PENDING',
    latest: { id: 'c1', fullName: 'Ada', status: 'PENDING' },
  });
  expect(callMock).toHaveBeenCalledWith(
    'kyc',
    'GetStatus',
    'Bearer fixture',
    {},
  );
});

test('customer apply drops the operator-only proposal fields', async () => {
  callMock.mockResolvedValue({ id: 'c1', status: 'PENDING', ...proposal });

  const response = await POST(
    new NextRequest('http://localhost/api/v1/kyc', {
      method: 'POST',
      body: JSON.stringify({ fullName: 'Ada', documentReference: 'D1' }),
    }),
  );

  expect(await response.json()).toEqual({ id: 'c1', status: 'PENDING' });
});

test('operator decisions forward the explicit action and expected proposer', async () => {
  callMock.mockResolvedValue({ id: 'c1' });

  await decide(
    new NextRequest('http://localhost/api/v1/operations/kyc', {
      method: 'POST',
      headers: { authorization: 'Bearer op' },
      body: JSON.stringify({
        caseId: 'c1',
        approve: false,
        action: 'REJECT_PROPOSAL',
        expectedProposedBy: '8',
      }),
    }),
  );

  expect(callMock).toHaveBeenCalledWith('kyc', 'Decide', 'Bearer op', {
    caseId: 'c1',
    approve: false,
    action: 'DECIDE_ACTION_REJECT_PROPOSAL',
    expectedProposedBy: '8',
  });
});

test('an unknown action is a 400 and never reaches kyc-service', async () => {
  const response = await decide(
    new NextRequest('http://localhost/api/v1/operations/kyc', {
      method: 'POST',
      body: JSON.stringify({ caseId: 'c1', action: 'DROP_TABLE' }),
    }),
  );

  expect(response.status).toBe(400);
  expect(callMock).not.toHaveBeenCalled();
});
