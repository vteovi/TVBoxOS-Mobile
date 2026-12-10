"""Unified CPython 3 spider host for Android native JNI and Desktop stdio bridge."""
from __future__ import annotations

import base64
import collections
import hashlib
from html.parser import HTMLParser
import importlib.util
import inspect
import json
import os
import re
import socket
import ssl
import sys
import tempfile
import threading
import traceback
import time
import types
from urllib.parse import urlencode

_RUNTIME_HOME = ""
_CACERT_PATH = ""
_DEFAULT_SOCKET_TIMEOUT = 12.0
_DEFAULT_REQ_TIMEOUT = (8.0, 12.0)
_THREAD_LOCAL_SESSIONS = threading.local()
_NET_LOCK = threading.Lock()
_JAVA_HTTP_READY = False  # JNI 桥 _tvbox_net 可用且未降级
_tvbox_net = None  # JNI 注册的 _tvbox_net 模块（没注册就是 None）
_BRIDGE_FAILS = 0        # 桥连续失败次数，到阈值就永久回落到原生 requests
_BRIDGE_LAST_ERROR = ""  # 最近一次桥失败原因（诊断里显示）
_BRIDGE_MAX_FAILS = 3

# 这些请求头交给 Java/OkHttp 自己决定，透传过去会破坏它的解压与连接复用
_HOP_BY_HOP_HEADERS = frozenset({
    "accept-encoding", "connection", "host", "content-length", "transfer-encoding",
    "upgrade", "proxy-connection", "keep-alive", "te", "trailer",
})


# ---------------------------------------------------------------------------
# Diagnostics: 脚本发出的请求 + print/traceback，失败时给宿主定位用
# ---------------------------------------------------------------------------
_REQ_LOG = collections.deque(maxlen=80)
_OUT_LOG = collections.deque(maxlen=80)
# 脚本自己 try/except 吞掉的异常：这才是「爬虫返回站点根地址」最常见的原因
_EXC_LOG = collections.deque(maxlen=40)
_DIAG_LOCK = threading.Lock()


def _note_req(method, url, status=None, err=None, cost_ms=None, size=None):
    try:
        with _DIAG_LOCK:
            _REQ_LOG.append({
                "m": str(method).upper()[:8],
                "u": str(url)[:300],
                "s": status,
                "e": (str(err)[:160] if err else ""),
                "t": cost_ms,
                "b": size,
            })
    except Exception:
        pass


def _body_size(resp, kwargs=None):
    """响应体大小。

    「HTTP 200 但内容为空」是反爬最常见的一招：状态码好看，页面其实是空壳，
    脚本解析当然一条数据都拿不到。诊断里带上它，一眼能分清是脚本解析挂了还是被站点拦了。
    """
    try:
        if kwargs and kwargs.get("stream"):
            raw = resp.headers.get("Content-Length")
            return int(raw) if raw and str(raw).isdigit() else None
        body = resp.content
        return len(body) if body is not None else 0
    except Exception:
        return None


def _note_exc(msg, where=""):
    try:
        with _DIAG_LOCK:
            line = str(msg)[:240]
            if where:
                line = line + " @ " + str(where)[:160]
            if not _EXC_LOG or _EXC_LOG[-1] != line:
                _EXC_LOG.append(line)
    except Exception:
        pass


def _note_out(text):
    try:
        line = str(text).strip()
        if line:
            with _DIAG_LOCK:
                # 连续重复的行只留一条：urllib3 的 InsecureRequestWarning 一次连接刷一遍，
                # 会把脚本真正 print 的内容挤出诊断窗口
                if _OUT_LOG and _OUT_LOG[-1] == line[:400]:
                    return
                _OUT_LOG.append(line[:400])
    except Exception:
        pass


class _TeeStream:
    """把脚本的 print / traceback 同时留在内存里：Android 上没人看 stdout。"""

    def __init__(self, original):
        self._original = original

    def write(self, data):
        try:
            if data:
                _note_out(data)
        except Exception:
            pass
        try:
            return self._original.write(data) if self._original is not None else len(data)
        except Exception:
            return 0

    def flush(self):
        try:
            if self._original is not None:
                self._original.flush()
        except Exception:
            pass

    def isatty(self):
        return False


def _install_output_capture():
    if isinstance(sys.stdout, _TeeStream):
        return
    try:
        sys.stdout = _TeeStream(sys.stdout)
        sys.stderr = _TeeStream(sys.stderr)
    except Exception:
        pass


def _diagnostics_json():
    try:
        with _DIAG_LOCK:
            payload = {"req": list(_REQ_LOG), "out": list(_OUT_LOG), "exc": list(_EXC_LOG),
                       "net": {"java": bool(_JAVA_HTTP_READY),
                               "fails": _BRIDGE_FAILS,
                               "err": _BRIDGE_LAST_ERROR}}
        return json.dumps(payload, ensure_ascii=False)
    except Exception as exc:
        return json.dumps({"error": str(exc)}, ensure_ascii=False)


def _install_quiet_warnings():
    """蜘蛛基本都用 verify=False 请求盗版站，警告会把诊断输出刷满，这里统一静音。"""
    try:
        import warnings
        try:
            from urllib3.exceptions import InsecureRequestWarning
            warnings.filterwarnings("ignore", category=InsecureRequestWarning)
        except Exception:
            pass
        warnings.filterwarnings("ignore")
    except Exception:
        pass


def _install_urllib_capture():
    """urllib.request.urlopen 也记一笔：很多脚本用 urllib 而不是 requests。"""
    try:
        import urllib.request as _urllib_request
    except Exception:
        return
    if getattr(_urllib_request, "_tvbox_captured", False):
        return
    try:
        original = _urllib_request.urlopen

        def patched(url, *args, **kwargs):
            target = getattr(url, "full_url", None) or str(url)
            started = time.time()
            try:
                resp = original(url, *args, **kwargs)
            except Exception as exc:
                _note_req("URLLIB", target, None, exc, int((time.time() - started) * 1000))
                raise
            try:
                headers = getattr(resp, "headers", None)
                size = None
                if headers is not None:
                    raw = headers.get("Content-Length")
                    size = int(raw) if raw and str(raw).isdigit() else None
                _note_req("URLLIB", target, getattr(resp, "status", None), None,
                          int((time.time() - started) * 1000), size)
            except Exception:
                pass
            return resp

        _urllib_request.urlopen = patched
        _urllib_request._tvbox_captured = True
    except Exception:
        pass


