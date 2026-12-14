"""最小 WebDAV 客户端：只实现备份所需的 ``MKCOL / PROPFIND / PUT / MOVE / GET``。

行为与 Android `data/backup/WebDavBackupClient.kt` 对齐，包括安全边界：

* 只允许 **HTTPS**，且 URL 里不得内嵌账号、query 或 fragment；
* **不跟随重定向**（坚果云若给出 3xx，直接报错让用户填写最终地址，避免凭据被带到别的主机）；
* 远端目录名只允许 ``[A-Za-z0-9._-]``，显式拒绝 ``.`` / ``..``；
* 上传先写 ``.uploading`` 临时名，成功后再 ``MOVE`` 成正式名，``Overwrite: F`` 不覆盖旧备份；
* 下载先看 ``Content-Length``，再边下边计数，超过 512 MB 立即中止并删除半成品。
"""
from __future__ import annotations

import os
import re
import time
from dataclasses import dataclass
from email.utils import parsedate_to_datetime
from urllib.parse import quote, unquote, urlparse
from xml.etree import ElementTree

import requests

from .. import __version__

MAX_BACKUP_BYTES = 512 * 1024 * 1024
DAV = "{DAV:}"

#: **必须**显式设置，且必须跟着发布版本走。
#:
#: 3.2.2 定位过一个缺陷：同步请求没带 UA，urllib/requests 的默认值被数据源前面
#: 的网关拦掉，而拦截响应往往**不是 JSON**，于是只能看到状态码、被误翻成
#: 「凭据无效」。所以 UA 从 `__version__` 派生而不是写死一处——两端各自的
#: 测试也会断言它的确切值，任何一端忘了更新都会当场失败。
USER_AGENT = f"CardWallet/{__version__}"
FOLDER_SEGMENT_RX = re.compile(r"^[A-Za-z0-9._-]+$")
REMOTE_NAME_RX = re.compile(r"^CardWallet-[A-Za-z0-9._-]+\.cwbackup$")

#: MKCOL 后的重试次数与退避步长（秒）。
#:
#: 2026-09-17 在真实坚果云上定位：它会对**连续快速**的 MKCOL 回 409
#: `AncestorsNotFound`（消息里明说父路径在 `dir_objects` 里找不到），即使父级
#: 刚刚返回过 201；而且**同一轮建目录里不同层级的表现还不一样**——实测
#: `ensure_folders` 建完用户目录后，紧接着建 `Manifest` / `Changes` 常常成功，
#: `Snapshots` 却失败，下次运行又可能换一个。手动逐级建、每级之间隔几百毫秒，
#: 全部成功。所以**状态码在这里不可信**，唯一可靠的判据是
#: `PROPFIND Depth:0` 能不能查到。
#:
#: 重试预算按最坏情况给：4 次重试、退避 0.6/1.2/1.8/2.4 秒，累计等待约 6 秒。
#: 宁可首次绑定慢几秒，也不要让「测试连接刚通过、同步立刻报目录创建失败」——
#: 后者用户完全无从下手，而且**每一个新用户第一次同步都会撞上**。
MKCOL_409_RETRIES = 4
MKCOL_409_BACKOFF = 0.6

#: `MOVE` 发布文件时对 409 的重试次数与退避（秒）。
#:
#: 坚果云对 `MOVE` 的 409 有**两种不同成因**，[WebDavFolder.publish] 里分别处理：
#:
#: 1. **目录刚建好、索引还没建好** —— 表现是 `PUT` 201 之后 `MOVE` 409，退避
#:    重试几百毫秒就能过。这是本预算存在的原因。
#: 2. **目标文件已存在** —— 坚果云不接受 `MOVE` 覆盖，回 409 且**重试永远无效**。
#:    这个不是时间问题，靠重试解决不了，必须「先 DELETE 目标再 MOVE」。
#:
#: 因为同码不同因，光看状态码无法区分；`publish` 用「先 PROPFIND 判存在」来分流。
#: 只对成因 1 重试即可，成因 2 在重试前就被消除了。
MOVE_409_RETRIES = 4
MOVE_409_BACKOFF = 0.4

