import importlib.util
import json
import pathlib
import sys
import tempfile
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
SCRIPT_PATH = REPO_ROOT / "scripts" / "deploy_plan.py"
SPEC = importlib.util.spec_from_file_location("deploy_plan", SCRIPT_PATH)
deploy_plan = importlib.util.module_from_spec(SPEC)
assert SPEC.loader is not None
sys.modules[SPEC.name] = deploy_plan
SPEC.loader.exec_module(deploy_plan)

SHA_0 = "0" * 40
SHA_1 = "1" * 40
SHA_2 = "2" * 40
SHA_3 = "3" * 40
SHA_4 = "4" * 40


def make_state(
    *,
    frontend: str | None = None,
    backend: str | None = None,
    automation: str | None = None,
    last_full: str | None = None,
) -> dict:
    modules = {}
    for mod, sha in (("frontend", frontend), ("backend", backend), ("automation", automation)):
        if sha is not None:
            modules[mod] = {
                "deployed_sha": sha,
                "synced_sha": sha,
                "image": f"bot-brief-{mod}:{sha[:12]}",
                "source": "deploy-on-server",
            }
    return {
        "schema_version": 1,
        "last_full_sha": last_full,
        "updated_at": "2026-12-29T00:00:00Z",
        "modules": modules,
    }


def make_fetcher(mapping: dict[tuple[str, str], object]):
    calls: list[tuple[str, str]] = []

    def _fetch(base_sha: str, head_sha: str):
        calls.append((base_sha, head_sha))
        key = (base_sha, head_sha)
        if key not in mapping:
            raise AssertionError(f"Unexpected compare call: {base_sha[:8]}...{head_sha[:8]}")
        val = mapping[key]
        if isinstance(val, Exception):
            raise val
        return val

    return _fetch, calls


