#!/usr/bin/env python3
"""BriefMind / Bot-Brief 自动部署规划、版本先后校验与分模块状态记录工具。

职责：
1. plan     - 在不修改线上容器的前提下，依据事件类型、目标提交 SHA、历史分模块部署状态
              和 GitHub Compare API 计算安全发布决策（deploy / skip / noop / abort）。
2. record   - 某个模块真实部署成功后，立即以原子写方式记录该模块实际运行 SHA 与镜像。
3. finalize - 全部计划模块成功完成后，推进本次确认未受影响模块的 synced_sha，
              并仅在三端全部对齐到 target_sha 时同步推进兼容文件 .last-deployed-sha。
4. inspect  - 输出当前服务器已记录的三端真实部署状态摘要。

所有核心判定逻辑为纯函数 / 可注入 CompareFetcher，支持离线单测覆盖全部异常分支。
"""

from __future__ import annotations

import argparse
import gzip
import http.client
import json
import os
import pathlib
import re
import sys
import tempfile
import time
import urllib.error
import urllib.request
from dataclasses import dataclass, field
from datetime import datetime, timezone
from typing import Any, Callable, Mapping, Sequence

MODULES: tuple[str, ...] = ("frontend", "backend", "automation")
VALID_DISPATCH_TARGETS: tuple[str, ...] = ("frontend", "backend", "automation", "all")
VALID_BACKEND_SCOPES: tuple[str, ...] = ("all", "backend", "automation", "none")

SHA40_RE = re.compile(r"^[0-9a-f]{40}$")
COMPARE_FILES_LIMIT = 300

SHARED_TRIGGER_PATHS: tuple[str, ...] = (
    "docker-compose.yml",
    "scripts/checkout-via-proxy.sh",
    "scripts/deploy_plan.py",
    ".github/workflows/deploy-on-server.yml",
)

MODULE_TRIGGER_PREFIXES: dict[str, tuple[str, ...]] = {
    "frontend": ("frontend", "scripts/release-frontend.sh", *SHARED_TRIGGER_PATHS),
    "backend": ("backend", "scripts/release-backend.sh", *SHARED_TRIGGER_PATHS),
    "automation": ("automation", "scripts/release-backend.sh", *SHARED_TRIGGER_PATHS),
}


class DeployPlanError(Exception):
    """部署前置校验失败或状态异常时抛出（调用方应中止自动部署）。"""


@dataclass(frozen=True)
class CompareResult:
    """GitHub Compare API 归一化结果。"""

    status: str  # "ahead" | "behind" | "identical" | "diverged" | ...
    ahead_by: int = 0
    behind_by: int = 0
    total_commits: int = 0
    files: tuple[str, ...] = ()
    truncated: bool = False


@dataclass(frozen=True)
class DeployDecision:
    """发布计划输出契约（对应 GitHub Actions step outputs）。"""

    decision: str  # "deploy" | "skip" | "noop" | "abort"
    reason: str
    target_sha: str
    frontend: bool = False
    backend: bool = False
    automation: bool = False
    backend_scope: str = "none"
    sync_unaffected_modules: tuple[str, ...] = ()
    details: tuple[str, ...] = field(default_factory=tuple)

    def to_github_outputs(self) -> dict[str, str]:
        return {
            "decision": self.decision,
            "reason": self.reason,
            "target_sha": self.target_sha,
            "frontend": "true" if self.frontend else "false",
            "backend": "true" if self.backend else "false",
            "automation": "true" if self.automation else "false",
            "backend_scope": self.backend_scope,
            "sync_unaffected_modules": ",".join(self.sync_unaffected_modules),
        }


CompareFetcher = Callable[[str, str], CompareResult]


def utc_now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def normalize_sha(raw: str | None) -> str | None:
    if raw is None:
        return None
    cleaned = raw.strip().lower()
    if not cleaned:
        return None
    if not SHA40_RE.match(cleaned):
        return None
    return cleaned


def compute_backend_scope(backend: bool, automation: bool) -> str:
    if backend and automation:
        return "all"
    if backend:
        return "backend"
    if automation:
        return "automation"
    return "none"


def path_matches_prefix(path: str, prefix: str) -> bool:
    norm_path = path.strip().lstrip("./")
    norm_prefix = prefix.strip().lstrip("./").rstrip("/")
    if not norm_path or not norm_prefix:
        return False
    return norm_path == norm_prefix or norm_path.startswith(norm_prefix + "/")