#: 同步树里的文件名白名单。比 `REMOTE_NAME_RX` 宽（要容纳 `12-500.cwchange`
#: 与 `manifest.cwsync`），但**同样禁止** `/`、`\`、`..` 和控制字符——
#: 远端文件名是外部输入，不校验就等于把路径穿越的入口留给云端。
SAFE_FILE_RX = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")

PROPFIND_BODY = (
    '<?xml version="1.0" encoding="utf-8"?>'
    '<d:propfind xmlns:d="DAV:"><d:prop>'
    "<d:getcontentlength/><d:getlastmodified/>"
    "</d:prop></d:propfind>"
)


class WebDavError(RuntimeError):
    """所有 WebDAV 失败的统一异常；消息面向用户，不含凭据。"""


@dataclass(frozen=True)
class RemoteBackup:
    name: str
    bytes: int
    modified_at_ms: int

    @property
    def modified_at(self) -> str:
        import datetime
        if not self.modified_at_ms:
            return "未知"
        return datetime.datetime.fromtimestamp(
            self.modified_at_ms / 1000, tz=datetime.timezone.utc
        ).astimezone().strftime("%Y-%m-%d %H:%M:%S")


@dataclass(frozen=True)
class WebDavSettings:
    server_url: str = "https://dav.jianguoyun.com/dav/"
    remote_folder: str = "CardWallet/Backups"
    username: str = ""
    app_password: str = ""

    def masked(self) -> dict:
        return {
            "server_url": self.server_url,
            "remote_folder": self.remote_folder,
            "username": self.username,
            "app_password": "••••••" if self.app_password else "",
        }


def _error_text(code: int) -> str:
    if code in (401, 403):
        return "认证失败，请检查坚果云账号和第三方应用密码"
    if code == 404:
        return "WebDAV 地址或远端目录不存在"
    if code == 409:
        return "远端目录创建失败"
    if code == 412:
        return "同名备份已存在，请稍后重试"
    if code == 423:
        return "云端文件被锁定，请稍后重试"
    if code == 429:
        return "请求过于频繁，云端已限流，请稍后重试"
    if code == 503:
        # 坚果云在密集请求下会回 503。**必须与目录问题区分开**：这条文案会被
        # `_ensure_one` 拼进「目录 X 创建后仍无法访问」的句子里，若这里也写
        # 「目录」，用户会去检查目录名和权限——而真正的原因是限流，等一会儿就好。
        return "云端暂时不可用（HTTP 503，通常是请求过于频繁被限流），请稍后重试"
    if code == 507:
        return "云端存储空间不足"
    if 500 <= code <= 599:
        return f"云端服务异常（HTTP {code}），请稍后重试"
    if 300 <= code <= 399:
        return "服务器返回重定向，请填写最终 HTTPS 地址"
    return f"WebDAV 请求失败（HTTP {code}）"


def _is_transient_status(code: int) -> bool:
    """这个状态码表示「稍后会好」，而不是「请求本身有问题」。

    用途是把**可重试的服务端状态**与**需要用户介入的状态**分开，好让错误文案
    指向正确的动作。限流（503/429）和服务端 5xx 属于前者——重试就行；
    403/404/409 属于后者——重试不会好，得改配置或改代码。
    """
    return code in (429, 502, 503, 504) or 500 <= code <= 599


def normalized_base(server_url: str) -> str:
    raw = (server_url or "").strip()
    parsed = urlparse(raw)
    if (parsed.scheme or "").lower() != "https":
        raise WebDavError("服务器地址必须是有效的 HTTPS WebDAV 地址")
    if not parsed.hostname or parsed.username or parsed.password:
        raise WebDavError("服务器地址必须是有效的 HTTPS WebDAV 地址")
    if parsed.query or parsed.fragment:
        raise WebDavError("服务器地址必须是有效的 HTTPS WebDAV 地址")
    return raw.rstrip("/") + "/"


def safe_segments(remote_folder: str) -> list[str]:
    segments = [s for s in (remote_folder or "").strip("/").split("/") if s.strip()]
    if not segments:
        raise WebDavError("远端目录不能为空")
    for seg in segments:
        if not FOLDER_SEGMENT_RX.match(seg) or seg in (".", ".."):
            raise WebDavError("远端目录只能包含字母、数字、点、短横线和下划线")
    return segments


