# -*- coding: utf-8 -*-
"""受限独立子进程沙箱命令行入口。

由 Java ``PythonSandboxExecutor`` 在清空环境变量的隔离进程中调用：
- 从 ``stdin`` 读取 UTF-8 JSON 请求载荷；
- 在 Linux 容器环境下启用 ``resource.setrlimit`` 限制最大虚拟内存与禁止派生子进程；
- 通过 ``stdout`` 输出单行 UTF-8 JSON 响应（``{"ok": true, "data": ...}`` 或 ``{"ok": false, "error": ...}``）。
"""

from __future__ import annotations

import argparse
import json
import os
import sys
from typing import Any

# 确保无论从哪个工作目录启动，都能导入同级 backtest 包
_THIS_DIR = os.path.dirname(os.path.abspath(__file__))
_PARENT_DIR = os.path.dirname(_THIS_DIR)
if _PARENT_DIR not in sys.path:
    sys.path.insert(0, _PARENT_DIR)

from backtest.engine import StrategyRuntimeError, run_backtest  # noqa: E402
from backtest.sandbox_ast import SandboxSecurityError, validate_and_extract_meta  # noqa: E402
from backtest.templates import list_templates  # noqa: E402


def _apply_posix_rlimits() -> None:
    """在 Linux/POSIX 容器内施加进程级资源硬约束（Windows 下自动跳过，由宿主超时看门狗兜底）。"""
    try:
        import resource  # type: ignore[import-not-found]
    except ImportError:
        return

    # 限制 CPU 秒数（软 12s / 硬 15s）
    try:
        resource.setrlimit(resource.RLIMIT_CPU, (12, 15))
    except Exception:  # noqa: BLE001
        pass

    # 限制文件写入大小上限（防止写大文件）
    try:
        resource.setrlimit(resource.RLIMIT_FSIZE, (1024 * 1024, 1024 * 1024))
    except Exception:  # noqa: BLE001
        pass

    # 限制子进程派生（配合 OPENBLAS_NUM_THREADS=1，防止 fork 炸弹）
    if hasattr(resource, "RLIMIT_NPROC"):
        try:
            resource.setrlimit(resource.RLIMIT_NPROC, (32, 32))
        except Exception:  # noqa: BLE001
            pass

    # 虚拟地址空间上限（384 MB，兼容单线程 OpenBLAS 映射同时防止多并发击穿 1280m 容器）
    try:
        mem_bytes = 384 * 1024 * 1024
        resource.setrlimit(resource.RLIMIT_AS, (mem_bytes, mem_bytes))
    except Exception:  # noqa: BLE001
        pass


def _write_json(obj: dict[str, Any]) -> None:
    out = json.dumps(obj, ensure_ascii=False, allow_nan=False)
    sys.stdout.buffer.write(out.encode("utf-8"))
    sys.stdout.buffer.write(b"\n")
    sys.stdout.buffer.flush()


def main() -> int:
    parser = argparse.ArgumentParser(description="BriefMind ETF backtest sandbox runner")
    parser.add_argument(
        "--mode",
        choices=("run", "validate", "templates"),
        default="run",
        help="执行模式：run=运行回测，validate=仅做AST校验与元数据提取，templates=获取内置模板与Prompt",
    )
    args = parser.parse_args()

    if args.mode == "templates":
        _write_json({"ok": True, "data": list_templates()})
        return 0

    raw_bytes = sys.stdin.buffer.read()
    if not raw_bytes:
        _write_json({"ok": False, "errorType": "INVALID_INPUT", "error": "沙箱未收到输入数据"})
        return 1

    try:
        payload = json.loads(raw_bytes.decode("utf-8"))
    except Exception as exc:  # noqa: BLE001
        _write_json({"ok": False, "errorType": "INVALID_INPUT", "error": f"输入 JSON 解析失败：{exc}"})
        return 1

    _apply_posix_rlimits()

    try:
        if args.mode == "validate":
            res = validate_and_extract_meta(str(payload.get("code") or ""))
            _write_json({
                "ok": True,
                "data": {
                    "valid": res.valid,
                    "meta": res.meta,
                    "hasInit": res.has_init,
                    "onBarArity": res.on_bar_arity,
                    "warnings": res.warnings,
                },
            })
            return 0

        report = run_backtest(payload)
        _write_json({"ok": True, "data": report})
        return 0
    except SandboxSecurityError as exc:
        _write_json({
            "ok": False,
            "errorType": "SECURITY_REJECTED",
            "line": exc.line,
            "error": exc.detail,
        })
        return 0
    except StrategyRuntimeError as exc:
        _write_json({
            "ok": False,
            "errorType": "STRATEGY_RUNTIME",
            "error": str(exc),
        })
        return 0
    except ValueError as exc:
        _write_json({
            "ok": False,
            "errorType": "VALIDATION_ERROR",
            "error": str(exc),
        })
        return 0
    except MemoryError:
        _write_json({
            "ok": False,
            "errorType": "RESOURCE_LIMIT",
            "error": "策略运行超出沙箱内存限额（请检查是否创建了超大数组）",
        })
        return 0
    except Exception as exc:  # noqa: BLE001
        _write_json({
            "ok": False,
            "errorType": "INTERNAL_ERROR",
            "error": f"回测引擎异常：{type(exc).__name__}: {exc}",
        })
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