def _harden_requests_library():
    with _NET_LOCK:
        try:
            socket.setdefaulttimeout(_DEFAULT_SOCKET_TIMEOUT)
        except Exception:
            pass
        try:
            import requests
            import requests.adapters
            import requests.api
            import requests.certs
            import requests.utils
        except Exception:
            return
        if _CACERT_PATH and os.path.isfile(_CACERT_PATH):
            try:
                requests.certs.where = lambda: _CACERT_PATH
                requests.adapters.DEFAULT_CA_BUNDLE_PATH = _CACERT_PATH
                requests.utils.DEFAULT_CA_BUNDLE_PATH = _CACERT_PATH
            except Exception:
                pass
        if not getattr(requests.Session.request, "_mm_patched", False):
            orig_request = requests.Session.request

            def _patched_session_request(self, method, url, *args, **kwargs):
                if len(args) <= 6 and kwargs.get("timeout") is None:
                    kwargs["timeout"] = _DEFAULT_REQ_TIMEOUT
                started = time.time()
                try:
                    resp = orig_request(self, method, url, *args, **kwargs)
                except Exception as exc:
                    _note_req(method, url, None, exc, int((time.time() - started) * 1000))
                    raise
                try:
                    _note_req(method, url, getattr(resp, "status_code", None), None,
                              int((time.time() - started) * 1000), _body_size(resp, kwargs))
                except Exception:
                    pass
                return resp

            _patched_session_request._mm_patched = True
            requests.Session.request = _patched_session_request

        if not getattr(requests.api.request, "_mm_pooled", False):
            def _pooled_api_request(method, url, **kwargs):
                sess = getattr(_THREAD_LOCAL_SESSIONS, "session", None)
                if sess is None:
                    sess = requests.Session()
                    adapter = requests.adapters.HTTPAdapter(pool_connections=4, pool_maxsize=4)
                    sess.mount("https://", adapter)
                    sess.mount("http://", adapter)
                    _THREAD_LOCAL_SESSIONS.session = sess
                if _CACERT_PATH and os.path.isfile(_CACERT_PATH):
                    sess.verify = _CACERT_PATH
                sess.cookies.clear()
                return sess.request(method=method, url=url, **kwargs)

            _pooled_api_request._mm_pooled = True
            requests.api.request = _pooled_api_request
            requests.request = _pooled_api_request

        _install_java_http_bridge()


# ---------------------------------------------------------------------------
# Java OkHttp 网络桥（对齐 Fongmi 的 runtime/net.py）
#
# 原来 .py 脚本用 requests + Python 自带 OpenSSL 直连目标站：TLS 指纹、UA、
# 证书链、DoH 都和 App 里 jar/js 爬虫不一致，很多站直接回空页或验证页。
# 这里把 requests 的 HTTPAdapter.send 换成走 JNI 桥 _tvbox_net → Java OkHttp，
# 真正发请求的是 App 自己的网络栈。桥不可用/出错时自动回落到原生 requests。
# ---------------------------------------------------------------------------
class _OriginalResponse:
    """extract_cookies_to_jar 需要的 _original_response.msg（email.message.Message）。"""

    def __init__(self, headers):
        import email.message

        msg = email.message.Message()
        for name, value in (headers or {}).items():
            for one in str(value).split("\n"):
                msg[name] = one
        self.msg = msg


class _BridgeRaw:
    """假的 urllib3 response：既能 read/stream，也带 _original_response 供 Cookie 提取。"""

    def __init__(self, content, headers):
        import io as _io

        self._buf = _io.BytesIO(content or b"")
        self._original_response = _OriginalResponse(headers)

    def read(self, *args, **kwargs):
        return self._buf.read(*args, **kwargs)

    def stream(self, chunk_size=65536, decode_content=True):
        while True:
            chunk = self._buf.read(chunk_size)
            if not chunk:
                break
            yield chunk

    def close(self):
        try:
            self._buf.close()
        except Exception:
            pass

    def release_conn(self):
        pass


def _java_http_send(request, stream=False, timeout=None, verify=True):
    """把 PreparedRequest 交给 Java OkHttp，返回一个 requests.Response。"""
    import requests
    import requests.structures
    import requests.utils

    headers = {}
    for name, value in request.headers.items():
        if value is None:
            continue
        lower = name.lower()
        # 逐跳 / 由 OkHttp 自己决定的头不能透传：
        # accept-encoding 一旦手动设了，OkHttp 就不会透明解压 gzip/br，
        # 拿回来的是压缩字节流，脚本当文本解析必然乱码
        if lower in _HOP_BY_HOP_HEADERS:
            continue
        text = str(value)
        # requests 默认会塞 python-requests/x.y：交给 Java 侧换成 App 的 UA
        if lower == "user-agent" and text.lower().startswith(("python-requests", "python-urllib")):
            continue
        headers[str(name)] = text

    body = request.body
    body_b64 = ""
    if body is not None:
        try:
            if isinstance(body, (bytes, bytearray)):
                raw_body = bytes(body)
            elif isinstance(body, str):
                raw_body = body.encode("utf-8")
            elif hasattr(body, "read"):
                raw_body = body.read()
                if isinstance(raw_body, str):
                    raw_body = raw_body.encode("utf-8")
            else:
                raw_body = str(body).encode("utf-8")
            body_b64 = base64.b64encode(raw_body).decode("ascii")
        except Exception:
            body_b64 = ""

    seconds = 20
    if isinstance(timeout, (int, float)) and timeout > 0:
        seconds = int(timeout)
    elif isinstance(timeout, tuple) and timeout:
        nums = [t for t in timeout if isinstance(t, (int, float)) and t > 0]
        if nums:
            seconds = int(max(nums))

    payload = {
        "m": (request.method or "GET").upper(),
        "u": request.url,
        "h": headers,
        "b": body_b64,
        "t": seconds,
        "r": bool(getattr(request, "_tvbox_allow_redirects", True)),
        # 脚本显式 verify=False 时必须让桥也跳过证书校验：盗版站证书过期/自签是常态，
        # 以前这里无视 verify，等于把所有这类站都挡在门外
        "v": bool(verify),
    }
    if _tvbox_net is None:
        raise IOError("bridge not ready")
    raw = _tvbox_net.request(json.dumps(payload, ensure_ascii=False).encode("utf-8"))
    data = json.loads(raw.decode("utf-8"))
    if not isinstance(data, dict):
        raise IOError("bad bridge response")
    if data.get("e"):
        raise IOError(str(data.get("e")))

    try:
        content = base64.b64decode(data.get("b") or "")
    except Exception:
        content = b""

    resp = requests.Response()
    resp.status_code = int(data.get("s") or 0)
    resp.url = data.get("u") or request.url
    resp.headers = requests.structures.CaseInsensitiveDict(data.get("h") or {})
    resp._content = content
    resp._content_consumed = True
    resp.encoding = requests.utils.get_encoding_from_headers(resp.headers)
    resp.request = request
    resp.history = []
    resp.raw = _BridgeRaw(content, data.get("h") or {})
    try:
        resp.reason = requests.status_codes._codes.get(resp.status_code, [""])[0].replace("_", " ").title()
    except Exception:
        pass
    return resp