class WebDavClient:
    """一次实例服务一批操作；`session` 可注入以复用连接或做测试替身。"""

    def __init__(self, settings: WebDavSettings, *, timeout=(12, 30),
                 session: requests.Session | None = None) -> None:
        self.settings = settings
        self.timeout = timeout
        self.session = session or requests.Session()
        self.session.trust_env = False  # 不继承系统代理，避免凭据被中间人转发

    # ------------------------------------------------------------- 路径

    def base(self) -> str:
        return normalized_base(self.settings.server_url)

    def folder_url(self) -> str:
        segs = safe_segments(self.settings.remote_folder)
        return self.base() + "/".join(quote(s) for s in segs) + "/"

    def child_url(self, name: str) -> str:
        return self.folder_url() + quote(name)

    # ------------------------------------------------------------- 请求

    def _require_credentials(self) -> None:
        if not self.settings.username.strip() or not self.settings.app_password:
            raise WebDavError("请填写账号和应用密码")

    def request(self, url: str, method: str, *, headers: dict | None = None,
                data=None, stream: bool = False) -> requests.Response:
        self._require_credentials()
        # 必须与 Android 完全一致，且随发布版本走。坚果云前面的网关会按 UA 策略
        # 拦截请求；写死成旧版本会让「测试连接」和正式同步走到不同的服务端路径。
        # 因此 UA 从 `__version__` 派生——写死就是等着下一次发布时忘记改它。
        merged = {"User-Agent": USER_AGENT, "Authorization": self._auth_header()}
        merged.update(headers or {})
        try:
            return self.session.request(
                method, url, headers=merged, data=data,
                timeout=self.timeout, allow_redirects=False, stream=stream,
            )
        except requests.Timeout as exc:
            raise WebDavError("连接超时，请检查网络或稍后重试") from exc
        except requests.RequestException as exc:
            raise WebDavError(f"网络请求失败：{type(exc).__name__}") from exc

    def _auth_header(self) -> str:
        import base64
        raw = f"{self.settings.username}:{self.settings.app_password}".encode("utf-8")
        return "Basic " + base64.b64encode(raw).decode("ascii")

    # ----------------------------------------------------------- 操作

    def ensure_folders(self) -> None:
        """建出配置里的远端目录（逐级）。

        **委托给 `WebDavFolder._ensure_one`，不自己重写一遍建目录逻辑。**

        这两处曾经各写一份，于是修 `WebDavFolder` 的时候漏了这份，同一个
        「限流被错报成目录问题」的文案缺陷在这里又复现了一次——回归测试
        `test_rate_limit_is_not_reported_as_a_folder_problem` 抓到的正是这个。
        判据、重试预算、错误文案只该有一份实现。
        """
        current = self.base()
        # 构造一个「空 segments」的 folder，它只为拿到 `_ensure_one`；
        # 路径由下面显式拼好传入，不依赖 folder 自己的 segments。
        helper = WebDavFolder(self)
        for seg in safe_segments(self.settings.remote_folder):
            current += quote(seg) + "/"
            helper._ensure_one(current, seg)          # noqa: SLF001 - 同类内部复用

    def _folder_exists(self, url: str) -> bool:
        resp = self.request(url, "PROPFIND", headers={"Depth": "0",
                            "Content-Type": "application/xml; charset=utf-8"},
                            data=PROPFIND_BODY.encode("utf-8"))
        try:
            return resp.status_code == 207 or 200 <= resp.status_code < 300
        finally:
            resp.close()

    def test(self) -> None:
        """连通性 + 认证检查。"""
        self.ensure_folders()
        resp = self.request(self.folder_url(), "PROPFIND",
                            headers={"Depth": "0", "Content-Type": "application/xml; charset=utf-8"},
                            data=PROPFIND_BODY.encode("utf-8"))
        resp.close()
        if not (200 <= resp.status_code < 300 or resp.status_code == 207):
            raise WebDavError(_error_text(resp.status_code))

    def list(self) -> list[RemoteBackup]:
        self.ensure_folders()
        resp = self.request(self.folder_url(), "PROPFIND",
                            headers={"Depth": "1", "Content-Type": "application/xml; charset=utf-8"},
                            data=PROPFIND_BODY.encode("utf-8"))
        try:
            if not (resp.status_code == 207 or 200 <= resp.status_code < 300):
                raise WebDavError(_error_text(resp.status_code))
            items = parse_propfind(resp.content)
        finally:
            resp.close()
        backups = [i for i in items if i.name.endswith(".cwbackup")]
        backups.sort(key=lambda i: i.modified_at_ms, reverse=True)
        return backups

    def upload(self, source_path: str, file_name: str) -> None:
        if not REMOTE_NAME_RX.match(file_name):
            raise WebDavError("备份文件名不合法")
        self.ensure_folders()
        temporary = file_name + ".uploading"
        size = os.path.getsize(source_path)

        with open(source_path, "rb") as fh:
            resp = self.request(
                self.child_url(temporary), "PUT",
                headers={"Content-Type": "application/octet-stream",
                         "Content-Length": str(size)},
                data=fh,
            )
        resp.close()
        if not (200 <= resp.status_code < 300):
            raise WebDavError(_error_text(resp.status_code))

        # 发布走与 [WebDavFolder.put] 完全相同的重试路径：目录刚建好时 `MOVE`
        # 会短暂回 409，不重试就会永远发不出去。临时构造一个「空 segments」的
        # folder——它的 `folder_url()` 就是配置目录本身，正是文件所在之处。
        WebDavFolder(self).publish(temporary, file_name, overwrite=False)

    def download(self, name: str, destination: str) -> int:
        """流式下载；任何异常都会删掉半成品，绝不留残缺文件。"""
        if not REMOTE_NAME_RX.match(name):
            raise WebDavError("远端文件名无效")
        resp = self.request(self.child_url(name), "GET", stream=True)
        try:
            if resp.status_code != 200:
                raise WebDavError(_error_text(resp.status_code))
            declared = resp.headers.get("Content-Length")
            if declared is not None and declared.isdigit() and int(declared) > MAX_BACKUP_BYTES:
                raise WebDavError("云端备份超过 512 MB，已取消下载")

            os.makedirs(os.path.dirname(os.path.abspath(destination)) or ".", exist_ok=True)
            copied = 0
            try:
                with open(destination, "wb") as out:
                    for chunk in resp.iter_content(chunk_size=256 * 1024):
                        if not chunk:
                            continue
                        copied += len(chunk)
                        if copied > MAX_BACKUP_BYTES:
                            raise WebDavError("云端备份超过 512 MB，已取消下载")
                        out.write(chunk)
                # 传输被截断时必须立刻发现，不能把半截文件当成完整备份去解密
                if declared is not None and declared.isdigit() and copied != int(declared):
                    raise WebDavError(
                        f"下载不完整（收到 {copied} 字节，服务器声明 {declared} 字节）"
                    )
            except requests.RequestException as exc:
                # 服务端提前断开 / 读超时：同样是「下载不完整」，要给出可读原因
                if os.path.exists(destination):
                    os.remove(destination)
                raise WebDavError(
                    f"下载中断（已收到 {copied} 字节）：{type(exc).__name__}"
                ) from exc
            except BaseException:
                if os.path.exists(destination):
                    os.remove(destination)
                raise
        finally:
            resp.close()
        return copied


