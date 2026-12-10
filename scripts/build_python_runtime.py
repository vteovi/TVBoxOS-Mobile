"""构建内置 CPython 3.11 爬虫运行时的 native 库与资源包。

产出（都会落到 app 模块内，随 APK 一起打包）：

  app/src/main/jniLibs/<abi>/libpython3.11.so   官方 Chaquo 目标库
  app/src/main/jniLibs/<abi>/libtvbox_python.so  JNI 桥（app/src/main/cpp/python_bridge.c）
  app/src/main/assets/python-native/stdlib-pyc.zip
  app/src/main/assets/python-native/site-packages.zip
  app/src/main/assets/python-native/lib-dynload-<abi>.zip
  app/src/main/assets/python-native/runtime-version.txt

纯 Python 依赖（requests / urllib3 / certifi / idna / charset_normalizer /
soupsieve / pyaes）直接从 PyPI 的 pure-python wheel 里取，避免编译。

用法：
    python scripts/build_python_runtime.py                 # 两个 ABI
    python scripts/build_python_runtime.py arm64-v8a       # 只做一个 ABI
"""
from __future__ import annotations

import hashlib
import os
import platform
import shutil
import subprocess
import sys
import urllib.request
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CACHE = ROOT / "tools" / "python-android"
DEPS_CACHE = CACHE / "deps"
APP = ROOT / "app"
ASSETS = APP / "src/main/assets/python-native"
JNILIBS = APP / "src/main/jniLibs"
BRIDGE_SRC = APP / "src/main/cpp/python_bridge.c"
RUNNER_SRC = ASSETS / "android_runner.py"

PYTHON_VERSION = "3.11.17-0"
TARGETS = {
    "arm64-v8a": (
        f"https://repo.maven.apache.org/maven2/com/chaquo/python/target/{PYTHON_VERSION}/target-{PYTHON_VERSION}-arm64-v8a.zip",
        "399b58d04898f2c7d5f0044e141bdf3818552e538e5f36d06d7fe0bebc298582",
        "aarch64-linux-android24",
    ),
    "armeabi-v7a": (
        f"https://repo.maven.apache.org/maven2/com/chaquo/python/target/{PYTHON_VERSION}/target-{PYTHON_VERSION}-armeabi-v7a.zip",
        "7516b90fcb8a5a2df70e5f9899aab7e63fa43efa0455c3ba7b846ae54d70ee2c",
        "armv7a-linux-androideabi24",
    ),
}
STDLIB = (
    f"https://repo.maven.apache.org/maven2/com/chaquo/python/target/{PYTHON_VERSION}/target-{PYTHON_VERSION}-stdlib-pyc.zip",
    "5b853d5631b8f482f4f181af3d7b8162c17f440da5eafc5e1f64b23faf53f773",
)


def log(msg: str) -> None:
    print(msg, flush=True)


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def fetch(dest: Path, url: str, expected: str | None = None) -> Path:
    dest.parent.mkdir(parents=True, exist_ok=True)
    if not dest.exists():
        log(f"下载 {dest.name}")
        req = urllib.request.Request(url, headers={"User-Agent": "TVBox-Mobile-Build/1.0"})
        with urllib.request.urlopen(req, timeout=180) as resp, dest.open("wb") as out:
            shutil.copyfileobj(resp, out)
    if expected:
        actual = sha256(dest)
        if actual != expected:
            raise RuntimeError(f"{dest.name} 校验失败: {actual} != {expected}")
    return dest


def pypi_artifact(name: str, version: str) -> str:
    """从 PyPI 元数据里取 pure-python wheel；没有 wheel 时退回 sdist（如 pyaes）。"""
    import json

    url = f"https://pypi.org/pypi/{name}/{version}/json"
    req = urllib.request.Request(url, headers={"User-Agent": "TVBox-Mobile-Build/1.0"})
    with urllib.request.urlopen(req, timeout=60) as resp:
        data = json.load(resp)
    urls = data.get("urls", [])
    for item in urls:
        if item.get("filename", "").endswith("-py3-none-any.whl"):
            return item["url"]
    for item in urls:
        if item.get("filename", "").endswith(".tar.gz"):
            return item["url"]
    raise RuntimeError(f"找不到 {name}=={version} 的源码包")


