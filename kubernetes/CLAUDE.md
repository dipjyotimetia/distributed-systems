# kubernetes/

- `base/` is shared Kustomize. `overlays/` holds `local`, `full` (adds disputes and the Temporal workers), `payments-*`, `provider-isolation`, `replay`, `mtls`, `external-secrets`, and more. Other dirs: `components/`, `gitops/` (Argo CD), `observability/`, `chaos/`, `backup/`, `testing/` (journey overlays).
- Validate by rendering the overlay you touched: `kubectl kustomize kubernetes/overlays/<name>`.
- CI checks these:
  - `scripts/verify-frontend-isolation.sh`: NodePort only in `local` (30080); every Deployment has `automountServiceAccountToken: false`; no RBAC `secrets` access in `local`.
  - `scripts/check-external-secrets.py`: every Secret key a workload reads must be supplied by an ExternalSecret.
  - `tests/analytics/test_gitops_manifests.py`: Argo apps point at this repo, `main`, and paths that exist.
- **Do not edit image tags** in `base/deployments/*.yaml`, `overlays/full/`, or `overlays/payments-shared/workloads.yaml`. `scripts/version.sh update-k8s` rewrites them from `VERSION` in CI.
- `base/configmaps/app-secrets.yaml` is dev-only.
- A new service follows `docs/add-a-service.md`.
- `make test-deployment` / `test-e2e-k8s` are legacy and use old service names.