class WebDavFolder:
    """同步树里的一个子目录（如 `CardWallet/Changes/<deviceId>/`）。

    复用 [WebDavClient] 的全部安全边界（HTTPS、不跟随重定向、不继承代理、
    凭据只在 Basic 头里、错误信息不含凭据），只补上同步需要的四个动作：
    建目录、列名字、**原子写**、删除。

    原子写是这里最关键的一条：先 `PUT` 到 `<名字>.uploading`，成功后再
    `MOVE` 成正式名。中途断网只会留下一个 `.uploading` 的残骸，**绝不会**
    留下一个「看起来正常、其实是半截」的段或 Manifest——那比没有更危险，
    因为下载方会把它当成完整文件去解密。
    """

    def __init__(self, client: WebDavClient, *segments: str) -> None:
        self.client = client
        for seg in segments:
            if not FOLDER_SEGMENT_RX.match(seg) or seg in (".", ".."):
                raise WebDavError("远端目录名不合法")
        self.segments = tuple(segments)

    # ------------------------------------------------------------- 路径

    def url(self) -> str:
        base = self.client.folder_url()
        return base + "".join(quote(s) + "/" for s in self.segments)

    def child_url(self, name: str) -> str:
        _require_safe_name(name)
        return self.url() + quote(name)

    # ------------------------------------------------------------- 操作

    def ensure(self) -> None:
        """逐级 MKCOL，**每一级都确认存在**。

        为什么不能只看 `MKCOL` 的状态码：2026-09-17 在真实坚果云上定位到，
        它会对**连续快速**的 MKCOL 回 409 `AncestorsNotFound`——消息里明说父路径
        在 `dir_objects` 里找不到，即使父级刚刚返回过 201。手动逐级建（每级之间
        有数百毫秒间隔）全部成功，连续打则三级全失败。也就是说状态码在这里
        **不可信**，唯一可信的事实是「这个 URL 现在能不能 PROPFIND 到」。

        所以每一级的判据是：

        1. `MKCOL` 回 2xx / 405 → 候选成功，但仍要 PROPFIND 确认；
        2. `MKCOL` 回 409 / 其它 → 也去 PROPFIND 确认（可能已被并发建好）；
        3. PROPFIND 得到 207/2xx → 本级完成，进入下一级；
        4. 否则退避重试；重试用尽仍确认不了 → 报错。

        这样做的代价是每级多一次 PROPFIND，换来的是「没有一个目录是假成功的」。
        先前只判状态码的写法会让首次绑定在真实服务上失败，且失败点在
        「测试连接已通过」之后，用户完全看不出为什么。
        """
        # **从服务器根一路建到目标**，而不是从 `folder_url()` 起算。
        #
        # `folder_url()` 用的是**配置里的** `remote_folder`，而同步层拿到的是
        # `sync_root_settings()` 剥掉末尾 `Backups` 之后的值。两者只差最后一段，
        # 但那一段之差足以致命：整个 `CardWallet/` 会**没有任何人负责创建**。
        #
        # 2026-09-17 在真实坚果云上实测到的完整链条：
        #
        #   配置          `_e2e/<n>/CardWallet/Backups`
        #   `ensure_folders()` 逐级建 → `.../CardWallet/Backups`（**建成了**）
        #   同步层用      `_e2e/<n>/CardWallet`（**从没被建过**）
        #   于是 `Manifest/` → MKCOL 409 `AncestorsNotFound`
        #   而 `Snapshots/` 连查 10 次 PROPFIND 都是 404，重试也救不回来
        #
        # 坚果云建子级时**不会**连带创建父级（`AncestorsNotFound` 就是这个意思），
        # 所以「把中间层交给子级去顺带创建」根本不成立。这里改成从 `base` 开始
        # 逐级 `_ensure_one`：多几次 PROPFIND，但保证整条路径真实存在。
        route = safe_segments(self.client.settings.remote_folder) + list(self.segments)
        current = self.client.base()
        for seg in route:
            current += quote(seg) + "/"
            self._ensure_one(current, seg)

    def _ensure_one(self, url: str, label: str = "") -> None:
        """把 `url` 这一级建出来，并确认它真的存在。

        **先查再建**，不是「建了看状态码」。坚果云对**已存在**目录的 MKCOL 会回
        409（而不是 RFC 的 405），而 409 同时又是「父级不可见」的码——两者从状态码
        上分不开。再加上 `put` / `names` / `get` 每一处都会调 `ensure()`，同一轮同步
        里同一路径会被反复请求，第二次开始就必然撞上这个歧义。

        所以顺序是：

        1. `PROPFIND Depth:0` 已经查得到 → 直接完成，**一个 MKCOL 都不发**。
           这一条同时把「同轮重复调用」和「两台设备并发建目录」都变成了零成本。
        2. 查不到才 `MKCOL`，然后用 PROPFIND 确认（坚果云可能回了 2xx 但目录
           尚未对后续请求可见）。
        3. 确认不了就退避重试；重试用尽仍确认不了 → 报错。

        唯一可信的事实始终是「这个 URL 现在能不能 PROPFIND 到」，状态码只是提示。
        """
        last_status = 0
        for attempt in range(MKCOL_409_RETRIES + 1):
            try:
                if self._folder_exists(url):
                    return
            except WebDavError:
                pass      # 探测本身失败（如 404）→ 当作「不存在」，继续去建
            resp = self.client.request(url, "MKCOL")
            last_status = resp.status_code
            resp.close()
            if self._folder_exists(url):
                return
            # 走到这里说明「MKCOL 之后依然查不到」。可能是父级还没对本请求可见，
            # 也可能是被节流（同一路径刚建过）。两者都只能退一步重试。
            if attempt < MKCOL_409_RETRIES:
                time.sleep(MKCOL_409_BACKOFF * (attempt + 1))
                continue
            # **限流/服务端故障时不加「目录创建后仍无法访问」这半句。**
            # 那句话成立的隐含前提是「目录确实建不出来」；被限流时目录可能根本
            # 就建成了、只是查不到。把两者混在一起会把用户引向目录名/权限，
            # 而正确动作是「等一会儿再试」。
            if last_status and not _is_transient_status(last_status):
                raise WebDavError(
                    f"{_error_text(last_status)}（目录 {label or url} 创建后仍无法访问）")
            raise WebDavError(_error_text(last_status))

    def _folder_exists(self, url: str) -> bool:
        resp = self.client.request(
            url, "PROPFIND", headers={"Depth": "0",
                                        "Content-Type": "application/xml; charset=utf-8"},
            data=PROPFIND_BODY.encode("utf-8"))
        try:
            return resp.status_code == 207 or 200 <= resp.status_code < 300
        finally:
            resp.close()

    def names(self, *, max_entries: int = 20000) -> list[str]:
        """列本层文件名（不含目录）。服务端不返回内容长度时也能用。"""
        self.ensure()
        resp = self.client.request(
            self.url(), "PROPFIND",
            headers={"Depth": "1",
                     "Content-Type": "application/xml; charset=utf-8"},
            data=PROPFIND_BODY.encode("utf-8"))
        try:
            if not (resp.status_code == 207 or 200 <= resp.status_code < 300):
                raise WebDavError(_error_text(resp.status_code))
            raw = resp.content
        finally:
            resp.close()
        names = parse_names(raw, max_entries=max_entries)
        # Depth:1 的标准响应包含当前集合自身。若不排除，`Changes` 会被上层误认成
        # 一个设备目录，继而访问/创建 `Changes/Changes/`。
        own = unquote(urlparse(self.url()).path).rstrip("/").rsplit("/", 1)[-1]
        return [name for name in names if name != own]

    def exists(self, name: str) -> bool:
        _require_safe_name(name)
        resp = self.client.request(
            self.child_url(name), "PROPFIND",
            headers={"Depth": "0",
                     "Content-Type": "application/xml; charset=utf-8"},
            data=PROPFIND_BODY.encode("utf-8"))
        resp.close()
        return 200 <= resp.status_code < 300 or resp.status_code == 207

    def stat(self, name: str) -> int | None:
        """返回远端文件的字节数；不存在返回 None。

        上传确认走这里而不是重新下载一遍做哈希比对：段是**不可变**的，
        发布走的是原子的 `MOVE`，所以「存在 + 字节数完全一致」已经足以证明
        远端可读且完整。重新下载会把流量翻倍——而省流量正是增量同步存在的理由。
        内容完整性另有保障：每个段自带 GCM 认证标签，接收方解码时就会校验。
        """
        _require_safe_name(name)
        resp = self.client.request(
            self.child_url(name), "PROPFIND",
            headers={"Depth": "0",
                     "Content-Type": "application/xml; charset=utf-8"},
            data=PROPFIND_BODY.encode("utf-8"))
        try:
            if resp.status_code == 404:
                return None
            if not (resp.status_code == 207 or 200 <= resp.status_code < 300):
                raise WebDavError(_error_text(resp.status_code))
            items = parse_propfind(resp.content)
        finally:
            resp.close()
        for item in items:
            if item.name == name:
                return int(item.bytes)
        # 有些服务端在 Depth:0 下不回名字，只回长度
        return int(items[0].bytes) if items else None

    def put(self, content: bytes, name: str, *, overwrite: bool = True) -> None:
        """原子写入一段字节。"""
        _require_safe_name(name)
        if len(content) > MAX_BACKUP_BYTES:
            raise WebDavError("要上传的文件超过 512 MB，已取消")
        self.ensure()
        temporary = name + ".uploading"
        resp = self.client.request(
            self.child_url(temporary), "PUT",
            headers={"Content-Type": "application/octet-stream",
                     "Content-Length": str(len(content))},
            data=content)
        resp.close()
        if not (200 <= resp.status_code < 300):
            raise WebDavError(_error_text(resp.status_code))

        self.publish(temporary, name, overwrite=overwrite)

    def publish(self, temporary: str, final: str, *,
                overwrite: bool = True) -> None:
        """把已 `PUT` 上去的 `<final>.uploading` 发布成正式名。

        **409 有两种截然不同的含义，必须分开处理。**

        2026-09-17 在真实坚果云上分别实测（见 `tools/probe_move_overwrite.py`）：

        ===========================================  ==================
        场景                                          `MOVE` 结果
        ===========================================  ==================
        目标**不存在** + `Overwrite: T`               201 成功
        目标**已存在** + `Overwrite: T`               **409，重试 5 次全失败**
        先 `DELETE` 目标，再 `Overwrite: T`           201 成功
        目标不存在 + `Overwrite: F`                   201 成功
        ===========================================  ==================

        也就是说坚果云把「`MOVE` 覆盖已存在目标」实现成了**不可恢复的 409**，
        而不是 RFC 4918 要求的覆盖语义（`Overwrite: T` 覆盖，`F` 时回 412）。
        这个 409 与「目录刚建好、索引还没建好」那个 409 **同码不同因**，靠状态码
        分不开，退避重试对前者毫无作用。

        危害极大：Manifest **每一轮同步都要重写**，所以「目标已存在」不是边缘
        情况而是常态——只按状态码重试的写法会让**首次绑定成功、之后每一次同步
        都失败**，报的还是「远端目录创建失败」这种指错方向的文案。

        所以先用 PROPFIND 判断目标在不在，再决定怎么搬：

        * 目标不存在 → 直接 `MOVE`，命中上表第 1/4 行，最稳妥；
        * 目标已存在 → **先 `DELETE` 目标再 `MOVE`**，命中第 3 行。

        先删后搬会不会破坏原子性？不会。`PUT` 已经写完 `<final>.uploading`，
        真正的危险是「留下半截正式文件」；这里删的是**旧的完整版**，删完立刻
        搬入**新的完整版**。就算中间断网，留下的也只是 `.uploading` 残骸——而
        残骸不会被任何读取方当成正式文件（名字不同）。接收方最坏看到的是
        「正式文件暂时不存在」，那是可以靠重传恢复的；这比「一个看起来正常、
        其实已损坏的 Manifest」安全得多。
        """
        dest_exists = self.exists(final)
        last_status = 0
        for attempt in range(MOVE_409_RETRIES + 1):
            # 目标已存在时**必须先删**：坚果云不允许 MOVE 覆盖（见 docstring）。
            # 放在循环内是因为重试期间可能有别的设备把目标建出来，每轮都要重判。
            if dest_exists and overwrite:
                self.delete(final, missing_ok=True)
                dest_exists = False
            resp = self.client.request(
                self.child_url(temporary), "MOVE",
                headers={"Destination": self.child_url(final),
                         "Overwrite": "T" if overwrite else "F"})
            last_status = resp.status_code
            resp.close()
            if 200 <= last_status < 300:
                return
            # 搬过去之后目标就一定存在了；下一轮重试要按「已存在」处理。
            dest_exists = True
            if last_status == 409 and attempt < MOVE_409_RETRIES:
                time.sleep(MOVE_409_BACKOFF * (attempt + 1))
                continue
            break
        self.delete(temporary, missing_ok=True)
        raise WebDavError(_error_text(last_status))

    def get(self, name: str, *, max_bytes: int = MAX_BACKUP_BYTES) -> bytes:
        """下载并做**完整性**校验：声明的字节数必须与实际收到的完全一致。

        少了这道校验，一段被截断的密文会被送去解密，然后报成「密码错误或文件
        已损坏」——用户会去反复检查一个其实没问题的密码。
        """
        _require_safe_name(name)
        resp = self.client.request(self.child_url(name), "GET", stream=True)
        try:
            if resp.status_code != 200:
                raise WebDavError(_error_text(resp.status_code))
            declared = resp.headers.get("Content-Length")
            if declared is not None and declared.isdigit() and int(declared) > max_bytes:
                raise WebDavError("云端文件超过大小上限，已取消下载")
            chunks: list[bytes] = []
            copied = 0
            for chunk in resp.iter_content(chunk_size=256 * 1024):
                if not chunk:
                    continue
                copied += len(chunk)
                if copied > max_bytes:
                    raise WebDavError("云端文件超过大小上限，已取消下载")
                chunks.append(chunk)
            if declared is not None and declared.isdigit() and copied != int(declared):
                raise WebDavError(
                    f"下载不完整（收到 {copied} 字节，服务器声明 {declared} 字节）")
        except requests.RequestException as exc:
            raise WebDavError(f"下载中断：{type(exc).__name__}") from exc
        finally:
            resp.close()
        return b"".join(chunks)

    def delete(self, name: str, *, missing_ok: bool = True) -> bool:
        """删除一个文件。返回是否真的删掉了。

        调用方必须**先确认这个文件属于 CardWallet**再调进来。本类只保证名字
        合法（不含分隔符），不知道它是不是用户的别的东西。
        """
        _require_safe_name(name)
        resp = self.client.request(self.child_url(name), "DELETE")
        resp.close()
        if 200 <= resp.status_code < 300:
            return True
        if resp.status_code == 404 and missing_ok:
            return False
        raise WebDavError(_error_text(resp.status_code))