PACKAGES = {
    "requests": "2.32.3",
    "urllib3": "2.2.3",
    "certifi": "2024.8.30",
    "idna": "3.10",
    "charset-normalizer": "3.4.0",
    "soupsieve": "2.6",
    "pyaes": "1.6.1",
}


def build_site_packages(out_zip: Path) -> bytes:
    import tarfile

    out_zip.parent.mkdir(parents=True, exist_ok=True)
    # 已生成过就直接复用，避免每次构建都去 PyPI 拉元数据（弱网下很容易超时）
    if out_zip.is_file() and out_zip.stat().st_size > 0 and os.environ.get("PY_RUNTIME_REBUILD_DEPS") != "1":
        log(f"复用 {out_zip.name}")
        return out_zip.read_bytes()
    if out_zip.exists():
        out_zip.unlink()

    def keep(fn: str) -> bool:
        if "__pycache__" in fn or fn.endswith(".pyc"):
            return False
        return fn.endswith((".py", ".pem", ".pyi", ".txt", ".typed"))

    with zipfile.ZipFile(out_zip, "w", zipfile.ZIP_DEFLATED) as dst:
        for name, version in PACKAGES.items():
            url = pypi_artifact(name, version)
            pkg = fetch(DEPS_CACHE / url.rsplit("/", 1)[-1], url)
            if pkg.suffix == ".whl" or pkg.name.endswith(".zip"):
                with zipfile.ZipFile(pkg) as src:
                    for info in sorted(src.infolist(), key=lambda i: i.filename):
                        fn = info.filename
                        if info.is_dir() or fn.endswith("/") or not keep(fn):
                            continue
                        dst.writestr(fn, src.read(fn))
            else:
                with tarfile.open(pkg, "r:gz") as src:
                    members = sorted(src.getmembers(), key=lambda m: m.name)
                    for m in members:
                        # sdist 顶层是 <name>-<ver>/，去掉这层
                        rel = m.name.split("/", 1)[1] if "/" in m.name else ""
                        if not rel or not m.isfile() or not keep(rel):
                            continue
                        if rel.startswith("tests/") or rel == "setup.py":
                            continue
                        dst.writestr(rel, src.extractfile(m).read())
    return out_zip.read_bytes()


def toolchain() -> Path:
    custom = os.environ.get("TVBOX_NDK_TOOLCHAIN")
    if custom:
        return Path(custom)
    ndk = os.environ.get("ANDROID_NDK_HOME") or os.environ.get("ANDROID_NDK_LATEST_HOME")
    if not ndk:
        sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
        if not sdk:
            props = ROOT / "local.properties"
            if props.is_file():
                for line in props.read_text(encoding="utf-8", errors="replace").splitlines():
                    if line.startswith("sdk.dir="):
                        sdk = line.split("=", 1)[1].replace("\\\\", "\\").replace("\\:", ":").strip()
        if sdk and (Path(sdk) / "ndk").is_dir():
            choices = sorted((Path(sdk) / "ndk").glob("*"))
            if choices:
                ndk = str(choices[-1])
    if not ndk:
        raise RuntimeError("找不到 Android NDK：请设置 ANDROID_NDK_HOME 或 ANDROID_HOME")
    host = {
        "Windows": "windows-x86_64",
        "Darwin": "darwin-x86_64",
        "Linux": "linux-x86_64",
    }[platform.system()]
    return Path(ndk) / "toolchains/llvm/prebuilt" / host