class DeployPlanDecisionTests(unittest.TestCase):
    def test_aborts_on_missing_or_invalid_target_sha(self):
        for bad in ("", "   ", "1234567", "g" * 40, None):
            decision = deploy_plan.plan_deployment(
                event_name="workflow_run",
                target_sha=bad,
                state=deploy_plan.empty_state(),
            )
            self.assertEqual(decision.decision, "abort")
            self.assertEqual(decision.reason, "invalid_target_sha")
            self.assertEqual(decision.backend_scope, "none")

    def test_aborts_on_invalid_manual_dispatch_target(self):
        for bad in ("", "none", "worker", "frontend,backend"):
            decision = deploy_plan.plan_deployment(
                event_name="workflow_dispatch",
                target_sha=SHA_2,
                state=make_state(frontend=SHA_1, backend=SHA_1, automation=SHA_1, last_full=SHA_1),
                deploy_target=bad,
            )
            self.assertEqual(decision.decision, "abort")
            self.assertEqual(decision.reason, "invalid_dispatch_target")

    def test_aborts_on_unsupported_event_name(self):
        decision = deploy_plan.plan_deployment(
            event_name="schedule",
            target_sha=SHA_2,
            state=deploy_plan.empty_state(),
        )
        self.assertEqual(decision.decision, "abort")
        self.assertEqual(decision.reason, "unsupported_event")

    def test_initial_deploy_runs_all_modules_without_compare(self):
        decision = deploy_plan.plan_deployment(
            event_name="workflow_run",
            target_sha=SHA_1,
            state=deploy_plan.empty_state(),
            compare_fetcher=None,
        )
        self.assertEqual(decision.decision, "deploy")
        self.assertEqual(decision.reason, "initial_deploy")
        self.assertTrue(decision.frontend)
        self.assertTrue(decision.backend)
        self.assertTrue(decision.automation)
        self.assertEqual(decision.backend_scope, "all")
        self.assertEqual(decision.sync_unaffected_modules, ())

    def test_duplicate_auto_deploy_skips_cleanly(self):
        state = make_state(frontend=SHA_2, backend=SHA_2, automation=SHA_2, last_full=SHA_2)
        fetcher, calls = make_fetcher({})
        decision = deploy_plan.plan_deployment(
            event_name="workflow_run",
            target_sha=SHA_2,
            state=state,
            compare_fetcher=fetcher,
        )
        self.assertEqual(decision.decision, "skip")
        self.assertEqual(decision.reason, "already_deployed")
        self.assertFalse(decision.frontend)
        self.assertEqual(decision.backend_scope, "none")
        self.assertEqual(calls, [])

    def test_old_commit_finishing_late_is_skipped(self):
        state = make_state(frontend=SHA_3, backend=SHA_3, automation=SHA_3, last_full=SHA_3)
        fetcher, _ = make_fetcher({
            (SHA_3, SHA_2): deploy_plan.CompareResult(status="behind", behind_by=1),
        })
        decision = deploy_plan.plan_deployment(
            event_name="workflow_run",
            target_sha=SHA_2,
            state=state,
            compare_fetcher=fetcher,
        )
        self.assertEqual(decision.decision, "skip")
        self.assertEqual(decision.reason, "target_behind_deployed")
        self.assertFalse(decision.frontend)
        self.assertFalse(decision.backend)
        self.assertFalse(decision.automation)
        self.assertEqual(decision.backend_scope, "none")

    def test_diverged_lineage_aborts_deployment(self):
        state = make_state(frontend=SHA_2, backend=SHA_2, automation=SHA_2, last_full=SHA_2)
        fetcher, _ = make_fetcher({
            (SHA_2, SHA_3): deploy_plan.CompareResult(status="diverged", ahead_by=1, behind_by=1),
        })
        decision = deploy_plan.plan_deployment(
            event_name="workflow_run",
            target_sha=SHA_3,
            state=state,
            compare_fetcher=fetcher,
        )
        self.assertEqual(decision.decision, "abort")
        self.assertEqual(decision.reason, "ambiguous_lineage_diverged")

    def test_compare_api_failure_aborts_instead_of_single_commit_fallback(self):
        state = make_state(frontend=SHA_1, backend=SHA_1, automation=SHA_1, last_full=SHA_1)
        fetcher, _ = make_fetcher({
            (SHA_1, SHA_3): deploy_plan.DeployPlanError("HTTP 502 Bad Gateway"),
        })
        decision = deploy_plan.plan_deployment(
            event_name="workflow_run",
            target_sha=SHA_3,
            state=state,
            compare_fetcher=fetcher,
        )
        self.assertEqual(decision.decision, "abort")
        self.assertEqual(decision.reason, "compare_failed")

    def test_compare_300_files_limit_triggers_conservative_full_deploy(self):
        raw_files = [{"filename": f"docs/file_{i}.md"} for i in range(300)]
        parsed = deploy_plan.parse_compare_payload({
            "status": "ahead",
            "ahead_by": 12,
            "total_commits": 12,
            "files": raw_files,
        })
        self.assertTrue(parsed.truncated)

        state = make_state(frontend=SHA_1, backend=SHA_1, automation=SHA_1, last_full=SHA_1)
        fetcher, calls = make_fetcher({(SHA_1, SHA_2): parsed})
        decision = deploy_plan.plan_deployment(
            event_name="workflow_run",
            target_sha=SHA_2,
            state=state,
            compare_fetcher=fetcher,
        )
        self.assertEqual(decision.decision, "deploy")
        self.assertEqual(decision.reason, "compare_truncated_conservative_all")
        self.assertTrue(decision.frontend)
        self.assertTrue(decision.backend)
        self.assertTrue(decision.automation)
        self.assertEqual(decision.backend_scope, "all")
        # 共享同一基线时只查一次 Compare API
        self.assertEqual(len(calls), 1)

    def test_missing_files_array_on_ahead_triggers_conservative_full_deploy(self):
        parsed = deploy_plan.parse_compare_payload({
            "status": "ahead",
            "ahead_by": 5,
            "total_commits": 5,
        })
        self.assertTrue(parsed.truncated)
        state = make_state(frontend=SHA_1, backend=SHA_1, automation=SHA_1, last_full=SHA_1)
        fetcher, _ = make_fetcher({(SHA_1, SHA_2): parsed})
        decision = deploy_plan.plan_deployment(
            event_name="workflow_run",
            target_sha=SHA_2,
            state=state,
            compare_fetcher=fetcher,
        )
        self.assertEqual(decision.decision, "deploy")
        self.assertEqual(decision.reason, "compare_truncated_conservative_all")
        self.assertEqual(decision.backend_scope, "all")

    def test_cross_directory_rename_triggers_both_old_and_new_modules(self):
        parsed = deploy_plan.parse_compare_payload({
            "status": "ahead",
            "ahead_by": 1,
            "total_commits": 1,
            "files": [
                {
                    "status": "renamed",
                    "previous_filename": "frontend/src/shared.json",
                    "filename": "backend/src/main/resources/shared.json",
                }
            ],
        })
        self.assertIn("frontend/src/shared.json", parsed.files)
        self.assertIn("backend/src/main/resources/shared.json", parsed.files)
        self.assertFalse(parsed.truncated)

        state = make_state(frontend=SHA_1, backend=SHA_1, automation=SHA_1, last_full=SHA_1)
        fetcher, _ = make_fetcher({(SHA_1, SHA_2): parsed})
        decision = deploy_plan.plan_deployment(
            event_name="workflow_run",
            target_sha=SHA_2,
            state=state,
            compare_fetcher=fetcher,
        )
        self.assertEqual(decision.decision, "deploy")
        self.assertTrue(decision.frontend)
        self.assertTrue(decision.backend)
        self.assertFalse(decision.automation)
        self.assertEqual(decision.backend_scope, "backend")
        self.assertEqual(decision.sync_unaffected_modules, ("automation",))

    def test_multi_commit_frontend_only_keeps_backend_and_automation_untouched(self):
        state = make_state(frontend=SHA_1, backend=SHA_1, automation=SHA_1, last_full=SHA_1)
        fetcher, _ = make_fetcher({
            (SHA_1, SHA_3): deploy_plan.CompareResult(
                status="ahead",
                ahead_by=3,
                files=("frontend/src/pages/Dashboard.tsx", "docs/PROJECT_STATE.md"),
            ),
        })
        decision = deploy_plan.plan_deployment(
            event_name="workflow_run",
            target_sha=SHA_3,
            state=state,
            compare_fetcher=fetcher,
        )
        self.assertEqual(decision.decision, "deploy")
        self.assertEqual(decision.reason, "diff_matched")
        self.assertTrue(decision.frontend)
        self.assertFalse(decision.backend)
        self.assertFalse(decision.automation)
        self.assertEqual(decision.backend_scope, "none")
        self.assertEqual(decision.sync_unaffected_modules, ("backend", "automation"))

    def test_deploy_plan_script_self_change_triggers_all_modules(self):
        state = make_state(frontend=SHA_1, backend=SHA_1, automation=SHA_1, last_full=SHA_1)
        fetcher, _ = make_fetcher({
            (SHA_1, SHA_2): deploy_plan.CompareResult(
                status="ahead",
                ahead_by=1,
                files=("scripts/deploy_plan.py",),
            ),
        })
        decision = deploy_plan.plan_deployment(
            event_name="workflow_run",
            target_sha=SHA_2,
            state=state,
            compare_fetcher=fetcher,
        )
        self.assertEqual(decision.decision, "deploy")
        self.assertTrue(decision.frontend)
        self.assertTrue(decision.backend)
        self.assertTrue(decision.automation)
        self.assertEqual(decision.backend_scope, "all")

    def test_docs_only_commit_is_noop_and_syncs_all_modules(self):
        state = make_state(frontend=SHA_1, backend=SHA_1, automation=SHA_1, last_full=SHA_1)
        fetcher, _ = make_fetcher({
            (SHA_1, SHA_2): deploy_plan.CompareResult(
                status="ahead",
                ahead_by=1,
                files=("docs/PROJECT_STATE.md", "CLAUDE.md"),
            ),
        })
        decision = deploy_plan.plan_deployment(
            event_name="workflow_run",
            target_sha=SHA_2,
            state=state,
            compare_fetcher=fetcher,
        )
        self.assertEqual(decision.decision, "noop")
        self.assertEqual(decision.reason, "no_deployable_changes")
        self.assertFalse(decision.frontend)
        self.assertFalse(decision.backend)
        self.assertFalse(decision.automation)
        self.assertEqual(decision.backend_scope, "none")
        self.assertEqual(decision.sync_unaffected_modules, ("frontend", "backend", "automation"))

    def test_partial_failure_recovery_on_rerun_skips_already_succeeded_frontend(self):
        # 上一次 SHA_2 同时改了前后端：前端成功并记录到 SHA_2，后端失败留在 SHA_1
        state = make_state(frontend=SHA_2, backend=SHA_1, automation=SHA_1, last_full=SHA_1)
        fetcher, _ = make_fetcher({
            (SHA_1, SHA_2): deploy_plan.CompareResult(
                status="ahead",
                ahead_by=1,
                files=("frontend/src/App.tsx", "backend/src/main/java/App.java"),
            ),
        })
        decision = deploy_plan.plan_deployment(
            event_name="workflow_run",
            target_sha=SHA_2,
            state=state,
            compare_fetcher=fetcher,
        )
        self.assertEqual(decision.decision, "deploy")
        self.assertFalse(decision.frontend)
        self.assertTrue(decision.backend)
        self.assertFalse(decision.automation)
        self.assertEqual(decision.backend_scope, "backend")
        self.assertEqual(decision.sync_unaffected_modules, ("automation",))

    def test_partial_failure_followed_by_new_fix_commit_picks_up_missed_backend(self):
        # SHA_2 前端成功、后端失败；随后 SHA_3 仅补了 docs，后端仍必须看到 SHA_1...SHA_3 里的后端改动
        state = make_state(frontend=SHA_2, backend=SHA_1, automation=SHA_1, last_full=SHA_1)
        fetcher, _ = make_fetcher({
            (SHA_2, SHA_3): deploy_plan.CompareResult(
                status="ahead",
                ahead_by=1,
                files=("docs/fix-note.md",),
            ),
            (SHA_1, SHA_3): deploy_plan.CompareResult(
                status="ahead",
                ahead_by=2,
                files=("frontend/src/App.tsx", "backend/src/main/java/App.java", "docs/fix-note.md"),
            ),
        })
        decision = deploy_plan.plan_deployment(
            event_name="workflow_run",
            target_sha=SHA_3,
            state=state,
            compare_fetcher=fetcher,
        )
        self.assertEqual(decision.decision, "deploy")
        self.assertFalse(decision.frontend)
        self.assertTrue(decision.backend)
        self.assertFalse(decision.automation)
        self.assertEqual(decision.backend_scope, "backend")
        self.assertEqual(decision.sync_unaffected_modules, ("frontend", "automation"))

    def test_manual_single_module_dispatch_allows_rollback_and_never_syncs_other_modules(self):
        state = make_state(frontend=SHA_3, backend=SHA_3, automation=SHA_3, last_full=SHA_3)
        decision = deploy_plan.plan_deployment(
            event_name="workflow_dispatch",
            target_sha=SHA_1,
            state=state,
            deploy_target="frontend",
            compare_fetcher=None,
        )
        self.assertEqual(decision.decision, "deploy")
        self.assertEqual(decision.reason, "manual_dispatch")
        self.assertTrue(decision.frontend)
        self.assertFalse(decision.backend)
        self.assertFalse(decision.automation)
        self.assertEqual(decision.backend_scope, "none")
        self.assertEqual(decision.sync_unaffected_modules, ())

    def test_missing_module_record_after_partial_initial_deploy_still_deploys_missing_modules(self):
        state = make_state(frontend=SHA_1, backend=None, automation=None, last_full=None)
        fetcher, _ = make_fetcher({})
        decision = deploy_plan.plan_deployment(
            event_name="workflow_run",
            target_sha=SHA_1,
            state=state,
            compare_fetcher=fetcher,
        )
        self.assertEqual(decision.decision, "deploy")
        self.assertFalse(decision.frontend)
        self.assertTrue(decision.backend)
        self.assertTrue(decision.automation)
        self.assertEqual(decision.backend_scope, "all")