def _require_safe_name(name: str) -> None:
    if not SAFE_FILE_RX.match(name or "") or name in (".", ".."):
        raise WebDavError(f"远端文件名不合法：{name!r}")


def parse_names(xml_bytes: bytes, *, max_entries: int = 20000) -> list[str]:
    """从 PROPFIND 多状态响应里取出**本层**的文件名。

    只看最后一跳：`href` 去掉查询串后取最后一段。任何带 `/` 的结果都会被
    [_require_safe_name] 挡掉——远端返回 `../../etc/passwd` 这类 href 时，
    我们必须拒绝，而不是把它当文件名用。
    """
    if not xml_bytes.strip():
        return []
    try:
        root = ElementTree.fromstring(xml_bytes)
    except ElementTree.ParseError as exc:
        raise WebDavError("无法解析服务器返回的文件列表") from exc

    out: list[str] = []
    for node in root.iter():
        if _local(node.tag) != "response":
            continue
        href = ""
        for child in node.iter():
            if _local(child.tag) == "href" and child.text:
                href = child.text.strip()
                break
        if not href:
            continue
        path = unquote(urlparse(href).path).rstrip("/")
        if not path:
            continue
        name = path.rsplit("/", 1)[-1]
        if not name or not SAFE_FILE_RX.match(name):
            continue
        if name not in out:
            out.append(name)
        if len(out) >= max_entries:
            break
    return out


