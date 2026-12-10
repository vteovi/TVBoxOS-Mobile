"""Spider base class shared by .py sources.

<p>这里同时兼容两代 Python 源的写法：</p>
<ul>
  <li>fongmi / catvod 系（主流 .py 源）：{@code regStr(src, reg)}、{@code postJson}、
      {@code xpText}、{@code loadModule}，以及带 cookies/verify/stream 的 {@code fetch}。</li>
  <li>TVBox 原版系：{@code regStr(reg, src)}，额外用 {@code proxyUrl} / {@code page}。</li>
</ul>
<p>以前这里只实现了 TVBox 那一套，fongmi 风格的源一加载就会在 {@code regStr} 上
把 HTML 当正则、把正则当 HTML，或者直接 {@code AttributeError: postJson}，
表现就是「源识别不了」。现在以 fongmi 的签名为准，再对 {@code regStr} 做参数
顺序的自适应，两代源都能跑。</p>
"""
import json
import re

import requests

# 正则元字符：用来判断两个参数里哪个才是 pattern
_REG_HINT = re.compile(r"[\\\[\](){}|*+?^$]")

# 由 android_runner 注入（proxyUrl 拼本地代理地址用）；直接 import 本模块时可能为空
_HOST = None


class Spider:
    def __init__(self):
        self.extend = ""

    def init(self, extend=""):
        self.extend = extend

    # -- 元信息 ------------------------------------------------------------
    def getName(self):
        return self.__class__.__name__

    def getDependence(self):
        return []

    # -- 文本工具 ----------------------------------------------------------
    def regStr(self, src, reg=None, group=1):
        """两种调用顺序都吃：fongmi 的 (src, reg) 与老 TVBox 的 (reg, src)。

        <p>判据很朴素但够用：pattern 通常比被匹配的文本短得多，且带正则元字符。
        两个参数长度接近时按 fongmi 顺序处理。</p>
        """
        if reg is None:
            return ""
        if isinstance(src, str) and isinstance(reg, str):
            if len(src) < len(reg):
                swap = (len(reg) > 300 and len(src) < 200) or (
                    bool(_REG_HINT.search(src)) and not _REG_HINT.search(reg)
                )
                if swap:
                    src, reg = reg, src
        found = re.search(reg, src)
        return "" if found is None else found.group(group)

    def str2json(self, value):
        return json.loads(value)

    def json2str(self, value):
        return json.dumps(value, ensure_ascii=False)

    def cleanText(self, src):
        clean = re.sub(
            "[\U0001F600-\U0001F64F\U0001F300-\U0001F5FF"
            "\U0001F680-\U0001F6FF\U0001F1E0-\U0001F1FF]", "", src
        )
        return clean

    def removeHtmlTags(self, src):
        return re.sub(r"<.*?>", "", src)

    def log(self, message):
        print(json.dumps(message, ensure_ascii=False)
              if isinstance(message, (dict, list)) else str(message))

    # -- HTML --------------------------------------------------------------
    def html(self, content):
        from lxml import etree
        return etree.HTML(content)

    def xpText(self, root, expr):
        ele = root.xpath(expr)
        if len(ele) == 0:
            return ""
        return ele[0]

    def loadModule(self, name, path):
        from importlib.machinery import SourceFileLoader
        return SourceFileLoader(name, path).load_module()

    # -- HTTP --------------------------------------------------------------
    def fetch(self, url, cookies=None, headers=None, timeout=5, verify=True,
              stream=False, allow_redirects=True, **kwargs):
        rsp = requests.get(url, cookies=cookies, headers=headers, timeout=timeout,
                           verify=verify, stream=stream,
                           allow_redirects=allow_redirects, **kwargs)
        rsp.encoding = "utf-8"
        return rsp

    def post(self, url, data, cookies=None, headers=None, timeout=5, verify=True,
             stream=False, allow_redirects=True, **kwargs):
        rsp = requests.post(url, data=data, cookies=cookies, headers=headers,
                            timeout=timeout, verify=verify, stream=stream,
                            allow_redirects=allow_redirects, **kwargs)
        rsp.encoding = "utf-8"
        return rsp

    def postJson(self, url, json, cookies=None, headers=None, timeout=5, verify=True,
                 stream=False, allow_redirects=True, **kwargs):
        rsp = requests.post(url, json=json, cookies=cookies, headers=headers,
                            timeout=timeout, verify=verify, stream=stream,
                            allow_redirects=allow_redirects, **kwargs)
        rsp.encoding = "utf-8"
        return rsp

    # -- 本地代理 ----------------------------------------------------------
    def getProxyUrl(self, params=None, local=True):
        return _HOST.proxy_url(params, local, legacy=True) if _HOST else ""

    def proxyUrl(self, params=None, local=True):
        return _HOST.proxy_url(params, local) if _HOST else ""

    # -- 分页工具 ----------------------------------------------------------
    @staticmethod
    def page(items, pg, limit, total=None):
        if isinstance(limit, bool) or not isinstance(limit, int) or limit < 1:
            raise ValueError("page requires a positive limit")
        page = max(1, int(pg))
        if total is None:
            total = len(items)
            start = (page - 1) * limit
            items = items[start:start + limit]
        if isinstance(total, bool) or not isinstance(total, int) or total < 0:
            raise ValueError("page requires a nonnegative total")
        pages = max(1, (total + limit - 1) // limit)
        return dict(list=items, page=page, pagecount=pages, limit=limit, total=total)

    # -- 入口（源没实现时给出明确错误，而不是静默返回 None）------------------
    def homeContent(self, filter):
        raise NotImplementedError("Python Spider is missing homeContent")

    def homeVideoContent(self):
        raise NotImplementedError("Python Spider is missing homeVideoContent")

    def categoryContent(self, tid, pg, filter, extend):
        raise NotImplementedError("Python Spider is missing categoryContent")

    def detailContent(self, ids):
        raise NotImplementedError("Python Spider is missing detailContent")

    def searchContent(self, key, quick, pg="1"):
        raise NotImplementedError("Python Spider is missing searchContent")

    def playerContent(self, flag, id, vipFlags):
        raise NotImplementedError("Python Spider is missing playerContent")

    # Do not declare localProxy/proxy: an inherited stub must not hide the other
    # real entrypoint supplied by a source.