def extract_changed_paths(payload: Mapping[str, Any]) -> tuple[tuple[str, ...], bool]:
    """从 GitHub Compare API 响应提取完整路径列表（含跨目录重命名的原路径）与截断标记。"""
    raw_files = payload.get("files")
    if raw_files is None:
        # status=ahead 但缺少 files 字段时，视为差异不完整（保守全量）
        return (), True
    if not isinstance(raw_files, list):
        return (), True

    paths: list[str] = []
    seen: set[str] = set()
    for item in raw_files:
        if not isinstance(item, Mapping):
            continue
        for key in ("filename", "previous_filename"):
            value = item.get(key)
            if isinstance(value, str) and value.strip():
                p = value.strip()
                if p not in seen:
                    seen.add(p)
                    paths.append(p)

    # GitHub REST Compare API 最多返回 300 个文件；命中上限即无法确保差异完整
    truncated = bool(payload.get("truncated")) or len(raw_files) >= COMPARE_FILES_LIMIT
    return tuple(paths), truncated


def parse_compare_payload(payload: Mapping[str, Any]) -> CompareResult:
    status = str(payload.get("status") or "").strip().lower()
    ahead_by = int(payload.get("ahead_by") or 0)
    behind_by = int(payload.get("behind_by") or 0)
    total_commits = int(payload.get("total_commits") or 0)
    files, truncated = extract_changed_paths(payload)
    if status == "identical":
        # 相同提交无差异，不视作截断
        truncated = False
    return CompareResult(
        status=status,
        ahead_by=ahead_by,
        behind_by=behind_by,
        total_commits=total_commits,
        files=files,
        truncated=truncated,
    )


def build_github_compare_fetcher(
    repo: str,
    token: str,
    timeout: int = 30,
    *,
    max_attempts: int = 3,
    retry_delay: float = 1.5,
) -> CompareFetcher:
    if not repo or "/" not in repo:
        raise DeployPlanError(f"Invalid GITHUB_REPOSITORY: {repo!r}")
    if not token or not token.strip():
        raise DeployPlanError("GITHUB_TOKEN is required to compare commits via GitHub API")

    attempts = max(1, int(max_attempts))

    def _fetch(base_sha: str, head_sha: str) -> CompareResult:
        url = f"https://api.github.com/repos/{repo}/compare/{base_sha}...{head_sha}"
        last_exc: Exception | None = None
        for attempt in range(1, attempts + 1):
            req = urllib.request.Request(
                url,
                headers={
                    "Accept": "application/vnd.github+json",
                    "Accept-Encoding": "gzip",
                    "Connection": "close",
                    "Authorization": f"Bearer {token.strip()}",
                    "User-Agent": "bot-brief-deploy-plan",
                },
            )
            try:
                with urllib.request.urlopen(req, timeout=timeout) as resp:
                    raw = resp.read()
                    encoding = (resp.headers.get("Content-Encoding") or "").lower()
                    if encoding == "gzip":
                        raw = gzip.decompress(raw)
                    payload = json.loads(raw.decode("utf-8"))
                if not isinstance(payload, dict):
                    raise DeployPlanError(
                        f"Unexpected Compare API JSON payload type: {type(payload).__name__}"
                    )
                return parse_compare_payload(payload)
            except urllib.error.HTTPError as exc:
                body = ""
                try:
                    raw_err = exc.read(300)
                    if (exc.headers.get("Content-Encoding") or "").lower() == "gzip":
                        raw_err = gzip.decompress(raw_err)
                    body = raw_err.decode("utf-8", errors="replace").strip()
                except Exception:
                    pass
                # 4xx（鉴权/404/参数错误）直接失败不重试；仅 5xx 临时故障重试
                if exc.code < 500 or attempt >= attempts:
                    raise DeployPlanError(
                        f"GitHub Compare API HTTP {exc.code} for {base_sha[:12]}...{head_sha[:12]}: {body}"
                    ) from exc
                last_exc = exc
            except DeployPlanError:
                raise
            except (
                http.client.IncompleteRead,
                http.client.HTTPException,
                urllib.error.URLError,
                TimeoutError,
                OSError,
                json.JSONDecodeError,
            ) as exc:
                last_exc = exc
                if attempt >= attempts:
                    raise DeployPlanError(
                        f"GitHub Compare API failed for {base_sha[:12]}...{head_sha[:12]}: {exc}"
                    ) from exc
            except Exception as exc:
                raise DeployPlanError(
                    f"GitHub Compare API failed for {base_sha[:12]}...{head_sha[:12]}: {exc}"
                ) from exc

            if retry_delay > 0:
                time.sleep(retry_delay * attempt)

        raise DeployPlanError(
            f"GitHub Compare API failed for {base_sha[:12]}...{head_sha[:12]}: {last_exc}"
        )

    return _fetch


