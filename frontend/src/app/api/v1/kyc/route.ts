import { NextRequest } from 'next/server';
import { call } from '@/lib/grpc/banking';
import { authorization, grpcResponse } from '@/lib/grpc/http';
import { customerView } from '@/lib/grpc/kyc-customer';

export async function GET(request: NextRequest) {
  return grpcResponse(
    call('kyc', 'GetStatus', authorization(request), {}).then(customerView),
  );
}

export async function POST(request: NextRequest) {
  const body = await request.json();
  return grpcResponse(
    call('kyc', 'Apply', authorization(request), {
      fullName: body.fullName,
      documentReference: body.documentReference,
    }).then(customerView),
  );
}