class _ChaquopyNetShim:
    """把 Chaquopy 的 Java 静态方法包装成旧 JNI 模块的 _tvbox_net.request(bytes) 形状。

    <p>旧的 C 桥叫 _tvbox_net，入参出参都是 UTF-8 字节。Chaquopy 下不再有 C 扩展，
    改成 jclass("...JavaHttpBridge").request(json) 直接调 Java，这里做一层适配，
    上层 _java_http_send 一行都不用改。</p>
    """

    def __init__(self, bridge):
        self._bridge = bridge

    def request(self, payload):
        text = payload.decode("utf-8") if isinstance(payload, (bytes, bytearray)) else str(payload)
        raw = self._bridge.request(text)
        if raw is None:
            raise IOError("bridge returned nothing")
        return raw.encode("utf-8") if isinstance(raw, str) else bytes(raw)


def _load_net_bridge():
    """优先用旧的 JNI 模块（桌面端 / 老包），没有就走 Chaquopy 的 Java 桥。"""
    try:
        import _tvbox_net as net_module  # noqa: F401
        return net_module
    except Exception:
        pass
    try:
        from java import jclass  # Chaquopy 内置模块
        return _ChaquopyNetShim(jclass("com.github.tvbox.osc.util.py.JavaHttpBridge"))
    except Exception:
        return None


def _install_java_http_bridge():
    """把 requests 的所有请求切到 Java OkHttp；桥不可用就保持原样。"""
    global _JAVA_HTTP_READY, _tvbox_net
    _net_module = _load_net_bridge()
    if _net_module is None:
        _JAVA_HTTP_READY = False
        return False
    _tvbox_net = _net_module
    try:
        import requests
        import requests.adapters
        import requests.exceptions
    except Exception:
        _JAVA_HTTP_READY = False
        return False

    adapter_cls = requests.adapters.HTTPAdapter
    if getattr(adapter_cls.send, "_tvbox_java", False):
        _JAVA_HTTP_READY = True
        return True

    original_send = adapter_cls.send
    original_session_send = requests.Session.send

    def _patched_session_send(self, request, **kwargs):
        # allow_redirects 在 adapter 层拿不到，先记在 PreparedRequest 上
        try:
            request._tvbox_allow_redirects = bool(kwargs.get("allow_redirects", True))
        except Exception:
            pass
        return original_session_send(self, request, **kwargs)

    def _patched_send(self, request, stream=False, timeout=None, verify=True,
                      cert=None, proxies=None):
        global _JAVA_HTTP_READY, _BRIDGE_FAILS, _BRIDGE_LAST_ERROR

        def _native():
            return original_send(self, request, stream=stream, timeout=timeout,
                                 verify=verify, cert=cert, proxies=proxies)

        if not _JAVA_HTTP_READY:
            return _native()
        try:
            resp = _java_http_send(request, stream=stream, timeout=timeout, verify=verify)
            _BRIDGE_FAILS = 0
            return resp
        except Exception as exc:
            # 桥这条路不通就当场退回 Python 原生请求。
            # 设备之间差异很大（系统代理 / VPN / 私有 DNS / 证书链），
            # OkHttp 走得通不代表所有机器都走得通；以前这里直接把异常抛给脚本，
            # 等于让这类机器上的所有 .py 源一起失效。宁可少一层指纹伪装，
            # 也不能让源整个不可用。
            message = str(exc)
            _BRIDGE_FAILS += 1
            _BRIDGE_LAST_ERROR = message[:160]
            _note_exc("java bridge fallback(%d): %s" % (_BRIDGE_FAILS, message),
                      "HTTPAdapter.send")
            if _BRIDGE_FAILS >= _BRIDGE_MAX_FAILS:
                _JAVA_HTTP_READY = False
                _note_exc("java http bridge disabled after %d failures" % _BRIDGE_FAILS,
                          "HTTPAdapter.send")
            return _native()

    _patched_send._tvbox_java = True
    adapter_cls.send = _patched_send
    try:
        requests.Session.send = _patched_session_send
    except Exception:
        pass
    _JAVA_HTTP_READY = True
    return True


def configure_runtime(home_dir: str = "", cacert_path: str = "") -> None:
    """Configure runtime directories, socket timeout, and CA roots without C setenv()."""
    global _RUNTIME_HOME, _CACERT_PATH
    _RUNTIME_HOME = home_dir or ""
    _CACERT_PATH = cacert_path or ""
    try:
        socket.setdefaulttimeout(_DEFAULT_SOCKET_TIMEOUT)
    except Exception:
        pass
    if _RUNTIME_HOME and os.path.isdir(_RUNTIME_HOME):
        try:
            tempfile.tempdir = _RUNTIME_HOME
        except Exception:
            pass
    if _CACERT_PATH and os.path.isfile(_CACERT_PATH):
        try:
            ca = _CACERT_PATH
            ssl._create_default_https_context = (
                lambda *a, **kw: ssl.create_default_context(cafile=ca)
                if not a and "cafile" not in kw
                else ssl.create_default_context(*a, **kw)
            )
        except Exception:
            pass
    _harden_requests_library()