class DeployStatePersistenceTests(unittest.TestCase):
    def test_migrates_legacy_last_deployed_sha_and_preserves_untouched_modules_on_partial_record(self):
        with tempfile.TemporaryDirectory() as tmp:
            deploy_dir = pathlib.Path(tmp)
            legacy_file = deploy_dir / ".last-deployed-sha"
            state_file = deploy_dir / ".deploy-state.json"
            legacy_file.write_text(f"{SHA_1}\n", encoding="utf-8")

            # 前端先成功落盘，后端随后失败未落盘
            rc = deploy_plan.main([
                "record",
                "--deploy-dir", str(deploy_dir),
                "--modules", "frontend",
                "--target-sha", SHA_2,
                "--frontend-image", f"bot-brief-frontend:{SHA_2[:12]}",
            ])
            self.assertEqual(rc, 0)

            loaded = deploy_plan.load_deploy_state(state_file, legacy_file)
            self.assertEqual(loaded["modules"]["frontend"]["deployed_sha"], SHA_2)
            self.assertEqual(loaded["modules"]["frontend"]["synced_sha"], SHA_2)
            self.assertEqual(loaded["modules"]["frontend"]["image"], f"bot-brief-frontend:{SHA_2[:12]}")
            # 后端与自动化保留从旧 .last-deployed-sha 迁移来的 SHA_1
            self.assertEqual(loaded["modules"]["backend"]["deployed_sha"], SHA_1)
            self.assertEqual(loaded["modules"]["backend"]["synced_sha"], SHA_1)
            self.assertEqual(loaded["modules"]["automation"]["deployed_sha"], SHA_1)
            self.assertEqual(loaded["modules"]["automation"]["synced_sha"], SHA_1)
            # 兼容文件未被错误推进
            self.assertEqual(legacy_file.read_text(encoding="utf-8").strip(), SHA_1)

    def test_manual_single_module_finalize_does_not_advance_other_modules_or_legacy_sha(self):
        with tempfile.TemporaryDirectory() as tmp:
            deploy_dir = pathlib.Path(tmp)
            legacy_file = deploy_dir / ".last-deployed-sha"
            state_file = deploy_dir / ".deploy-state.json"
            legacy_file.write_text(f"{SHA_1}\n", encoding="utf-8")

            self.assertEqual(
                deploy_plan.main([
                    "record",
                    "--deploy-dir", str(deploy_dir),
                    "--modules", "backend",
                    "--target-sha", SHA_2,
                    "--backend-image", f"bot-brief-backend:{SHA_2[:12]}",
                ]),
                0,
            )
            self.assertEqual(
                deploy_plan.main([
                    "finalize",
                    "--deploy-dir", str(deploy_dir),
                    "--target-sha", SHA_2,
                    "--sync-unaffected", "",
                ]),
                0,
            )

            loaded = deploy_plan.load_deploy_state(state_file, legacy_file)
            self.assertEqual(loaded["modules"]["backend"]["deployed_sha"], SHA_2)
            self.assertEqual(loaded["modules"]["frontend"]["synced_sha"], SHA_1)
            self.assertEqual(loaded["modules"]["automation"]["synced_sha"], SHA_1)
            self.assertEqual(loaded["last_full_sha"], SHA_1)
            self.assertEqual(legacy_file.read_text(encoding="utf-8").strip(), SHA_1)

    def test_auto_frontend_only_finalize_advances_synced_sha_without_overwriting_deployed_image(self):
        with tempfile.TemporaryDirectory() as tmp:
            deploy_dir = pathlib.Path(tmp)
            legacy_file = deploy_dir / ".last-deployed-sha"
            state_file = deploy_dir / ".deploy-state.json"
            initial = make_state(frontend=SHA_1, backend=SHA_1, automation=SHA_1, last_full=SHA_1)
            deploy_plan.save_deploy_state(state_file, initial)
            legacy_file.write_text(f"{SHA_1}\n", encoding="utf-8")

            self.assertEqual(
                deploy_plan.main([
                    "record",
                    "--deploy-dir", str(deploy_dir),
                    "--modules", "frontend",
                    "--target-sha", SHA_2,
                    "--frontend-image", f"bot-brief-frontend:{SHA_2[:12]}",
                ]),
                0,
            )
            self.assertEqual(
                deploy_plan.main([
                    "finalize",
                    "--deploy-dir", str(deploy_dir),
                    "--target-sha", SHA_2,
                    "--sync-unaffected", "backend,automation",
                ]),
                0,
            )

            loaded = deploy_plan.load_deploy_state(state_file, legacy_file)
            self.assertEqual(loaded["modules"]["frontend"]["deployed_sha"], SHA_2)
            self.assertEqual(loaded["modules"]["frontend"]["image"], f"bot-brief-frontend:{SHA_2[:12]}")
            # 后端实际运行镜像仍是 SHA_1，但 synced_sha 已对齐到 SHA_2
            self.assertEqual(loaded["modules"]["backend"]["deployed_sha"], SHA_1)
            self.assertEqual(loaded["modules"]["backend"]["image"], f"bot-brief-backend:{SHA_1[:12]}")
            self.assertEqual(loaded["modules"]["backend"]["synced_sha"], SHA_2)
            self.assertEqual(loaded["last_full_sha"], SHA_2)
            self.assertEqual(legacy_file.read_text(encoding="utf-8").strip(), SHA_2)

    def test_corrupted_state_file_aborts_cli_plan(self):
        with tempfile.TemporaryDirectory() as tmp:
            deploy_dir = pathlib.Path(tmp)
            (deploy_dir / ".deploy-state.json").write_text("{not-json", encoding="utf-8")
            rc = deploy_plan.main([
                "plan",
                "--deploy-dir", str(deploy_dir),
                "--event-name", "workflow_run",
                "--target-sha", SHA_2,
            ])
            self.assertNotEqual(rc, 0)

    def test_cli_plan_writes_github_output_on_manual_dispatch(self):
        with tempfile.TemporaryDirectory() as tmp:
            deploy_dir = pathlib.Path(tmp)
            gh_out = deploy_dir / "github_output.txt"
            rc = deploy_plan.main([
                "plan",
                "--deploy-dir", str(deploy_dir),
                "--event-name", "workflow_dispatch",
                "--target-sha", SHA_2,
                "--deploy-target", "automation",
                "--github-output", str(gh_out),
            ])
            self.assertEqual(rc, 0)
            kv = dict(
                line.split("=", 1)
                for line in gh_out.read_text(encoding="utf-8").splitlines()
                if "=" in line
            )
            self.assertEqual(kv["decision"], "deploy")
            self.assertEqual(kv["frontend"], "false")
            self.assertEqual(kv["backend"], "false")
            self.assertEqual(kv["automation"], "true")
            self.assertEqual(kv["backend_scope"], "automation")
            self.assertEqual(kv["sync_unaffected_modules"], "")