def empty_state() -> dict[str, Any]:
    return {
        "schema_version": 1,
        "last_full_sha": None,
        "updated_at": None,
        "modules": {},
    }


def load_deploy_state(
    state_path: pathlib.Path,
    legacy_sha_path: pathlib.Path,
) -> dict[str, Any]:
    """读取分模块部署状态；若尚未迁移则平滑兼容旧 .last-deployed-sha。

    状态文件或旧 SHA 文件存在但格式损坏时直接抛出 DeployPlanError，拒绝盲目当作首次发布。
    """
    if state_path.exists():
        try:
            raw = json.loads(state_path.read_text(encoding="utf-8"))
        except Exception as exc:
            raise DeployPlanError(f"Corrupted deploy state file {state_path}: {exc}") from exc
        if not isinstance(raw, dict):
            raise DeployPlanError(f"Invalid deploy state format in {state_path}: root must be object")
        modules_raw = raw.get("modules")
        if modules_raw is None:
            modules_raw = {}
        if not isinstance(modules_raw, dict):
            raise DeployPlanError(f"Invalid modules map in {state_path}")
        state: dict[str, Any] = {
            "schema_version": int(raw.get("schema_version") or 1),
            "last_full_sha": None,
            "updated_at": raw.get("updated_at"),
            "modules": {},
        }
        raw_full = raw.get("last_full_sha")
        if raw_full is not None and str(raw_full).strip():
            norm_full = normalize_sha(str(raw_full))
            if not norm_full:
                raise DeployPlanError(f"Invalid last_full_sha in {state_path}: {raw_full!r}")
            state["last_full_sha"] = norm_full

        for mod in MODULES:
            entry = modules_raw.get(mod)
            if entry is None:
                continue
            if not isinstance(entry, dict):
                raise DeployPlanError(f"Invalid module entry {mod!r} in {state_path}")
            norm_entry = dict(entry)
            for sha_key in ("deployed_sha", "synced_sha"):
                val = entry.get(sha_key)
                if val is not None and str(val).strip():
                    norm_val = normalize_sha(str(val))
                    if not norm_val:
                        raise DeployPlanError(f"Invalid {mod}.{sha_key} in {state_path}: {val!r}")
                    norm_entry[sha_key] = norm_val
                else:
                    norm_entry[sha_key] = None
            state["modules"][mod] = norm_entry
        return state

    state = empty_state()
    if legacy_sha_path.exists():
        legacy_text = legacy_sha_path.read_text(encoding="utf-8").strip()
        if legacy_text:
            legacy_sha = normalize_sha(legacy_text)
            if not legacy_sha:
                raise DeployPlanError(f"Corrupted legacy SHA file {legacy_sha_path}: {legacy_text!r}")
            state["last_full_sha"] = legacy_sha
            for mod in MODULES:
                state["modules"][mod] = {
                    "deployed_sha": legacy_sha,
                    "synced_sha": legacy_sha,
                    "image": None,
                    "source": "legacy-.last-deployed-sha",
                }
    return state


def atomic_write_text(path: pathlib.Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=f".{path.name}.", suffix=".tmp", dir=str(path.parent))
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            handle.write(content)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(tmp_name, path)
    except Exception:
        try:
            os.unlink(tmp_name)
        except OSError:
            pass
        raise


def save_deploy_state(state_path: pathlib.Path, state: Mapping[str, Any]) -> None:
    text = json.dumps(state, ensure_ascii=False, indent=2, sort_keys=True) + "\n"
    atomic_write_text(state_path, text)


def module_baseline_sha(state: Mapping[str, Any], module: str) -> str | None:
    modules = state.get("modules") or {}
    entry = modules.get(module) if isinstance(modules, Mapping) else None
    if isinstance(entry, Mapping):
        synced = normalize_sha(entry.get("synced_sha"))
        if synced:
            return synced
        deployed = normalize_sha(entry.get("deployed_sha"))
        if deployed:
            return deployed
    return None


def module_hits_paths(module: str, paths: Sequence[str]) -> bool:
    prefixes = MODULE_TRIGGER_PREFIXES[module]
    for p in paths:
        for prefix in prefixes:
            if path_matches_prefix(p, prefix):
                return True
    return False


