# -*- coding: utf-8 -*-
"""策略代码 AST 静态安全白名单校验与 STRATEGY_META 字面量提取。

在代码真正进入受限子进程 exec 之前，先做语法树级硬拦截：
1. 仅允许导入纯数学与基础数据结构白名单模块（禁 os/sys/subprocess/socket/requests/pathlib 等）。
2. 禁止调用 open/eval/exec/compile/__import__/getattr/globals/locals 等反射或文件原语。
3. 禁止任何以双下划线 ``__`` 开头的属性访问或变量标识符，封死 Python 原型链沙箱逃逸。
4. 强制要求定义顶层函数 ``on_bar(ctx)``（同时兼容外部 AI 常见的 ``on_bar(ctx, bars)`` 双参写法）。
"""

from __future__ import annotations

import ast
from dataclasses import dataclass, field
from typing import Any

MAX_CODE_BYTES = 64 * 1024

ALLOWED_IMPORT_ROOTS = frozenset({
    "math",
    "statistics",
    "datetime",
    "collections",
    "itertools",
    "functools",
    "decimal",
    "fractions",
    "copy",
    "typing",
    "numpy",
})

# 禁止导入危险子模块（尤其是 numpy 底层 C / 文件 / 测试接口）
FORBIDDEN_IMPORT_SUBMODULES = frozenset({
    "numpy.ctypeslib",
    "numpy.f2py",
    "numpy.testing",
    "numpy.distutils",
    "numpy.lib.npyio",
    "numpy.lib._npyio_impl",
})

# 禁止访问可能读写文件、加载原生库或执行反射的属性名
FORBIDDEN_ATTR_NAMES = frozenset({
    "fromfile",
    "tofile",
    "loadtxt",
    "savetxt",
    "genfromtxt",
    "recfromcsv",
    "recfromtxt",
    "fromregex",
    "load",
    "save",
    "savez",
    "savez_compressed",
    "memmap",
    "ctypeslib",
    "ctypes",
    "f2py",
    "distutils",
    "testing",
    "attrgetter",
    "methodcaller",
})

# 禁止字符串字面量包含 Python 反射逃逸关键双下划线令牌
FORBIDDEN_DUNDER_TOKENS = (
    "__class__",
    "__base__",
    "__bases__",
    "__subclasses__",
    "__mro__",
    "__globals__",
    "__builtins__",
    "__import__",
    "__code__",
    "__closure__",
    "__dict__",
    "__getattribute__",
    "__loader__",
    "__spec__",
)

FORBIDDEN_CALL_NAMES = frozenset({
    "eval",
    "exec",
    "compile",
    "open",
    "__import__",
    "input",
    "breakpoint",
    "globals",
    "locals",
    "vars",
    "dir",
    "getattr",
    "setattr",
    "delattr",
    "hasattr",
    "memoryview",
    "help",
    "exit",
    "quit",
    "classmethod",
    "staticmethod",
    "property",
    "super",
    "type",
})


class SandboxSecurityError(ValueError):
    """策略代码未通过安全或规范校验。"""

    def __init__(self, message: str, line: int | None = None) -> None:
        super().__init__(message)
        self.line = line
        self.detail = message


@dataclass
class ValidationResult:
    valid: bool
    meta: dict[str, Any] = field(default_factory=dict)
    has_init: bool = False
    on_bar_arity: int = 1
    warnings: list[str] = field(default_factory=list)


def validate_and_extract_meta(code: str) -> ValidationResult:
    """静态审计策略代码并安全提取 ``STRATEGY_META``（全程不执行任何字节码）。"""
    if not isinstance(code, str) or not code.strip():
        raise SandboxSecurityError("策略代码不能为空")
    raw_bytes = len(code.encode("utf-8"))
    if raw_bytes > MAX_CODE_BYTES:
        raise SandboxSecurityError(
            f"策略代码体积超出限制（当前 {raw_bytes} 字节，上限 {MAX_CODE_BYTES} 字节）"
        )

    try:
        tree = ast.parse(code, filename="<strategy>", mode="exec")
    except SyntaxError as exc:
        line = exc.lineno or 1
        msg = exc.msg or "语法错误"
        raise SandboxSecurityError(f"第 {line} 行 Python 语法错误：{msg}", line=line) from exc

    _audit_ast_nodes(tree)

    has_init = False
    on_bar_arity: int | None = None
    meta: dict[str, Any] = {}
    warnings: list[str] = []

    for node in tree.body:
        if isinstance(node, ast.FunctionDef):
            if node.name == "init":
                arity = len(node.args.args)
                if arity != 1:
                    raise SandboxSecurityError(
                        f"第 {node.lineno} 行：init 函数签名应为 def init(ctx):（接收 1 个参数）",
                        line=node.lineno,
                    )
                has_init = True
            elif node.name == "on_bar":
                arity = len(node.args.args)
                if arity not in (1, 2):
                    raise SandboxSecurityError(
                        f"第 {node.lineno} 行：on_bar 函数签名应为 def on_bar(ctx): 或 def on_bar(ctx, bars):",
                        line=node.lineno,
                    )
                on_bar_arity = arity
        elif isinstance(node, ast.AsyncFunctionDef) and node.name in ("init", "on_bar"):
            raise SandboxSecurityError(
                f"第 {node.lineno} 行：策略入口函数 {node.name} 不能使用 async 异步定义",
                line=node.lineno,
            )
        elif isinstance(node, ast.Assign):
            for target in node.targets:
                if isinstance(target, ast.Name) and target.id == "STRATEGY_META":
                    extracted = _safe_literal_meta(node.value, warnings, node.lineno)
                    if extracted is not None:
                        meta = extracted

    if on_bar_arity is None:
        raise SandboxSecurityError(
            "策略代码缺少必选入口函数 def on_bar(ctx):，请参考「AI 写策略规范」补充每个交易日的调仓逻辑"
        )

    return ValidationResult(
        valid=True,
        meta=meta,
        has_init=has_init,
        on_bar_arity=on_bar_arity,
        warnings=warnings,
    )