class HealthResponseEvaluationTests(unittest.TestCase):
    """验证部署期 /api/health 分级检查：关键依赖失败阻断发布，非关键降级告警不误回滚。"""

    def _healthy_payload(self):
        return {
            "status": "UP",
            "criticalOk": True,
            "degradedReasons": [],
            "checks": {
                "database": {"ok": True},
                "jwt": {"ok": True},
                "ingestToken": {"configured": True},
                "mail": {"configured": True},
                "pushChannelEncryption": {"ok": True},
                "poller": {"ok": True, "processAlive": True, "loopHealthy": True, "stalled": False},
            },
        }

    def test_fully_healthy_payload_passes_without_warnings(self):
        ok, errors, warnings = deploy_plan.evaluate_health_response(
            self._healthy_payload(), deploy_scope="all", require_push_encryption=True
        )
        self.assertTrue(ok)
        self.assertEqual(errors, [])
        self.assertEqual(warnings, [])

    def test_down_or_missing_critical_checks_fail_deployment(self):
        for mutate in (
            lambda p: p.update({"status": "DOWN"}),
            lambda p: p["checks"]["database"].update({"ok": False}),
            lambda p: p["checks"]["jwt"].update({"ok": False}),
            lambda p: p["checks"]["ingestToken"].update({"configured": False}),
        ):
            payload = self._healthy_payload()
            mutate(payload)
            ok, errors, _ = deploy_plan.evaluate_health_response(
                payload, deploy_scope="backend", require_push_encryption=False
            )
            self.assertFalse(ok)
            self.assertTrue(len(errors) >= 1)

    def test_push_encryption_enforced_only_when_configured_in_env(self):
        payload = self._healthy_payload()
        payload["status"] = "DEGRADED"
        payload["degradedReasons"] = ["push_encryption_missing"]
        payload["checks"]["pushChannelEncryption"]["ok"] = False

        ok_optional, errs_opt, warns_opt = deploy_plan.evaluate_health_response(
            payload, deploy_scope="backend", require_push_encryption=False
        )
        self.assertTrue(ok_optional)
        self.assertEqual(errs_opt, [])
        self.assertTrue(any("pushChannelEncryption" in w for w in warns_opt))

        ok_required, errs_req, _ = deploy_plan.evaluate_health_response(
            payload, deploy_scope="backend", require_push_encryption=True
        )
        self.assertFalse(ok_required)
        self.assertTrue(any("pushChannelEncryption" in e for e in errs_req))

    def test_non_critical_poller_stall_or_mail_missing_warns_without_rollback(self):
        payload = self._healthy_payload()
        payload["status"] = "DEGRADED"
        payload["degradedReasons"] = ["poller_loop_stalled"]
        payload["checks"]["mail"]["configured"] = False
        payload["checks"]["poller"].update({
            "ok": False,
            "stalled": True,
            "lastLoopOk": "2026-12-29T10:00:00",
            "lastError": "daily_report:Timeout",
        })

        ok, errors, warnings = deploy_plan.evaluate_health_response(
            payload, deploy_scope="backend", require_push_encryption=False
        )
        self.assertTrue(ok)
        self.assertEqual(errors, [])
        self.assertTrue(any("stalled" in w for w in warnings))
        self.assertTrue(any("mail" in w for w in warnings))