def plan_deployment(
    *,
    event_name: str,
    target_sha: str | None,
    state: Mapping[str, Any],
    deploy_target: str | None = None,
    compare_fetcher: CompareFetcher | None = None,
) -> DeployDecision:
    """核心纯决策函数：根据事件、目标版本与三端状态判定部署计划。"""
    norm_target = normalize_sha(target_sha)
    if not norm_target:
        return DeployDecision(
            decision="abort",
            reason="invalid_target_sha",
            target_sha=str(target_sha or ""),
            details=(f"无法确定合法的 40 位目标提交 SHA: {target_sha!r}",),
        )

    norm_event = (event_name or "").strip()

    # 1. 手动触发（支持单模块发布、全量重发以及显式人工回滚）
    if norm_event == "workflow_dispatch":
        chosen = (deploy_target or "").strip().lower()
        if chosen not in VALID_DISPATCH_TARGETS:
            return DeployDecision(
                decision="abort",
                reason="invalid_dispatch_target",
                target_sha=norm_target,
                details=(
                    f"非法的手动部署目标 {deploy_target!r}，仅允许: {', '.join(VALID_DISPATCH_TARGETS)}",
                ),
            )
        fe = chosen in ("frontend", "all")
        be = chosen in ("backend", "all")
        au = chosen in ("automation", "all")
        scope = compute_backend_scope(be, au)
        return DeployDecision(
            decision="deploy",
            reason="manual_dispatch",
            target_sha=norm_target,
            frontend=fe,
            backend=be,
            automation=au,
            backend_scope=scope,
            # 手动单模块发布绝不推进未选模块的 synced_sha
            sync_unaffected_modules=(),
            details=(f"手动部署 target={chosen} sha={norm_target[:12]}（不推进未选模块版本记录）",),
        )

    if norm_event not in ("workflow_run", "push"):
        return DeployDecision(
            decision="abort",
            reason="unsupported_event",
            target_sha=norm_target,
            details=(f"不支持自动部署的触发事件: {event_name!r}",),
        )

    # 2. 自动触发：收集每个模块的基线 SHA 与全局参考 SHA
    baselines: dict[str, str | None] = {mod: module_baseline_sha(state, mod) for mod in MODULES}
    reference_shas: list[str] = []
    for mod in MODULES:
        b = baselines[mod]
        if b and b not in reference_shas:
            reference_shas.append(b)
    last_full = normalize_sha(state.get("last_full_sha")) if isinstance(state, Mapping) else None
    if last_full and last_full not in reference_shas:
        reference_shas.append(last_full)
    # 同时纳入各模块 deployed_sha，防止 synced_sha 为空但 deployed_sha 已更新的极端情况
    modules_map = state.get("modules") if isinstance(state, Mapping) else None
    if isinstance(modules_map, Mapping):
        for mod in MODULES:
            entry = modules_map.get(mod)
            if isinstance(entry, Mapping):
                d_sha = normalize_sha(entry.get("deployed_sha"))
                if d_sha and d_sha not in reference_shas:
                    reference_shas.append(d_sha)

    # 2.1 全新服务器首次部署（无任何历史基线）
    if not reference_shas:
        return DeployDecision(
            decision="deploy",
            reason="initial_deploy",
            target_sha=norm_target,
            frontend=True,
            backend=True,
            automation=True,
            backend_scope="all",
            sync_unaffected_modules=(),
            details=(f"未检测到历史部署基线，执行首次全量发布 sha={norm_target[:12]}",),
        )

    # 2.2 对每个不等于 target_sha 的历史参考 SHA，逐一核验版本先后关系（去重查询）
    if compare_fetcher is None:
        return DeployDecision(
            decision="abort",
            reason="missing_compare_fetcher",
            target_sha=norm_target,
            details=("缺少 Compare API 查询器，无法确认新旧版本先后关系，中止自动部署",),
        )

    compare_cache: dict[str, CompareResult] = {}
    details: list[str] = []

    for ref_sha in reference_shas:
        if ref_sha == norm_target:
            compare_cache[ref_sha] = CompareResult(status="identical")
            continue
        try:
            res = compare_fetcher(ref_sha, norm_target)
        except Exception as exc:
            return DeployDecision(
                decision="abort",
                reason="compare_failed",
                target_sha=norm_target,
                details=(
                    f"无法确认已部署版本 {ref_sha[:12]} 与目标版本 {norm_target[:12]} 的先后关系，中止部署: {exc}",
                ),
            )

        if res.status == "behind":
            return DeployDecision(
                decision="skip",
                reason="target_behind_deployed",
                target_sha=norm_target,
                details=(
                    f"目标提交 {norm_target[:12]} 落后于当前已部署版本 {ref_sha[:12]}（behind_by={res.behind_by}），安全跳过旧版本部署",
                ),
            )

        if res.status not in ("ahead", "identical"):
            return DeployDecision(
                decision="abort",
                reason=f"ambiguous_lineage_{res.status or 'unknown'}",
                target_sha=norm_target,
                details=(
                    f"已部署版本 {ref_sha[:12]} 与目标版本 {norm_target[:12]} 关系为 {res.status!r}（非 ahead/behind/identical），无法确认先后顺序，中止部署",
                ),
            )

        compare_cache[ref_sha] = res
        details.append(
            f"compare {ref_sha[:12]}...{norm_target[:12]}: status={res.status} "
            f"ahead={res.ahead_by} files={len(res.files)} truncated={res.truncated}"
        )

    # 2.3 所有已记录模块都已对齐到 target_sha -> 重复触发，安全跳过
    if all(baselines[mod] == norm_target for mod in MODULES):
        return DeployDecision(
            decision="skip",
            reason="already_deployed",
            target_sha=norm_target,
            details=(f"三端均已处于目标提交 {norm_target[:12]}，跳过重复自动部署",),
        )

    # 2.4 逐模块判定是否需要发布
    selected: dict[str, bool] = {}
    unaffected: list[str] = []
    any_truncated = False

    for mod in MODULES:
        base = baselines[mod]
        if base is None:
            # 该模块从未成功部署过（例如首次发布时前段成功、后段失败）
            selected[mod] = True
            details.append(f"{mod}: 无成功部署记录 -> 需发布")
            continue
        if base == norm_target:
            selected[mod] = False
            details.append(f"{mod}: 已在目标版本 {norm_target[:12]} -> 跳过")
            continue

        comp = compare_cache[base]
        if comp.status == "identical":
            selected[mod] = False
            unaffected.append(mod)
            details.append(f"{mod}: 与基线 {base[:12]} 内容一致 -> 无需重建")
        elif comp.truncated:
            selected[mod] = True
            any_truncated = True
            details.append(
                f"{mod}: 基线 {base[:12]}...{norm_target[:12]} 差异超过 300 文件或不完整 -> 保守纳入发布"
            )
        elif module_hits_paths(mod, comp.files):
            selected[mod] = True
            details.append(f"{mod}: 命中变更路径 -> 需发布")
        else:
            selected[mod] = False
            unaffected.append(mod)
            details.append(f"{mod}: 未命中变更路径 -> 保持当前镜像并推进 synced_sha")

    fe = selected["frontend"]
    be = selected["backend"]
    au = selected["automation"]
    scope = compute_backend_scope(be, au)

    if not (fe or be or au):
        return DeployDecision(
            decision="noop",
            reason="no_deployable_changes",
            target_sha=norm_target,
            frontend=False,
            backend=False,
            automation=False,
            backend_scope="none",
            sync_unaffected_modules=tuple(unaffected),
            details=tuple(details),
        )

    reason = "compare_truncated_conservative_all" if any_truncated else "diff_matched"
    return DeployDecision(
        decision="deploy",
        reason=reason,
        target_sha=norm_target,
        frontend=fe,
        backend=be,
        automation=au,
        backend_scope=scope,
        sync_unaffected_modules=tuple(unaffected),
        details=tuple(details),
    )