def build_runtime(abis: list[str]) -> None:
    ndk = toolchain()
    clang = ndk / "bin" / ("clang.exe" if os.name == "nt" else "clang")
    if not clang.exists():
        raise RuntimeError(f"NDK clang 不存在: {clang}")

    stdlib_zip = fetch(CACHE / f"target-{PYTHON_VERSION}-stdlib-pyc.zip", STDLIB[0], STDLIB[1])
    site_zip = CACHE / "site-packages.zip"
    site_bytes = build_site_packages(site_zip)

    ASSETS.mkdir(parents=True, exist_ok=True)
    shutil.copy2(stdlib_zip, ASSETS / "stdlib-pyc.zip")
    shutil.copy2(site_zip, ASSETS / "site-packages.zip")

    for abi in abis:
        if abi not in TARGETS:
            raise ValueError(f"不支持的 ABI: {abi}")
        url, digest, triple = TARGETS[abi]
        archive = fetch(CACHE / f"target-{PYTHON_VERSION}-{abi}.zip", url, digest)
        unpack = CACHE / "unpack" / abi
        if unpack.exists():
            shutil.rmtree(unpack)
        unpack.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(archive) as z:
            z.extractall(unpack)

        inc_dir = unpack / "include/python3.11"
        if not inc_dir.is_dir():
            # 有些 target 包把 include 放在标准位置之外
            candidates = list(unpack.glob("**/Python.h"))
            if not candidates:
                raise RuntimeError(f"{abi}: target 包里找不到 Python.h")
            inc_dir = candidates[0].parent
            if inc_dir.name == "python3.11":
                inc_dir = inc_dir.parent

        lib_dir = unpack / "jniLibs" / abi
        libpython = lib_dir / "libpython3.11.so"
        if not libpython.is_file():
            raise RuntimeError(f"{abi}: target 包里找不到 libpython3.11.so")

        out_dir = JNILIBS / abi
        out_dir.mkdir(parents=True, exist_ok=True)
        out_so = out_dir / "libtvbox_python.so"
        cmd = [
            str(clang),
            f"--target={triple}",
            f"--sysroot={ndk / 'sysroot'}",
            "-shared",
            "-fPIC",
            "-O2",
            f"-I{inc_dir}",
            "-Wl,--no-undefined",
            "-Wl,-z,max-page-size=16384",
            "-Wl,-soname,libtvbox_python.so",
            str(BRIDGE_SRC),
            # Chaquo 的 libpython3.11.so 没有 DT_SONAME, 直接用全路径链接会把
            # 构建机的绝对路径写进 DT_NEEDED, 装到手机上 dlopen 必失败。
            # -L + -l: 让链接器只记录文件名。
            f"-L{lib_dir}",
            "-l:libpython3.11.so",
            "-llog",
            "-o",
            str(out_so),
        ]
        log(f"编译 JNI 桥 {abi}")
        subprocess.run(cmd, check=True)

        copied = 0
        for so in sorted(lib_dir.glob("*.so")):
            target = out_dir / so.name
            if so.name == "libtvbox_python.so":
                continue
            shutil.copy2(so, target)
            copied += 1
        log(f"{abi}: 复制 {copied} 个 native 库 -> {out_dir}")

        dyn_dir = unpack / "lib-dynload" / abi
        dyn_zip = ASSETS / f"lib-dynload-{abi}.zip"
        if not dyn_dir.is_dir():
            raise RuntimeError(f"{abi}: target 包里找不到 lib-dynload")
        with zipfile.ZipFile(dyn_zip, "w", zipfile.ZIP_DEFLATED) as dz:
            for ext in sorted(dyn_dir.glob("*.so")):
                dz.write(ext, ext.name)
        log(f"{abi}: lib-dynload {len(list(dyn_dir.glob('*.so')))} 个扩展")

    version_hash = hashlib.sha256(
        (
            PYTHON_VERSION
            + ":"
            + hashlib.sha256(site_bytes).hexdigest()
            + ":"
            + hashlib.sha256(RUNNER_SRC.read_bytes()).hexdigest()
        ).encode("utf-8")
    ).hexdigest()[:16]
    (ASSETS / "runtime-version.txt").write_text(version_hash + "\n", encoding="ascii")
    log(f"完成，runtime-version={version_hash}")


def main() -> None:
    abis = sys.argv[1:] or ["arm64-v8a", "armeabi-v7a"]
    build_runtime(abis)


if __name__ == "__main__":
    main()