# ---------------------------------------------------------------------------
# Pure-Python Crypto.Cipher.AES + Padding shim (only when pycryptodome absent)
# ---------------------------------------------------------------------------
def _install_crypto_shim():
    if "Crypto.Cipher.AES" in sys.modules:
        return
    try:
        import Crypto.Cipher.AES  # noqa: F401
        return
    except Exception:
        pass
    try:
        import pyaes
    except Exception:
        return

    crypto_pkg = types.ModuleType("Crypto")
    cipher_pkg = types.ModuleType("Crypto.Cipher")
    util_pkg = types.ModuleType("Crypto.Util")
    padding_mod = types.ModuleType("Crypto.Util.Padding")
    hash_pkg = types.ModuleType("Crypto.Hash")
    aes_mod = types.ModuleType("Crypto.Cipher.AES")

    def pad(data_to_pad: bytes, block_size: int = 16, style: str = "pkcs7") -> bytes:
        padding_len = block_size - (len(data_to_pad) % block_size)
        if style == "pkcs7":
            return data_to_pad + bytes([padding_len]) * padding_len
        if style == "x923":
            return data_to_pad + b"\x00" * (padding_len - 1) + bytes([padding_len])
        raise ValueError(f"Unsupported padding style: {style}")

    def unpad(padded_data: bytes, block_size: int = 16, style: str = "pkcs7") -> bytes:
        if not padded_data or len(padded_data) % block_size != 0:
            raise ValueError("Input data is not padded")
        padding_len = padded_data[-1]
        if padding_len < 1 or padding_len > block_size:
            raise ValueError("Invalid padding length")
        if style == "pkcs7" and padded_data[-padding_len:] != bytes([padding_len]) * padding_len:
            raise ValueError("PKCS7 padding is incorrect")
        return padded_data[:-padding_len]

    padding_mod.pad = pad
    padding_mod.unpad = unpad

    class _AesCipher:
        def __init__(self, key: bytes, mode: int, iv: bytes | None = None):
            self._key = bytes(key)
            self._mode = mode
            self._iv = bytes(iv) if iv is not None else b"\x00" * 16

        def encrypt(self, plaintext: bytes) -> bytes:
            data = bytes(plaintext)
            if self._mode == aes_mod.MODE_ECB:
                op = pyaes.AESModeOfOperationECB(self._key)
                out = bytearray()
                for i in range(0, len(data), 16):
                    out.extend(op.encrypt(data[i:i + 16]))
                return bytes(out)
            if self._mode == aes_mod.MODE_CBC:
                op = pyaes.AESModeOfOperationCBC(self._key, iv=self._iv)
                out = bytearray()
                for i in range(0, len(data), 16):
                    out.extend(op.encrypt(data[i:i + 16]))
                return bytes(out)
            if self._mode == aes_mod.MODE_CTR:
                ctr = pyaes.Counter(initial_value=int.from_bytes(self._iv, "big"))
                op = pyaes.AESModeOfOperationCTR(self._key, counter=ctr)
                return op.encrypt(data)
            raise ValueError(f"Unsupported AES mode: {self._mode}")

        def decrypt(self, ciphertext: bytes) -> bytes:
            data = bytes(ciphertext)
            if self._mode == aes_mod.MODE_ECB:
                op = pyaes.AESModeOfOperationECB(self._key)
                out = bytearray()
                for i in range(0, len(data), 16):
                    out.extend(op.decrypt(data[i:i + 16]))
                return bytes(out)
            if self._mode == aes_mod.MODE_CBC:
                op = pyaes.AESModeOfOperationCBC(self._key, iv=self._iv)
                out = bytearray()
                for i in range(0, len(data), 16):
                    out.extend(op.decrypt(data[i:i + 16]))
                return bytes(out)
            if self._mode == aes_mod.MODE_CTR:
                ctr = pyaes.Counter(initial_value=int.from_bytes(self._iv, "big"))
                op = pyaes.AESModeOfOperationCTR(self._key, counter=ctr)
                return op.decrypt(data)
            raise ValueError(f"Unsupported AES mode: {self._mode}")

    aes_mod.MODE_ECB = 1
    aes_mod.MODE_CBC = 2
    aes_mod.MODE_CTR = 6
    aes_mod.block_size = 16
    aes_mod.new = lambda key, mode, iv=None, IV=None, **kw: _AesCipher(key, mode, iv if iv is not None else IV)

    def _make_hash_mod(name: str, ctor):
        mod = types.ModuleType(f"Crypto.Hash.{name}")
        mod.new = lambda data=b"": ctor(data)
        return mod

    md5_mod = _make_hash_mod("MD5", hashlib.md5)
    sha256_mod = _make_hash_mod("SHA256", hashlib.sha256)

    cipher_pkg.AES = aes_mod
    util_pkg.Padding = padding_mod
    hash_pkg.MD5 = md5_mod
    hash_pkg.SHA256 = sha256_mod
    crypto_pkg.Cipher = cipher_pkg
    crypto_pkg.Util = util_pkg
    crypto_pkg.Hash = hash_pkg

    sys.modules["Crypto"] = crypto_pkg
    sys.modules["Crypto.Cipher"] = cipher_pkg
    sys.modules["Crypto.Cipher.AES"] = aes_mod
    sys.modules["Crypto.Util"] = util_pkg
    sys.modules["Crypto.Util.Padding"] = padding_mod
    sys.modules["Crypto.Hash"] = hash_pkg
    sys.modules["Crypto.Hash.MD5"] = md5_mod
    sys.modules["Crypto.Hash.SHA256"] = sha256_mod


# ---------------------------------------------------------------------------
# Pure-Python lxml.etree (HTML + XPath) and bs4 fallback (when absent)
# ---------------------------------------------------------------------------
_VOID_TAGS = frozenset(
    "area base br col embed hr img input link meta param source track wbr".split()
)