def record_module_deployments(
    state: dict[str, Any],
    *,
    modules: Sequence[str],
    target_sha: str,
    images: Mapping[str, str | None] | None = None,
    source: str = "deploy-on-server",
    warehouse_included: bool | None = None,
    now_iso: str | None = None,
) -> dict[str, Any]:
    """在模块真实部署成功后更新该模块的 deployed_sha / synced_sha / image。"""
    norm_sha = normalize_sha(target_sha)
    if not norm_sha:
        raise DeployPlanError(f"Invalid target_sha for record: {target_sha!r}")

    timestamp = now_iso or utc_now_iso()
    images_map = images or {}
    mod_map = state.setdefault("modules", {})

    for mod in modules:
        if mod not in MODULES:
            raise DeployPlanError(f"Unknown module {mod!r} (expected one of {MODULES})")
        prev = dict(mod_map.get(mod) or {})
        prev["deployed_sha"] = norm_sha
        prev["synced_sha"] = norm_sha
        if mod in images_map and images_map[mod]:
            prev["image"] = str(images_map[mod]).strip()
        prev["deployed_at"] = timestamp
        prev["source"] = source
        if mod == "automation" and warehouse_included is not None:
            prev["warehouse_included"] = bool(warehouse_included)
        mod_map[mod] = prev

    state["updated_at"] = timestamp
    return state


