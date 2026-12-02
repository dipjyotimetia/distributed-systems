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
# 1. Projects, then the root app
kubectl apply -f kubernetes/gitops/projects/banking.yaml
kubectl apply -f kubernetes/gitops/bootstrap/root-app.yaml

# 2. Watch it converge: observability first, then the platform
argocd app list
argocd app wait banking-observability banking-full --health --timeout 900
```

The root app only creates the two Application objects in `apps/`. Each then syncs its own path.

To use another variant instead of `banking-full`, delete `apps/banking-full.yaml` from your branch (or sync `banking-root` without it) and apply one of `optional/*.yaml`.

### Health of child Applications (wave ordering across apps)

Waves between Applications only hold if Argo CD can assess an Application's health. Argo CD ships this check in current releases; if `banking-full` starts before `banking-observability` is healthy on your version, add the standard Application health check to `argocd-cm` (`resource.customizations.health.argoproj.io_Application`) as described in the Argo CD "App of Apps" operator guide.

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
- Prod-like (`banking-prod` project, `optional/banking-prod-like.yaml`): no `automated` block. A person runs `argocd app diff banking-prod-like` then `argocd app sync banking-prod-like`. The project's sync window allows syncs Monday to Thursday, 08:00 to 18:00 UTC; adjust it for your change policy. Register the target first: `argocd cluster add <kube-context> --name banking-prod`.
- `ignoreDifferences` on `/spec/replicas` for `banking-sim` (HPA) and, in the canary variants, for `banking-gateway` and `banking-transactions` (Argo Rollouts scale those Deployments to zero).

## Canary delivery (Argo Rollouts)

`kubernetes/components/progressive-delivery` (used by `kubernetes/overlays/canary` and `envs/canary`) adds:

- `Rollout` `banking-gateway-rollout` and `banking-transactions-rollout`. Each references the existing Deployment through `workloadRef` (`scaleDown: progressively`), so pod template and image tag still come from the base Deployment. A patch sets the Deployments to 0 replicas and the Rollouts run 2.
- Steps: 10%, pause 2 minutes, 50%, pause 3 minutes, 100%. Analysis runs in the background from step 1; a failed metric aborts the rollout and returns to the stable ReplicaSet.
- `AnalysisTemplate`s against `http://prometheus.observability.svc.cluster.local:9090`, using Micrometer metrics scraped from the services:
  - `http-error-ratio`: 5xx share of `http_server_requests_seconds_count`, failing above 2% (two failures allowed).
  - `http-p95-latency` (api-gateway): `histogram_quantile(0.95, ...http_server_requests_seconds_bucket...)`, failing above 1 second. api-gateway enables histogram buckets for `http.server.requests`.
  - `http-mean-latency` (transactions-service): `_sum / _count`, failing above 0.5 seconds. transactions-service publishes no buckets, so a p95 is not available for it.

Limits to know about:

- Prometheus scrapes the stable Services, which select stable and canary pods together. The gates judge blended traffic; they catch a canary that degrades the service, but at 10% they are diluted. Scraping pods and filtering on `rollouts_pod_template_hash` would isolate the canary.
- Without a traffic router the weight is by replica count. With 2 replicas, 10% and 50% both mean one canary pod. An Istio `trafficRouting` block (the base already injects sidecars) gives exact weights.
- A quiet service reads as healthy (`or vector(0)`), so analysis passes with no traffic; run the simulation client or smoke traffic during a rollout.

Install the controller before syncing a canary variant (pin the version you have tested):

```bash
kubectl create namespace argo-rollouts
kubectl apply -n argo-rollouts -f https://github.com/argoproj/argo-rollouts/releases/latest/download/install.yaml
kubectl argo rollouts get rollout banking-gateway-rollout -n banking-app --watch
```

## Validate locally

```bash
kustomize build kubernetes/gitops/envs/full >/dev/null
kustomize build kubernetes/gitops/envs/canary >/dev/null
kustomize build kubernetes/overlays/analytics >/dev/null
python3 -m unittest discover -s tests/analytics -v
```