class _HtmlNode:
    def __init__(self, tag: str, attrs: dict[str, str] | None = None, parent: "_HtmlNode | None" = None):
        self.tag = tag.lower()
        self.attrib: dict[str, str] = dict(attrs or {})
        self.parent = parent
        self.children: list[_HtmlNode] = []
        self.text_parts: list[str] = []
        self.tail_parts: list[str] = []

    @property
    def text(self) -> str | None:
        val = "".join(self.text_parts)
        return val if val else None

    @property
    def tail(self) -> str | None:
        val = "".join(self.tail_parts)
        return val if val else None

    def get(self, key: str, default=None):
        return self.attrib.get(key, default)

    def itertext(self):
        if self.text_parts:
            yield "".join(self.text_parts)
        for child in self.children:
            yield from child.itertext()
            if child.tail_parts:
                yield "".join(child.tail_parts)

    def full_text(self) -> str:
        return "".join(self.itertext())

    def descendants(self):
        for child in self.children:
            yield child
            yield from child.descendants()

    def xpath(self, expr: str):
        expr = expr.strip()
        if not expr:
            return []
        if "|" in expr:
            out = []
            for branch in expr.split("|"):
                out.extend(self.xpath(branch.strip()))
            return out
        if expr.startswith("string(") and expr.endswith(")"):
            inner = self.xpath(expr[7:-1].strip())
            if not inner:
                return ""
            first = inner[0]
            return first.full_text() if isinstance(first, _HtmlNode) else str(first)

        # Tokenize steps preserving // vs /
        steps = []
        i = 0
        n = len(expr)
        if expr.startswith("."):
            i = 1
        while i < n:
            if expr.startswith("//", i):
                axis = "//"
                i += 2
            elif expr[i] == "/":
                axis = "/"
                i += 1
            else:
                axis = "/"
            start = i
            bracket_depth = 0
            quote_char = None
            while i < n:
                ch = expr[i]
                if quote_char:
                    if ch == quote_char:
                        quote_char = None
                elif ch in ("'", '"'):
                    quote_char = ch
                elif ch == "[":
                    bracket_depth += 1
                elif ch == "]":
                    bracket_depth = max(0, bracket_depth - 1)
                elif ch == "/" and bracket_depth == 0:
                    break
                i += 1
            steps.append((axis, expr[start:i]))

        current: list = [self]
        for axis, step in steps:
            if not step or step == ".":
                continue
            if step == "..":
                current = [node.parent for node in current if isinstance(node, _HtmlNode) and node.parent is not None]
                continue
            if step == "text()":
                out = []
                for node in current:
                    if isinstance(node, _HtmlNode):
                        if axis == "//":
                            for t in node.itertext():
                                if t:
                                    out.append(t)
                        else:
                            if node.text:
                                out.append(node.text)
                            for ch in node.children:
                                if ch.tail:
                                    out.append(ch.tail)
                current = out
                continue
            if step.startswith("@"):
                attr = step[1:]
                out = []
                for node in current:
                    if isinstance(node, _HtmlNode) and attr in node.attrib:
                        out.append(node.attrib[attr])
                current = out
                continue

            m = re.match(r"^([a-zA-Z0-9_:*.-]+)(.*)$", step)
            if not m:
                return []
            tag_name = m.group(1).lower()
            pred_raw = m.group(2)
            predicates = re.findall(r"\[([^\]]+)\]", pred_raw)

            next_nodes: list[_HtmlNode] = []
            for node in current:
                if not isinstance(node, _HtmlNode):
                    continue
                pool = list(node.descendants()) if axis == "//" else list(node.children)
                matched = [c for c in pool if tag_name == "*" or c.tag == tag_name]
                for pred in predicates:
                    matched = _apply_xpath_predicate(matched, pred.strip())
                next_nodes.extend(matched)
            current = next_nodes
        return current

    def __iter__(self):
        return iter(self.children)


def _apply_xpath_predicate(nodes: list[_HtmlNode], pred: str) -> list[_HtmlNode]:
    if not nodes:
        return []
    if pred.isdigit():
        idx = int(pred) - 1
        return [nodes[idx]] if 0 <= idx < len(nodes) else []
    if pred == "last()":
        return [nodes[-1]]
    m = re.match(r"^position\(\)\s*([<>]=?|=)\s*(\d+)$", pred)
    if m:
        op, num = m.group(1), int(m.group(2))
        out = []
        for i, n in enumerate(nodes, 1):
            if (op == "=" and i == num) or (op == ">" and i > num) or (op == ">=" and i >= num) or (op == "<" and i < num) or (op == "<=" and i <= num):
                out.append(n)
        return out
    m = re.match(r"^@([a-zA-Z0-9_:-]+)\s*=\s*['\"]([^'\"]*)['\"]$", pred)
    if m:
        k, v = m.group(1), m.group(2)
        return [n for n in nodes if n.attrib.get(k) == v]
    m = re.match(r"^contains\(\s*@([a-zA-Z0-9_:-]+)\s*,\s*['\"]([^'\"]*)['\"]\s*\)$", pred)
    if m:
        k, v = m.group(1), m.group(2)
        return [n for n in nodes if v in n.attrib.get(k, "")]
    m = re.match(r"^contains\(\s*(?:text\(\)|\.)\s*,\s*['\"]([^'\"]*)['\"]\s*\)$", pred)
    if m:
        v = m.group(1)
        return [n for n in nodes if v in n.full_text()]
    m = re.match(r"^@([a-zA-Z0-9_:-]+)$", pred)
    if m:
        k = m.group(1)
        return [n for n in nodes if k in n.attrib]
    return nodes