def finalize_deploy_state(
    state: dict[str, Any],
    *,
    target_sha: str,
    sync_unaffected_modules: Sequence[str] = (),
    now_iso: str | None = None,
) -> tuple[dict[str, Any], bool]:
    """全部计划模块成功后推进未受影响模块的 synced_sha，并判断是否应推进 .last-deployed-sha。

    返回 (updated_state, should_update_legacy_last_sha)。
    """
    norm_sha = normalize_sha(target_sha)
    if not norm_sha:
        raise DeployPlanError(f"Invalid target_sha for finalize: {target_sha!r}")

    timestamp = now_iso or utc_now_iso()
    mod_map = state.setdefault("modules", {})

    for mod in sync_unaffected_modules:
        if not mod:
            continue
        if mod not in MODULES:
            raise DeployPlanError(f"Unknown unaffected module {mod!r}")
        entry = dict(mod_map.get(mod) or {})
        # 只推进 synced_sha，不改写实际运行镜像的 deployed_sha / image
        entry["synced_sha"] = norm_sha
        entry["synced_at"] = timestamp
        mod_map[mod] = entry

    all_synced = all(
        isinstance(mod_map.get(mod), Mapping) and normalize_sha(mod_map[mod].get("synced_sha")) == norm_sha
        for mod in MODULES
    )
    if all_synced:
        state["last_full_sha"] = norm_sha
    state["updated_at"] = timestamp
    return state, all_synced


def format_state_summary(state: Mapping[str, Any]) -> str:
    lines = [f"last_full_sha: {state.get('last_full_sha') or '(none)'}"]
    modules = state.get("modules") or {}
    for mod in MODULES:
        entry = modules.get(mod) if isinstance(modules, Mapping) else None
        if not isinstance(entry, Mapping):
            lines.append(f"  - {mod}: (not recorded)")
            continue
        d_sha = (entry.get("deployed_sha") or "none")[:12]
        s_sha = (entry.get("synced_sha") or "none")[:12]
        image = entry.get("image") or "(unknown)"
        extra = ""
        if mod == "automation" and "warehouse_included" in entry:
            extra = f" warehouse={entry['warehouse_included']}"
        lines.append(f"  - {mod}: deployed={d_sha} synced={s_sha} image={image}{extra}")
    return "\n".join(lines)


def _write_github_outputs(output_path: str | None, outputs: Mapping[str, str]) -> None:
    if not output_path:
        return
    with open(output_path, "a", encoding="utf-8") as handle:
        for key, value in outputs.items():
            handle.write(f"{key}={value}\n")


def _state_paths(deploy_dir: str) -> tuple[pathlib.Path, pathlib.Path]:
    root = pathlib.Path(deploy_dir)
    return root / ".deploy-state.json", root / ".last-deployed-sha"


def _cmd_plan(args: argparse.Namespace) -> int:
    state_path, legacy_path = _state_paths(args.deploy_dir)
    try:
        state = load_deploy_state(state_path, legacy_path)
        fetcher: CompareFetcher | None = None
        if args.event_name not in ("workflow_dispatch",):
            # 仅当存在历史基线且与目标版本不同时才真正需要 Compare API
            fetcher = build_github_compare_fetcher(args.repo, args.token) if (args.repo and args.token) else None
        decision = plan_deployment(
            event_name=args.event_name,
            target_sha=args.target_sha,
            state=state,
            deploy_target=args.deploy_target,
            compare_fetcher=fetcher,
        )
    except DeployPlanError as exc:
        print(f"[deploy_plan] ABORT: {exc}", file=sys.stderr)
        return 2

    print(f"[deploy_plan] decision={decision.decision} reason={decision.reason} target={decision.target_sha[:12]}")
    print(
        f"[deploy_plan] frontend={decision.frontend} backend={decision.backend} "
        f"automation={decision.automation} backend_scope={decision.backend_scope} "
        f"sync_unaffected={','.join(decision.sync_unaffected_modules) or '(none)'}"
    )
    for line in decision.details:
        print(f"[deploy_plan]   {line}")

    if decision.decision == "abort":
        print("[deploy_plan] Aborting deployment due to unsafe or ambiguous preconditions.", file=sys.stderr)
        return 2

    _write_github_outputs(args.github_output, decision.to_github_outputs())
    return 0


