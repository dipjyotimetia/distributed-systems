# GitOps with Argo CD, canary delivery with Argo Rollouts

Argo CD watches `main` of <https://github.com/dipjyotimetia/distributed-systems.git> and reconciles the Kustomize overlays in this repository. Nothing in `kubernetes/base` or the existing overlays changed: the waves and canaries are added by a Kustomize Component on top.

## Layout

| Path | Purpose |
|---|---|
| `projects/banking.yaml` | AppProjects `banking` (non-prod, in-cluster) and `banking-prod` (cluster `banking-prod`, change window) |
| `bootstrap/root-app.yaml` | App of apps; syncs `apps/` |
| `apps/` | Always-on Applications: `banking-observability` (wave 0), `banking-full` (wave 1), both automated with prune and self-heal |
| `optional/` | Applications you apply by hand: `banking-base`, `banking-payments`, `banking-canary`, `banking-analytics`, `banking-prod-like` (manual sync) |
| `envs/{base,full,payments,canary}` | The Argo CD sources: the matching overlay (`overlays/local`, `full`, `payments-local`, `canary`) plus the sync-wave component |
| `components/sync-waves` | Adds `argocd.argoproj.io/sync-wave` annotations by kind and name |

`banking-base`, `banking-full`, `banking-payments` and `banking-canary` all render into namespace `banking-app` with the same object names, so enable exactly one of them per cluster. `banking-analytics` is an add-on that works next to any of them.

## Bootstrap

Prerequisites: a cluster, Argo CD installed in namespace `argocd`, and the `argocd` CLI or `kubectl` access.

```bash
# 0. Application health check (required for cross-app waves, see below)
kubectl patch configmap argocd-cm -n argocd --patch-file kubernetes/gitops/bootstrap/argocd-cm-application-health.yaml

# 1. Projects, then the root app
kubectl apply -f kubernetes/gitops/projects/banking.yaml
kubectl apply -f kubernetes/gitops/bootstrap/root-app.yaml

# 2. Watch it converge: observability first, then the platform
argocd app list
argocd app wait banking-observability banking-full --health --timeout 900
```

The root app only creates the two Application objects in `apps/`. Each then syncs its own path.

To use another variant instead of `banking-full`, delete `apps/banking-full.yaml` from your branch (or sync `banking-root` without it) and apply one of `optional/*.yaml`.

### Health of child Applications (required for wave ordering across apps)

Argo CD removed the built-in health assessment for `Application` resources in 1.8. Without a custom check, the root app treats every child as healthy immediately and `banking-full` does not wait for `banking-observability`. The `argocd-cm` entry `resource.customizations.health.argoproj.io_Application` is therefore required. It ships in `bootstrap/argocd-cm-application-health.yaml` and step 0 above applies it; restart `argocd-application-controller` if your version does not pick up the change.

## Sync waves inside an app

Lower waves must be healthy before higher ones start.

| Wave | Resources |
|---|---|
| -10 | Namespace, ServiceAccount, Role, RoleBinding |
| -8 | ConfigMaps, Secrets |
| -7 | NetworkPolicies |
| -6 | Services; Postgres, Redis, MongoDB, Redpanda, payments Postgres/MQ StatefulSets and their PVCs |
| -4 | `*-bootstrap-*` Jobs (database roles and Temporal databases) |
| -3 | Temporal |
| -1 | AnalysisTemplates |
| 0 | Application services, workers, Rollouts (default) |
| 5 | HPA, CronJobs |

`seed-user-pool` is already an Argo CD PostSync hook in the base and runs after everything else is healthy. Image tags are untouched: CI keeps them current in `kubernetes/base/deployments`, and Argo CD rolls them out.

## Sync policy