class _TreeBuilder(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.root = _HtmlNode("html")
        self.stack = [self.root]

    def handle_starttag(self, tag, attrs):
        tag_l = tag.lower()
        attr_map = {k.lower(): (v if v is not None else "") for k, v in attrs}
        node = _HtmlNode(tag_l, attr_map, parent=self.stack[-1])
        self.stack[-1].children.append(node)
        if tag_l not in _VOID_TAGS:
            self.stack.append(node)

    def handle_endtag(self, tag):
        tag_l = tag.lower()
        for i in range(len(self.stack) - 1, 0, -1):
            if self.stack[i].tag == tag_l:
                del self.stack[i:]
                break

    def handle_data(self, data):
        parent = self.stack[-1]
        if parent.children:
            parent.children[-1].tail_parts.append(data)
        else:
            parent.text_parts.append(data)


def _parse_html(content) -> _HtmlNode:
    if isinstance(content, bytes):
        content = content.decode("utf-8", errors="replace")
    builder = _TreeBuilder()
    builder.feed(str(content or ""))
    builder.close()
    return builder.root


def _install_lxml_and_bs4_shims():
    if "lxml.etree" not in sys.modules:
        try:
            import lxml.etree  # noqa: F401
        except Exception:
            lxml_pkg = types.ModuleType("lxml")
            etree_mod = types.ModuleType("lxml.etree")
            html_mod = types.ModuleType("lxml.html")
            etree_mod.HTML = _parse_html
            etree_mod.fromstring = _parse_html
            etree_mod.tostring = lambda node, encoding="unicode", method="html", **kw: (
                node.full_text() if method == "text" else str(node.full_text())
            )
            html_mod.fromstring = _parse_html
            lxml_pkg.etree = etree_mod
            lxml_pkg.html = html_mod
            sys.modules["lxml"] = lxml_pkg
            sys.modules["lxml.etree"] = etree_mod
            sys.modules["lxml.html"] = html_mod

    if "bs4" not in sys.modules:
        try:
            import bs4  # noqa: F401
        except Exception:
            bs4_mod = types.ModuleType("bs4")

            class _TagWrap:
                def __init__(self, node: _HtmlNode):
                    self._node = node

                @property
                def name(self):
                    return self._node.tag

                @property
                def attrs(self):
                    return self._node.attrib

                @property
                def text(self):
                    return self._node.full_text()

                def get_text(self, separator="", strip=False):
                    txt = separator.join(self._node.itertext())
                    return txt.strip() if strip else txt

                def get(self, key, default=None):
                    return self._node.attrib.get(key, default)

                def __getitem__(self, key):
                    return self._node.attrib[key]

                def find_all(self, name=None, attrs=None, class_=None, id=None, limit=None, **kw):
                    filters = dict(attrs or {})
                    if class_ is not None:
                        filters["class"] = class_
                    if id is not None:
                        filters["id"] = id
                    for k, v in kw.items():
                        filters[k.rstrip("_")] = v
                    out = []
                    for n in self._node.descendants():
                        if name and n.tag != str(name).lower():
                            continue
                        ok = True
                        for fk, fv in filters.items():
                            actual = n.attrib.get(fk, "")
                            if callable(fv):
                                if not fv(actual):
                                    ok = False
                                    break
                            elif fk == "class":
                                classes = actual.split()
                                if str(fv) not in classes and str(fv) != actual:
                                    ok = False
                                    break
                            elif actual != str(fv):
                                ok = False
                                break
                        if ok:
                            out.append(_TagWrap(n))
                            if limit and len(out) >= limit:
                                break
                    return out

                def find(self, name=None, attrs=None, class_=None, id=None, **kw):
                    res = self.find_all(name=name, attrs=attrs, class_=class_, id=id, limit=1, **kw)
                    return res[0] if res else None

                def select(self, selector: str):
                    # Basic tag / #id / .class / descendant CSS selector support
                    parts = [p.strip() for p in selector.split() if p.strip()]
                    nodes = [self._node]
                    for part in parts:
                        nxt = []
                        tag = None
                        req_id = None
                        req_classes = []
                        m = re.match(r"^([a-zA-Z0-9_-]+)?", part)
                        if m and m.group(1):
                            tag = m.group(1).lower()
                        id_m = re.search(r"#([a-zA-Z0-9_-]+)", part)
                        if id_m:
                            req_id = id_m.group(1)
                        req_classes = re.findall(r"\.([a-zA-Z0-9_-]+)", part)
                        for root in nodes:
                            for d in root.descendants():
                                if tag and d.tag != tag:
                                    continue
                                if req_id and d.attrib.get("id") != req_id:
                                    continue
                                if req_classes:
                                    cls_set = set(d.attrib.get("class", "").split())
                                    if not all(c in cls_set for c in req_classes):
                                        continue
                                nxt.append(d)
                        nodes = nxt
                    return [_TagWrap(n) for n in nodes]

                def select_one(self, selector: str):
                    res = self.select(selector)
                    return res[0] if res else None

            class BeautifulSoup(_TagWrap):
                def __init__(self, markup="", features="html.parser", **kw):
                    super().__init__(_parse_html(markup))

            bs4_mod.BeautifulSoup = BeautifulSoup
            sys.modules["bs4"] = bs4_mod


# ---------------------------------------------------------------------------
# Spider host state & compatibility shims
# ---------------------------------------------------------------------------
class _ProxyHostAdapter:
    def __init__(self):
        self._tls = threading.local()

    def set_base(self, base_url: str):
        self._tls.base_url = base_url or ""

    def proxy_url(self, params=None, local=True, legacy=False):
        base = getattr(self._tls, "base_url", "") or "http://127.0.0.1:9978/proxy?do=py"
        if not params:
            return base
        if isinstance(params, dict):
            q = urlencode(params)
            sep = "&" if "?" in base else "?"
            return f"{base}{sep}{q}" if q else base
        return base


_PROXY_HOST = _ProxyHostAdapter()


def _install_requests_fallback():
    if "requests" in sys.modules:
        return
    try:
        import requests  # noqa: F401
        return
    except Exception:
        pass
    import urllib.request
    import urllib.error
    import urllib.parse

    req_mod = types.ModuleType("requests")

    class _Response:
        def __init__(self, status_code: int, headers: dict[str, str], content: bytes, url: str):
            self.status_code = status_code
            self.headers = headers
            self.content = content
            self.url = url
            self.encoding = "utf-8"

        @property
        def text(self) -> str:
            return self.content.decode(self.encoding or "utf-8", errors="replace")

        def json(self):
            return json.loads(self.text)

    def _do_request(method: str, url: str, params=None, data=None, json_body=None, headers=None, timeout=15, **kw):
        if params:
            sep = "&" if "?" in url else "?"
            url = f"{url}{sep}{urllib.parse.urlencode(params)}"
        req_headers = dict(headers or {})
        body = None
        if json_body is not None:
            body = json.dumps(json_body).encode("utf-8")
            req_headers.setdefault("Content-Type", "application/json")
        elif data is not None:
            if isinstance(data, dict):
                body = urllib.parse.urlencode(data).encode("utf-8")
                req_headers.setdefault("Content-Type", "application/x-www-form-urlencoded")
            elif isinstance(data, bytes):
                body = data
            else:
                body = str(data).encode("utf-8")
        request = urllib.request.Request(url, data=body, headers=req_headers, method=method.upper())
        try:
            with urllib.request.urlopen(request, timeout=timeout or 15) as resp:
                return _Response(resp.status, dict(resp.headers.items()), resp.read(), resp.geturl())
        except urllib.error.HTTPError as err:
            return _Response(err.code, dict(err.headers.items()) if err.headers else {}, err.read(), url)

    class Session:
        def __init__(self):
            self.headers: dict[str, str] = {}

        def request(self, method: str, url: str, headers=None, **kw):
            merged = dict(self.headers)
            if headers:
                merged.update(headers)
            return _do_request(method, url, headers=merged, **kw)

        def get(self, url: str, **kw):
            return self.request("GET", url, **kw)

        def post(self, url: str, **kw):
            return self.request("POST", url, **kw)

    req_mod.request = _do_request
    req_mod.get = lambda url, **kw: _do_request("GET", url, **kw)
    req_mod.post = lambda url, **kw: _do_request("POST", url, **kw)
    req_mod.Session = Session
    sys.modules["requests"] = req_mod


def _install_spider_base_shims():
    _install_requests_fallback()
    import base.spider as spider_mod

    spider_mod._HOST = _PROXY_HOST
    if not hasattr(spider_mod.Spider, "getDependence"):
        spider_mod.Spider.getDependence = lambda self: []
    if not hasattr(spider_mod.Spider, "loadSpider"):
        spider_mod.Spider.loadSpider = lambda self, name: None
    if not hasattr(spider_mod.Spider, "setCache"):
        spider_mod.Spider.setCache = lambda self, key, value: None
    if not hasattr(spider_mod.Spider, "getCache"):
        spider_mod.Spider.getCache = lambda self, key: None

    if "base.localProxy" not in sys.modules:
        lp_mod = types.ModuleType("base.localProxy")

        class Proxy:
            @staticmethod
            def getUrl():
                return _PROXY_HOST.proxy_url()

        lp_mod.Proxy = Proxy
        sys.modules["base.localProxy"] = lp_mod


_SHIMS_READY = False
_SHIM_LOCK = threading.Lock()


def _ensure_shims():
    global _SHIMS_READY
    if _SHIMS_READY:
        return
    with _SHIM_LOCK:
        if _SHIMS_READY:
            return
        _install_crypto_shim()
        _install_lxml_and_bs4_shims()
        _install_spider_base_shims()
        _install_quiet_warnings()
        _harden_requests_library()
        _install_urllib_capture()
        _install_output_capture()
        _SHIMS_READY = True


def warm_up():
    """把 shims / requests 的导入成本提前到运行时初始化阶段。

    以前这些都压在该源第一次 detailContent 上：用户点进详情页才开始 import
    requests + urllib3（Android 上冷导入要一两秒），叠加站点请求就成了「点进去
    半天不出海报」。宿主可以在后台线程先调一次本函数，真正的调用就不用再等。
    必须在 _tvbox_net 模块注册之后调用，否则桥会判成不可用并永久降级。
    """
    started = time.time()
    try:
        _ensure_shims()
        return json.dumps(
            {"ok": True, "ms": int((time.time() - started) * 1000)}, ensure_ascii=False
        )
    except Exception as exc:
        return json.dumps(
            {"ok": False, "error": f"{type(exc).__name__}: {exc}"}, ensure_ascii=False
        )


def _make_exc_tracer(script_path):
    """只跟踪脚本自己的帧，把「被 except 吞掉」的异常也记下来。

    <p>脚本里常见写法是 {@code try: ... except Exception: return self.host}，
    异常既不打印也不外抛，宿主侧只能看到「返回了站点根地址」。这个跟踪器在
    异常经过脚本帧时（无论后面是否被 catch）记一行「类型: 消息 @ 文件:行 源码」，
    从而能分清是缺模块、属性不对、还是某个请求报错。</p>
    """
    try:
        target = os.path.abspath(script_path) if script_path else ""
    except Exception:
        target = ""

    def tracer(frame, event, arg):
        if event == "call":
            try:
                frame_file = os.path.abspath(frame.f_code.co_filename)
            except Exception:
                frame_file = ""
            return tracer if (target and frame_file == target) else None
        if event == "exception":
            try:
                exc_type, exc_value, exc_tb = arg
                where = ""
                try:
                    frames = traceback.extract_tb(exc_tb)
                    if frames:
                        last = frames[-1]
                        where = "%s:%s" % (os.path.basename(last.filename), last.lineno)
                        if last.line:
                            where += " " + last.line.strip()[:70]
                except Exception:
                    pass
                _note_exc("%s: %s" % (getattr(exc_type, "__name__", str(exc_type)), exc_value),
                          where)
            except Exception:
                pass
        return tracer

    return tracer


class _SpiderEntry:
    def __init__(self, instance, script_path: str, proxy_base: str):
        self.instance = instance
        self.script_path = script_path
        self.proxy_base = proxy_base
        self.lock = threading.RLock()


MAX_SPIDERS = 24
_SPIDERS: dict[str, _SpiderEntry] = {}
_SPIDERS_LOCK = threading.Lock()
_LOAD_LOCK = threading.RLock()


def _load_spider_instance(site_key: str, script_path: str, ext_json: str, proxy_base: str):
    with _LOAD_LOCK:
        _ensure_shims()
        script_dir = os.path.dirname(os.path.abspath(script_path))
        if script_dir and script_dir not in sys.path:
            sys.path.insert(0, script_dir)
        mod_name = f"_mm_spider_{hashlib.sha256((site_key + ':' + script_path).encode('utf-8')).hexdigest()[:16]}"
        spec = importlib.util.spec_from_file_location(mod_name, script_path)
        if spec is None or spec.loader is None:
            raise RuntimeError(f"Cannot load Python spider module: {script_path}")
        module = importlib.util.module_from_spec(spec)
        sys.modules[mod_name] = module
        spec.loader.exec_module(module)

        import base.spider as spider_mod

        spider_cls = getattr(module, "Spider", None)
        if not inspect.isclass(spider_cls):
            for _, obj in inspect.getmembers(module, inspect.isclass):
                if obj is not spider_mod.Spider and issubclass(obj, spider_mod.Spider):
                    spider_cls = obj
                    break
        if not inspect.isclass(spider_cls):
            raise RuntimeError("Python source does not define a Spider class")

        _PROXY_HOST.set_base(proxy_base)
        instance = spider_cls()
        if hasattr(instance, "init") and callable(instance.init):
            sig = inspect.signature(instance.init)
            if len(sig.parameters) == 0:
                instance.init()
            else:
                instance.init(ext_json or "")
        return _SpiderEntry(instance, script_path, proxy_base)


def _get_or_create(site_key: str, script_path: str, ext_json: str, proxy_base: str) -> _SpiderEntry:
    with _SPIDERS_LOCK:
        entry = _SPIDERS.get(site_key)
        if entry is not None and entry.script_path == script_path:
            if proxy_base:
                entry.proxy_base = proxy_base
            # Touch LRU order
            del _SPIDERS[site_key]
            _SPIDERS[site_key] = entry
            return entry
    created = _load_spider_instance(site_key, script_path, ext_json, proxy_base)
    evicted: list[_SpiderEntry] = []
    with _SPIDERS_LOCK:
        prev = _SPIDERS.pop(site_key, None)
        if prev is not None and prev is not created:
            evicted.append(prev)
        _SPIDERS[site_key] = created
        while len(_SPIDERS) > MAX_SPIDERS:
            oldest_key = next(iter(_SPIDERS))
            if oldest_key == site_key:
                break
            old_entry = _SPIDERS.pop(oldest_key, None)
            if old_entry is not None:
                evicted.append(old_entry)
    for old_entry in evicted:
        destroy = getattr(old_entry.instance, "destroy", None)
        if callable(destroy):
            try:
                destroy()
            except Exception:
                pass
    return created


def _encode_result(val) -> str:
    if val is None:
        return "{}"
    if isinstance(val, str):
        return val
    return json.dumps(val, ensure_ascii=False)


def call_spider(
    site_key: str,
    script_path: str,
    ext_json: str,
    proxy_base: str,
    method_name: str,
    args_json: str,
) -> str:
    try:
        # 诊断不需要加载实例：实例加载失败时恰恰最需要看它
        if method_name == "__diag__":
            return json.dumps({"ok": True, "data": _diagnostics_json()}, ensure_ascii=False)
        entry = _get_or_create(site_key, script_path, ext_json, proxy_base)
        args = json.loads(args_json) if args_json else []
        if not isinstance(args, list):
            args = [args]
        with entry.lock:
            _PROXY_HOST.set_base(entry.proxy_base)
            if method_name == "init":
                return json.dumps({"ok": True, "data": "ok"}, ensure_ascii=False)
            fn = getattr(entry.instance, method_name, None)
            if fn is None and method_name == "action":
                return json.dumps({"ok": False, "error": "Spider does not implement action"}, ensure_ascii=False)
            if not callable(fn):
                return json.dumps({"ok": False, "error": f"Missing spider method: {method_name}"}, ensure_ascii=False)
            # Match argument arity gently for 2-arg vs 3-arg searchContent(key, quick[, pg])
            try:
                sig = inspect.signature(fn)
                has_varargs = any(p.kind == inspect.Parameter.VAR_POSITIONAL for p in sig.parameters.values())
                if not has_varargs and len(args) > len(sig.parameters):
                    args = args[:len(sig.parameters)]
            except Exception:
                pass
            previous_tracer = None
            try:
                previous_tracer = sys.gettrace()
                sys.settrace(_make_exc_tracer(script_path))
            except Exception:
                previous_tracer = None
            try:
                res = fn(*args)
            finally:
                try:
                    sys.settrace(previous_tracer)
                except Exception:
                    pass
            return json.dumps({"ok": True, "data": _encode_result(res)}, ensure_ascii=False)
    except Exception as exc:
        return json.dumps({"ok": False, "error": f"{type(exc).__name__}: {exc}"}, ensure_ascii=False)


def call_proxy(site_key: str, params_json: str) -> str:
    try:
        with _SPIDERS_LOCK:
            entry = _SPIDERS.get(site_key)
        if entry is None:
            return json.dumps({"ok": False, "error": "Python spider session not active"}, ensure_ascii=False)
        params = json.loads(params_json) if params_json else {}
        with entry.lock:
            _PROXY_HOST.set_base(entry.proxy_base)
            fn = getattr(entry.instance, "localProxy", None) or getattr(entry.instance, "proxy", None)
            if not callable(fn):
                return json.dumps({"ok": False, "error": "Spider has no localProxy"}, ensure_ascii=False)
            result = fn(params)
            if not isinstance(result, (list, tuple)) or len(result) < 3:
                return json.dumps({"ok": False, "error": "Invalid localProxy return value"}, ensure_ascii=False)
            code = int(result[0])
            mime = str(result[1] or "application/octet-stream")
            raw_body = result[2]
            headers = result[3] if len(result) > 3 and isinstance(result[3], dict) else {}
            if isinstance(raw_body, bytes):
                body_bytes = raw_body
            elif isinstance(raw_body, bytearray):
                body_bytes = bytes(raw_body)
            elif raw_body is None:
                body_bytes = b""
            else:
                body_bytes = str(raw_body).encode("utf-8")
            return json.dumps(
                {
                    "ok": True,
                    "code": code,
                    "mime": mime,
                    "body_b64": base64.b64encode(body_bytes).decode("ascii"),
                    "headers": {str(k): str(v) for k, v in headers.items()},
                },
                ensure_ascii=False,
            )
    except Exception as exc:
        return json.dumps({"ok": False, "error": f"{type(exc).__name__}: {exc}"}, ensure_ascii=False)


def release_spider(site_key: str) -> None:
    with _SPIDERS_LOCK:
        entry = _SPIDERS.pop(site_key, None)
    if entry is not None:
        destroy = getattr(entry.instance, "destroy", None)
        if callable(destroy):
            try:
                destroy()
            except Exception:
                pass


def _stdio_loop():
    """Line-delimited JSON-RPC bridge for Desktop Flutter (Windows/macOS/Linux)."""
    for raw_line in sys.stdin:
        line = raw_line.strip()
        if not line:
            continue
        req_id = ""
        try:
            req = json.loads(line)
            req_id = str(req.get("id", ""))
            op = req.get("op", "")
            if op == "ping":
                resp = {"id": req_id, "ok": True, "version": sys.version.split()[0]}
            elif op == "call":
                raw = call_spider(
                    str(req.get("siteKey", "")),
                    str(req.get("scriptPath", "")),
                    str(req.get("ext", "")),
                    str(req.get("proxyBase", "")),
                    str(req.get("method", "")),
                    json.dumps(req.get("args", []), ensure_ascii=False),
                )
                parsed = json.loads(raw)
                parsed["id"] = req_id
                resp = parsed
            elif op == "proxy":
                raw = call_proxy(
                    str(req.get("siteKey", "")),
                    json.dumps(req.get("params", {}), ensure_ascii=False),
                )
                parsed = json.loads(raw)
                parsed["id"] = req_id
                resp = parsed
            elif op == "release":
                release_spider(str(req.get("siteKey", "")))
                resp = {"id": req_id, "ok": True}
            elif op == "quit":
                resp = {"id": req_id, "ok": True}
                sys.stdout.write(json.dumps(resp, ensure_ascii=False) + "\n")
                sys.stdout.flush()
                break
            else:
                resp = {"id": req_id, "ok": False, "error": f"Unknown op: {op}"}
        except Exception as exc:
            resp = {"id": req_id, "ok": False, "error": f"{type(exc).__name__}: {exc}"}
        sys.stdout.write(json.dumps(resp, ensure_ascii=False) + "\n")
        sys.stdout.flush()


if __name__ == "__main__":
    if "--stdio" in sys.argv:
        _stdio_loop()
