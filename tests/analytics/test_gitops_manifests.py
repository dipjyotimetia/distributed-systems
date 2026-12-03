"""Offline structure checks for the Argo CD manifests under kubernetes/gitops.

Needs PyYAML (preinstalled on GitHub-hosted runners). Verifies that every
Application points at this repository, `main`, and a path that exists, that
destinations are allowed by the AppProject, and that the prod-like app stays on
manual sync. Rendering the kustomize paths is covered by `kustomize build` in the
work package validation, not here.
"""

import unittest
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[2]
GITOPS = ROOT / "kubernetes" / "gitops"
REPO = "https://github.com/dipjyotimetia/distributed-systems.git"


def load_all(directory):
    docs = []
    for path in sorted(directory.glob("*.yaml")):
        for doc in yaml.safe_load_all(path.read_text()):
            if doc:
                docs.append((path, doc))
    return docs


class GitopsManifestTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.apps = [
            (p, d)
            for sub in ("apps", "optional", "bootstrap")
            for p, d in load_all(GITOPS / sub)
            if d["kind"] == "Application"
        ]
        cls.projects = {d["metadata"]["name"]: d for _, d in load_all(GITOPS / "projects") if d["kind"] == "AppProject"}

    def test_applications_point_at_this_repo_and_existing_paths(self):
        self.assertGreaterEqual(len(self.apps), 7)
        for path, app in self.apps:
            with self.subTest(app=app["metadata"]["name"]):
                src = app["spec"]["source"]
                self.assertEqual(src["repoURL"], REPO)
                self.assertEqual(src["targetRevision"], "main")
                self.assertTrue((ROOT / src["path"]).is_dir(), f"{src['path']} missing")
                self.assertTrue(
                    (ROOT / src["path"] / "kustomization.yaml").exists() or src["path"].endswith("gitops/apps"),
                    f"{src['path']} has no kustomization.yaml",
                )

    def test_destinations_are_allowed_by_the_project(self):
        for path, app in self.apps:
            with self.subTest(app=app["metadata"]["name"]):
                project = self.projects[app["spec"]["project"]]
                dest = app["spec"]["destination"]
                self.assertIn(REPO, project["spec"]["sourceRepos"])
                allowed = [
                    (d.get("server") or d.get("name"), d["namespace"]) for d in project["spec"]["destinations"]
                ]
                self.assertIn((dest.get("server") or dest.get("name"), dest["namespace"]), allowed)

    def test_prod_like_app_is_manual(self):
        app = next(d for _, d in self.apps if d["metadata"]["name"] == "banking-prod-like")
        self.assertNotIn("automated", app["spec"].get("syncPolicy", {}))
        self.assertEqual(app["spec"]["project"], "banking-prod")

    def test_non_prod_apps_are_automated_with_prune(self):
        for _, app in self.apps:
            if app["spec"]["project"] != "banking":
                continue
            with self.subTest(app=app["metadata"]["name"]):
                automated = app["spec"]["syncPolicy"]["automated"]
                self.assertTrue(automated["prune"])

    def test_waves_order_observability_before_platform(self):
        waves = {
            d["metadata"]["name"]: int(d["metadata"]["annotations"]["argocd.argoproj.io/sync-wave"])
            for _, d in self.apps
            if "annotations" in d["metadata"] and "argocd.argoproj.io/sync-wave" in d["metadata"]["annotations"]
        }
        self.assertLess(waves["banking-observability"], waves["banking-full"])

    def test_env_kustomizations_reference_existing_overlays_and_waves(self):
        for env in (GITOPS / "envs").iterdir():
            with self.subTest(env=env.name):
                k = yaml.safe_load((env / "kustomization.yaml").read_text())
                for res in k["resources"]:
                    self.assertTrue((env / res).resolve().is_dir(), f"{res} missing")
                self.assertIn("../../components/sync-waves", k["components"])


    def test_prod_sync_window_blocks_manual_sync(self):
        windows = self.projects["banking-prod"]["spec"]["syncWindows"]
        for window in windows:
            if window["kind"] == "allow":
                self.assertFalse(window["manualSync"], "manualSync: true lets manual syncs bypass the window")

    def test_ignore_differences_are_respected_on_sync(self):
        for _, app in self.apps:
            if app["spec"].get("ignoreDifferences"):
                with self.subTest(app=app["metadata"]["name"]):
                    self.assertIn("RespectIgnoreDifferences=true", app["spec"]["syncPolicy"]["syncOptions"])

    def test_application_health_check_is_shipped(self):
        docs = [d for _, d in load_all(GITOPS / "bootstrap") if d["kind"] == "ConfigMap"]
        self.assertTrue(any("resource.customizations.health.argoproj.io_Application" in d["data"] for d in docs))

    def test_analysis_templates_accept_nan_and_filter_canary_pods(self):
        path = ROOT / "kubernetes" / "components" / "progressive-delivery" / "analysis-templates.yaml"
        templates = [d for d in yaml.safe_load_all(path.read_text()) if d and d["kind"] == "AnalysisTemplate"]
        self.assertEqual(len(templates), 3)
        for template in templates:
            for metric in template["spec"]["metrics"]:
                with self.subTest(template=template["metadata"]["name"]):
                    self.assertIn("isNaN(result[0])", metric["successCondition"])
                    self.assertIn("rollouts_pod_template_hash", metric["provider"]["prometheus"]["query"])


if __name__ == "__main__":
    unittest.main()