- Non-prod (`banking` project): `automated` with `prune` and `selfHeal`, `PruneLast=true`, bounded retries with backoff.
- Prod-like (`banking-prod` project, `optional/banking-prod-like.yaml`): no `automated` block. A person runs `argocd app diff banking-prod-like` then `argocd app sync banking-prod-like`. The project's sync window blocks every sync, manual ones included, outside Monday to Thursday 08:00 to 18:00 UTC (`manualSync: false`; setting it to `true` would let a person sync outside the window); adjust it for your change policy. Register the target first: `argocd cluster add <kube-context> --name banking-prod`.
- `ignoreDifferences` on `/spec/replicas` for `banking-sim` (HPA) and, in the canary variants, for `banking-gateway` and `banking-transactions` (Argo Rollouts scale those Deployments to zero), with `RespectIgnoreDifferences=true` so syncs do not reset them either.

## Canary delivery (Argo Rollouts)

`kubernetes/components/progressive-delivery` (used by `kubernetes/overlays/canary` and `envs/canary`) adds:

- `Rollout` `banking-gateway-rollout` and `banking-transactions-rollout`. Each references the existing Deployment through `workloadRef` (`scaleDown: progressively`), so pod template and image tag still come from the base Deployment. A patch sets the Deployments to 0 replicas and each Rollout runs 4.
- Steps: 25% (1 of 4 pods), pause 2 minutes, 50% (2 of 4), pause 3 minutes, 100%. No traffic router is shipped, so weight is the replica ratio; 4 replicas make 25% and 50% exact. A true 10% step needs 10 replicas or a traffic router. The base only annotates pods with `sidecar.istio.io/inject` and ships no Istio resources (no VirtualService or Gateway), so these overlays do not assume a mesh. If you run Istio, add a `trafficRouting.istio` block and stable/canary Services in your own overlay.
- Analysis runs in the background from step 1. A failed metric aborts the rollout and returns to the stable ReplicaSet.
- `AnalysisTemplate`s against `http://prometheus.observability.svc.cluster.local:9090`, using Micrometer metrics, each filtered to the canary pods with `rollouts_pod_template_hash=~"{{args.canary-hash}}"` (the Rollout passes `podTemplateHashValue: Latest`):
  - `http-error-ratio`: 5xx share of `http_server_requests_seconds_count`, failing above 2% (two failures allowed).
  - `http-p95-latency` (api-gateway): `histogram_quantile(0.95, ...http_server_requests_seconds_bucket...)`, failing above 1 second. api-gateway enables histogram buckets for `http.server.requests`.
  - `http-mean-latency` (transactions-service): `_sum / _count`, failing above 0.5 seconds. transactions-service publishes no buckets, so a p95 is not available for it.

Prometheus now scrapes api-gateway and transactions-service per pod (endpoints service discovery in `kubernetes/observability/prometheus-config.yaml`, job labels unchanged, `instance` is the pod name). Scraping through the Service with several replicas alternated pods on one target and corrupted counter rates. The pod's `rollouts-pod-template-hash` label becomes `rollouts_pod_template_hash`.

A canary with no traffic reads as healthy: an empty result gives `or vector(0)` and a 0/0 `NaN` is accepted by `isNaN(result[0]) ||`. Run the simulation client or smoke traffic during a rollout, or the gates pass without evidence.

Install the controller before syncing a canary variant (pin the version you have tested):

```bash
kubectl create namespace argo-rollouts
kubectl apply -n argo-rollouts -f https://github.com/argoproj/argo-rollouts/releases/latest/download/install.yaml
kubectl argo rollouts get rollout banking-gateway-rollout -n banking-app --watch
```

## Notes

- The analytics add-on assumes the plaintext Redpanda in `kubernetes/base`. It is not compatible with `kubernetes/overlays/kafka-sasl` (its Kafka tables carry no credentials).
- ClickHouse runs the init SQL only when it creates an empty data directory. The analytics overlay therefore adds an `apply-ddl` sidecar that re-applies the idempotent DDL each time the pod starts, and a changed ConfigMap restarts the pod. All statements are `IF NOT EXISTS`, so changing an existing table needs an explicit `ALTER` migration file.

## Validate locally

```bash
kustomize build kubernetes/gitops/envs/full >/dev/null
kustomize build kubernetes/gitops/envs/canary >/dev/null
kustomize build kubernetes/overlays/analytics >/dev/null
python3 -m unittest discover -s tests/analytics -v
```