def _cmd_record(args: argparse.Namespace) -> int:
    state_path, legacy_path = _state_paths(args.deploy_dir)
    modules = [m.strip() for m in args.modules.split(",") if m.strip()]
    if not modules:
        print("[deploy_plan] ERROR: --modules must not be empty", file=sys.stderr)
        return 2
    images = {
        "frontend": args.frontend_image,
        "backend": args.backend_image,
        "automation": args.automation_image,
    }
    wh: bool | None = None
    if args.warehouse_included is not None:
        wh = args.warehouse_included.lower() == "true"

    try:
        state = load_deploy_state(state_path, legacy_path)
        record_module_deployments(
            state,
            modules=modules,
            target_sha=args.target_sha,
            images=images,
            source=args.source,
            warehouse_included=wh,
        )
        save_deploy_state(state_path, state)
    except DeployPlanError as exc:
        print(f"[deploy_plan] ERROR: {exc}", file=sys.stderr)
        return 2

    print(f"[deploy_plan] Recorded modules={','.join(modules)} sha={args.target_sha[:12]}")
    print(format_state_summary(state))
    return 0


def _cmd_finalize(args: argparse.Namespace) -> int:
    state_path, legacy_path = _state_paths(args.deploy_dir)
    unaffected = [m.strip() for m in (args.sync_unaffected or "").split(",") if m.strip()]
    try:
        state = load_deploy_state(state_path, legacy_path)
        state, update_legacy = finalize_deploy_state(
            state,
            target_sha=args.target_sha,
            sync_unaffected_modules=unaffected,
        )
        save_deploy_state(state_path, state)
        if update_legacy:
            atomic_write_text(legacy_path, f"{normalize_sha(args.target_sha)}\n")
    except DeployPlanError as exc:
        print(f"[deploy_plan] ERROR: {exc}", file=sys.stderr)
        return 2

    print(
        f"[deploy_plan] Finalized target={args.target_sha[:12]} "
        f"legacy_sha_updated={update_legacy}"
    )
    print(format_state_summary(state))
    return 0


def evaluate_health_response(
    payload: Mapping[str, Any],
    *,
    deploy_scope: str = "backend",
    require_push_encryption: bool = False,
) -> tuple[bool, list[str], list[str]]:
    """按发布范围分级校验 /api/health 返回的真实 JSON 字段。

    返回 (ok, errors, warnings)：
    - errors 非空时应中止/回滚当前部署；
    - warnings 非空仅打印明确告警，防止无关子系统（如邮件未配或 poller 短暂抖动）误触发生产回滚。
    """
    errors: list[str] = []
    warnings: list[str] = []

    if not isinstance(payload, Mapping):
        return False, ["health response is not a JSON object"], warnings

    status = str(payload.get("status") or "").strip().upper()
    if status == "DOWN":
        errors.append("service status is DOWN")
    elif status not in ("UP", "DEGRADED"):
        errors.append(f"unexpected health status: {status!r}")

    checks = payload.get("checks")
    if not isinstance(checks, Mapping):
        errors.append("health response missing checks object")
        return False, errors, warnings

    def _flag(section: str, key: str) -> bool | None:
        obj = checks.get(section)
        if not isinstance(obj, Mapping):
            return None
        val = obj.get(key)
        return val if isinstance(val, bool) else None

    if _flag("database", "ok") is not True:
        errors.append("checks.database.ok is not true")

    scope = (deploy_scope or "").strip().lower()
    if scope in ("all", "backend"):
        if _flag("jwt", "ok") is not True:
            errors.append("checks.jwt.ok is not true")
        if _flag("ingestToken", "configured") is not True:
            errors.append("checks.ingestToken.configured is not true")
        enc_ok = _flag("pushChannelEncryption", "ok")
        if require_push_encryption:
            if enc_ok is not True:
                errors.append("checks.pushChannelEncryption.ok is not true (PUSH_CHANNEL_ENCRYPTION_KEY is configured)")
        elif enc_ok is not True:
            warnings.append("checks.pushChannelEncryption.ok is false (optional in current env)")

    poller = checks.get("poller")
    if isinstance(poller, Mapping):
        poller_ok = poller.get("ok") is True
        stalled = poller.get("stalled") is True
        if stalled:
            warnings.append(
                f"poller process alive but main loop stalled (lastLoopOk={poller.get('lastLoopOk')}, lastError={poller.get('lastError')})"
            )
        elif not poller_ok:
            warnings.append(f"poller heartbeat stale (lastSeen={poller.get('lastSeen')})")

    if _flag("mail", "configured") is not True:
        warnings.append("mail channel is not configured")

    if status == "DEGRADED" and not errors:
        reasons = payload.get("degradedReasons")
        warnings.append(f"backend status is DEGRADED on non-critical checks (reasons={reasons})")

    return len(errors) == 0, errors, warnings