def _audit_ast_nodes(tree: ast.AST) -> None:
    for node in ast.walk(tree):
        line = getattr(node, "lineno", None)

        if isinstance(node, ast.Import):
            for alias in node.names:
                root = alias.name.split(".", 1)[0]
                if root not in ALLOWED_IMPORT_ROOTS or alias.name in FORBIDDEN_IMPORT_SUBMODULES:
                    raise SandboxSecurityError(
                        f"第 {line} 行安全拦截：禁止导入模块 '{alias.name}'，"
                        f"仅允许纯计算模块（{', '.join(sorted(ALLOWED_IMPORT_ROOTS))}）",
                        line=line,
                    )
                if alias.asname and alias.asname.startswith("__"):
                    raise SandboxSecurityError(
                        f"第 {line} 行安全拦截：禁止使用双下划线别名 '{alias.asname}'",
                        line=line,
                    )

        elif isinstance(node, ast.ImportFrom):
            if node.level and node.level > 0:
                raise SandboxSecurityError(
                    f"第 {line} 行安全拦截：禁止使用相对路径导入",
                    line=line,
                )
            mod = node.module or ""
            root = mod.split(".", 1)[0]
            if root not in ALLOWED_IMPORT_ROOTS or mod in FORBIDDEN_IMPORT_SUBMODULES:
                raise SandboxSecurityError(
                    f"第 {line} 行安全拦截：禁止从模块 '{mod}' 导入，"
                    f"仅允许纯计算模块（{', '.join(sorted(ALLOWED_IMPORT_ROOTS))}）",
                    line=line,
                )
            for alias in node.names:
                if alias.name == "*":
                    raise SandboxSecurityError(
                        f"第 {line} 行安全拦截：禁止使用 from {mod} import *，请显式导入所需函数",
                        line=line,
                    )
                if alias.name in FORBIDDEN_ATTR_NAMES:
                    raise SandboxSecurityError(
                        f"第 {line} 行安全拦截：禁止从 '{mod}' 导入受限成员 '{alias.name}'",
                        line=line,
                    )
                if alias.name.startswith("__") or (alias.asname and alias.asname.startswith("__")):
                    raise SandboxSecurityError(
                        f"第 {line} 行安全拦截：禁止导入双下划线成员",
                        line=line,
                    )

        elif isinstance(node, ast.Attribute):
            if node.attr.startswith("__") or node.attr in FORBIDDEN_ATTR_NAMES:
                raise SandboxSecurityError(
                    f"第 {line} 行安全拦截：禁止访问受限属性 '{node.attr}'",
                    line=line,
                )

        elif isinstance(node, ast.Constant) and isinstance(node.value, str):
            val = node.value
            if "__" in val:
                for tok in FORBIDDEN_DUNDER_TOKENS:
                    if tok in val:
                        raise SandboxSecurityError(
                            f"第 {line} 行安全拦截：字符串字面量禁止包含反射令牌 '{tok}'",
                            line=line,
                        )

        elif isinstance(node, ast.Name):
            if node.id.startswith("__"):
                raise SandboxSecurityError(
                    f"第 {line} 行安全拦截：禁止引用双下划线保留标识符 '{node.id}'",
                    line=line,
                )

        elif isinstance(node, ast.Call):
            if isinstance(node.func, ast.Name) and node.func.id in FORBIDDEN_CALL_NAMES:
                raise SandboxSecurityError(
                    f"第 {line} 行安全拦截：禁止调用受限内建函数 '{node.func.id}()'",
                    line=line,
                )

        elif isinstance(node, (ast.Global, ast.Nonlocal)):
            for name in node.names:
                if name.startswith("__"):
                    raise SandboxSecurityError(
                        f"第 {line} 行安全拦截：禁止声明双下划线变量 '{name}'",
                        line=line,
                    )


def _safe_literal_meta(
    value_node: ast.AST, warnings: list[str], lineno: int
) -> dict[str, Any] | None:
    try:
        parsed = ast.literal_eval(value_node)
    except Exception:  # noqa: BLE001
        warnings.append(f"第 {lineno} 行 STRATEGY_META 包含非常量表达式，已忽略静态提取")
        return None
    if not isinstance(parsed, dict):
        warnings.append(f"第 {lineno} 行 STRATEGY_META 必须是字典字面量")
        return None

    clean: dict[str, Any] = {}
    if isinstance(parsed.get("name"), str) and parsed["name"].strip():
        clean["name"] = parsed["name"].strip()[:80]
    if isinstance(parsed.get("description"), str) and parsed["description"].strip():
        clean["description"] = parsed["description"].strip()[:500]
    if isinstance(parsed.get("benchmark"), str) and parsed["benchmark"].strip():
        clean["benchmark"] = parsed["benchmark"].strip()[:16]
    if isinstance(parsed.get("symbols"), (list, tuple)):
        syms = [
            str(s).strip()
            for s in parsed["symbols"]
            if isinstance(s, (str, int)) and str(s).strip()
        ]
        if syms:
            clean["symbols"] = syms[:20]
    if isinstance(parsed.get("params"), dict):
        params: dict[str, Any] = {}
        for k, v in parsed["params"].items():
            if isinstance(k, str) and isinstance(v, (int, float, str, bool, list)):
                params[k] = v
        clean["params"] = params
    return clean