class DeployWorkflowContractTests(unittest.TestCase):
    """守护工作流与发布脚本关键门禁，防止后续回归重新引入空 scope 放行或漏配触发路径。"""

    def test_deploy_on_server_forbids_not_cancelled_and_guards_backend_scope(self):
        text = (REPO_ROOT / ".github" / "workflows" / "deploy-on-server.yml").read_text(encoding="utf-8")
        self.assertNotIn("!cancelled()", text)
        self.assertIn("scripts/deploy_plan.py", text)
        self.assertIn("steps.targets.outputs.decision == 'deploy'", text)
        self.assertIn("steps.targets.outputs.backend_scope == 'all'", text)
        self.assertIn("steps.targets.outputs.backend_scope == 'backend'", text)
        self.assertIn("steps.targets.outputs.backend_scope == 'automation'", text)
        self.assertIn("REQUIRE_EXPLICIT_SCOPE: 'true'", text)

    def test_market_data_tests_tracks_deploy_plan_script(self):
        text = (REPO_ROOT / ".github" / "workflows" / "market-data-tests.yml").read_text(encoding="utf-8")
        self.assertIn("scripts/deploy_plan.py", text)

    def test_release_backend_rejects_empty_scope_in_ci(self):
        text = (REPO_ROOT / "scripts" / "release-backend.sh").read_text(encoding="utf-8")
        self.assertIn("REQUIRE_EXPLICIT_SCOPE", text)
        self.assertIn("DEPLOY_SCOPE must be explicitly set", text)