def _cmd_check_health(args: argparse.Namespace) -> int:
    url = args.url
    try:
        req = urllib.request.Request(url, headers={"Accept": "application/json"})
        with urllib.request.urlopen(req, timeout=args.timeout) as resp:
            http_status = resp.status
            body = json.load(resp)
    except urllib.error.HTTPError as exc:
        print(f"[health_check] FAIL: HTTP {exc.code} from {url}", file=sys.stderr)
        return 1
    except Exception as exc:
        print(f"[health_check] FAIL: cannot reach {url}: {exc}", file=sys.stderr)
        return 1

    if http_status != 200:
        print(f"[health_check] FAIL: unexpected HTTP {http_status}", file=sys.stderr)
        return 1

    ok, errors, warnings = evaluate_health_response(
        body,
        deploy_scope=args.deploy_scope,
        require_push_encryption=(args.require_push_encryption == "true"),
    )
    for w in warnings:
        print(f"[health_check] WARN: {w}")
    if not ok:
        for e in errors:
            print(f"[health_check] FAIL: {e}", file=sys.stderr)
        return 1

    print(
        f"[health_check] OK: status={body.get('status')} scope={args.deploy_scope} "
        f"warnings={len(warnings)}"
    )
    return 0


def _cmd_inspect(args: argparse.Namespace) -> int:
    state_path, legacy_path = _state_paths(args.deploy_dir)
    try:
        state = load_deploy_state(state_path, legacy_path)
    except DeployPlanError as exc:
        print(f"[deploy_plan] ERROR: {exc}", file=sys.stderr)
        return 2
    print(format_state_summary(state))
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="BriefMind deployment planner and state manager")
    sub = parser.add_subparsers(dest="command", required=True)

    p_plan = sub.add_parser("plan", help="Compute deployment plan and write GITHUB_OUTPUT")
    p_plan.add_argument("--deploy-dir", default=os.environ.get("DEPLOY_DIR", "/opt/Bot-Brief"))
    p_plan.add_argument("--event-name", default=os.environ.get("GITHUB_EVENT_NAME", ""))
    p_plan.add_argument("--target-sha", default=os.environ.get("TARGET_SHA", ""))
    p_plan.add_argument("--deploy-target", default=os.environ.get("DEPLOY_TARGET", ""))
    p_plan.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY", ""))
    p_plan.add_argument("--token", default=os.environ.get("GITHUB_TOKEN", ""))
    p_plan.add_argument("--github-output", default=os.environ.get("GITHUB_OUTPUT", ""))
    p_plan.set_defaults(func=_cmd_plan)

    p_rec = sub.add_parser("record", help="Record actual deployed SHA and image for module(s)")
    p_rec.add_argument("--deploy-dir", default=os.environ.get("DEPLOY_DIR", "/opt/Bot-Brief"))
    p_rec.add_argument("--modules", required=True, help="Comma-separated modules (frontend,backend,automation)")
    p_rec.add_argument("--target-sha", required=True)
    p_rec.add_argument("--frontend-image", default=None)
    p_rec.add_argument("--backend-image", default=None)
    p_rec.add_argument("--automation-image", default=None)
    p_rec.add_argument("--warehouse-included", default=None, choices=("true", "false"))
    p_rec.add_argument("--source", default="deploy-on-server")
    p_rec.set_defaults(func=_cmd_record)

    p_fin = sub.add_parser("finalize", help="Advance synced_sha for unaffected modules and legacy SHA if aligned")
    p_fin.add_argument("--deploy-dir", default=os.environ.get("DEPLOY_DIR", "/opt/Bot-Brief"))
    p_fin.add_argument("--target-sha", required=True)
    p_fin.add_argument("--sync-unaffected", default="")
    p_fin.set_defaults(func=_cmd_finalize)

    p_ins = sub.add_parser("inspect", help="Print current per-module deployed versions")
    p_ins.add_argument("--deploy-dir", default=os.environ.get("DEPLOY_DIR", "/opt/Bot-Brief"))
    p_ins.set_defaults(func=_cmd_inspect)

    p_hc = sub.add_parser("check-health", help="Validate /api/health JSON strictly on critical checks")
    p_hc.add_argument("--url", default="http://127.0.0.1:8081/api/health")
    p_hc.add_argument("--deploy-scope", default=os.environ.get("DEPLOY_SCOPE", "backend"))
    p_hc.add_argument("--require-push-encryption", default="false", choices=("true", "false"))
    p_hc.add_argument("--timeout", type=int, default=5)
    p_hc.set_defaults(func=_cmd_check_health)

    return parser


def main(argv: Sequence[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    return int(args.func(args))


if __name__ == "__main__":
    raise SystemExit(main())