# --------------------------------------------------------------- parsing

def parse_propfind(xml_bytes: bytes) -> list[RemoteBackup]:
    """解析多状态响应。命名空间不敏感（不同服务端前缀不一样）。"""
    if not xml_bytes.strip():
        return []
    try:
        root = ElementTree.fromstring(xml_bytes)
    except ElementTree.ParseError as exc:
        raise WebDavError("无法解析服务器返回的文件列表") from exc

    results: list[RemoteBackup] = []
    for response in root.iter():
        if _local(response.tag) != "response":
            continue
        href = ""
        length = 0
        modified = 0
        for node in response.iter():
            tag = _local(node.tag)
            if tag == "href":
                href = (node.text or "").strip()
            elif tag == "getcontentlength":
                length = _to_int(node.text)
            elif tag == "getlastmodified":
                modified = _to_epoch_ms(node.text)
        if not href:
            continue
        name = unquote(href.rstrip("/").rsplit("/", 1)[-1])
        if name:
            results.append(RemoteBackup(name=name, bytes=length, modified_at_ms=modified))
    return results


def _local(tag: str) -> str:
    return tag.rsplit("}", 1)[-1].lower()


def _to_int(text) -> int:
    try:
        return int((text or "").strip())
    except (TypeError, ValueError):
        return 0


def _to_epoch_ms(text) -> int:
    try:
        return int(parsedate_to_datetime((text or "").strip()).timestamp() * 1000)
    except Exception:  # noqa: BLE001 - 服务端时间格式不规范时退化为 0
        return 0