class CompareFetcherResilienceTests(unittest.TestCase):
    """核验 GitHub Compare API 启用 gzip 解压与断流重试（修复腾讯云大响应 IncompleteRead）。"""

    def test_compare_fetcher_decompresses_gzip_and_retries_incomplete_read(self):
        import gzip
        import http.client
        from unittest import mock

        payload = {
            "status": "ahead",
            "ahead_by": 2,
            "behind_by": 0,
            "total_commits": 2,
            "files": [{"filename": "frontend/src/App.tsx"}],
        }
        gz_bytes = gzip.compress(json.dumps(payload).encode("utf-8"))

        class FakeResp:
            def __init__(self, body: bytes):
                self._body = body
                self.headers = {"Content-Encoding": "gzip"}

            def read(self):
                return self._body

            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

        seen_headers = []
        calls = {"n": 0}

        def fake_urlopen(req, timeout=30):
            calls["n"] += 1
            seen_headers.append(dict(req.header_items()))
            if calls["n"] == 1:
                raise http.client.IncompleteRead(b"partial", 1024)
            return FakeResp(gz_bytes)

        with mock.patch.object(deploy_plan.urllib.request, "urlopen", side_effect=fake_urlopen):
            fetcher = deploy_plan.build_github_compare_fetcher(
                "owner/repo", "tok", timeout=10, max_attempts=3, retry_delay=0
            )
            res = fetcher(SHA_1, SHA_2)

        self.assertEqual(calls["n"], 2)
        self.assertEqual(res.status, "ahead")
        self.assertEqual(res.files, ("frontend/src/App.tsx",))
        self.assertEqual(seen_headers[0].get("Accept-encoding"), "gzip")

    def test_compare_fetcher_does_not_retry_4xx(self):
        import io
        import urllib.error
        from unittest import mock

        calls = {"n": 0}

        def fake_urlopen(req, timeout=30):
            calls["n"] += 1
            raise urllib.error.HTTPError(
                req.full_url, 404, "Not Found", {}, io.BytesIO(b"not found")
            )

        with mock.patch.object(deploy_plan.urllib.request, "urlopen", side_effect=fake_urlopen):
            fetcher = deploy_plan.build_github_compare_fetcher(
                "owner/repo", "tok", timeout=10, max_attempts=3, retry_delay=0
            )
            with self.assertRaises(deploy_plan.DeployPlanError):
                fetcher(SHA_1, SHA_2)

        self.assertEqual(calls["n"], 1)


if __name__ == "__main__":
    unittest.main()
