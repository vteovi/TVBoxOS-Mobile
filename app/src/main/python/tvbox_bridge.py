"""Chaquopy 入口模块：Java 侧通过 Python.getModule("tvbox_bridge") 调这里。

<p>参数与返回值全是字符串（JSON），与之前 JNI 桥的 {@code nativeCall} /
{@code nativeProxy} 契约完全一致，所以 PySpider 与 NativePythonEngine 的调用
方式不用改，只是把 C 侧的 native 方法换成 callAttr。</p>

<p>运行时初始化（stdlib / site-packages / lib-dynload 的装配、SSL 根证书）现在
由 Chaquopy 插件在构建期完成，这里只负责把 App 的偏好（临时目录、CA 路径）
和 android_runner 的 shims 装起来。</p>
"""
from __future__ import annotations

import json
import os
import sys
import threading

import android_runner

_configure_lock = threading.RLock()
_configured = False


def _certifi_cacert() -> str:
    """优先用 certifi 自带的 CA 包；没有就返回空，让 requests 用系统默认。"""
    try:
        import certifi
        path = certifi.where()
        return path if path and os.path.isfile(path) else ""
    except Exception:
        return ""


def _app_cache_dir() -> str:
    """Android 上给 tempfile 用的可写目录（/data/user/0/<pkg>/cache）。"""
    for candidate in (os.environ.get("TMPDIR", ""), os.environ.get("TEMP", ""), "/data/local/tmp"):
        if candidate and os.path.isdir(candidate):
            return candidate
    return ""


def configure(home_dir: str = "", cacert_path: str = "") -> str:
    """装配 shims / CA / 临时目录，可重复调用，只有第一次真正执行。"""
    global _configured
    with _configure_lock:
        if _configured:
            return json.dumps({"ok": True, "already": True}, ensure_ascii=False)
        try:
            cacert = cacert_path or _certifi_cacert()
            android_runner.configure_runtime(home_dir or _app_cache_dir(), cacert)
            _configured = True
            return json.dumps(
                {
                    "ok": True,
                    "python": sys.version.split()[0],
                    "home": home_dir or "",
                    "cacert": cacert,
                },
                ensure_ascii=False,
            )
        except Exception as exc:
            return json.dumps(
                {"ok": False, "error": f"{type(exc).__name__}: {exc}"}, ensure_ascii=False
            )


def warm_up() -> str:
    """把 requests / shims 的导入成本提前到初始化阶段。"""
    configure()
    try:
        return android_runner.warm_up()
    except Exception as exc:
        return json.dumps(
            {"ok": False, "error": f"{type(exc).__name__}: {exc}"}, ensure_ascii=False
        )


def call_spider(
    site_key: str,
    script_path: str,
    ext_json: str,
    proxy_base: str,
    method_name: str,
    args_json: str,
) -> str:
    configure()
    return android_runner.call_spider(
        site_key, script_path, ext_json, proxy_base, method_name, args_json
    )


def call_proxy(site_key: str, params_json: str) -> str:
    configure()
    return android_runner.call_proxy(site_key, params_json)


def release_spider(site_key: str) -> str:
    android_runner.release_spider(site_key)
    return json.dumps({"ok": True}, ensure_ascii=False)


def info() -> str:
    """运行时自检：Python 版本、模块位置、网络走哪条路。"""
    configure()
    return json.dumps(
        {
            "python": sys.version.split()[0],
            "prefix": sys.prefix,
            "module": getattr(android_runner, "__file__", ""),
            "net": "java" if getattr(android_runner, "_JAVA_HTTP_READY", False) else "native",
        },
        ensure_ascii=False,
    )
