"""本地 Mock WebDAV 服务器：用真实 HTTP(S) 栈验证客户端行为。

刻意做成**真的 HTTPS**（自签证书 + 注入信任该证书的 Session），因为客户端有一条硬
规则「只允许 HTTPS」——如果这里退化成 http，测试就绕过了被测逻辑。
"""
from __future__ import annotations

import datetime
import ssl
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import unquote, urlparse
from xml.sax.saxutils import escape

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import NameOID

DEFAULT_USER = "tester@example.com"
DEFAULT_PASSWORD = "app-password-1234"


def make_self_signed(cert_path: str, key_path: str) -> None:
    import ipaddress

    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    subject = issuer = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "localhost")])
    now = datetime.datetime.now(datetime.timezone.utc)
    cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(issuer)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(days=1))
        .not_valid_after(now + datetime.timedelta(days=3650))
        .add_extension(
            x509.SubjectAlternativeName([
                x509.DNSName("localhost"),
                x509.IPAddress(ipaddress.ip_address("127.0.0.1")),
            ]),
            critical=False,
        )
        .sign(key, hashes.SHA256())
    )
    with open(key_path, "wb") as fh:
        fh.write(key.private_bytes(
            encoding=serialization.Encoding.PEM,
            format=serialization.PrivateFormat.TraditionalOpenSSL,
            encryption_algorithm=serialization.NoEncryption(),
        ))
    with open(cert_path, "wb") as fh:
        fh.write(cert.public_bytes(serialization.Encoding.PEM))


class MockWebDav:
    """一个够用的 WebDAV 服务端，外加若干「坏行为」开关。"""

    def __init__(self, cert_path: str, key_path: str, *,
                 username: str = DEFAULT_USER, password: str = DEFAULT_PASSWORD):
        self.username = username
        self.password = password
        self.files: dict[str, bytes] = {}
        self.dirs: set[str] = set()
        self.mtimes: dict[str, float] = {}
        self.log: list[tuple[str, str]] = []
        self.user_agents: list[str] = []

        # 故障注入
        self.fail_auth = False
        self.redirect_everything = False
        self.mkcol_conflict = False
        self.mkcol_existing_conflict = False
        self.move_conflict = False
        self.truncate_download_bytes: int | None = None
        self.delay_seconds = 0.0
        self.declared_length_override: int | None = None

        #: 前 N 次 MKCOL 回 409，之后正常。**不是** `mkcol_conflict`（那个是永久的）。
        #:
        #: 真实坚果云在目录刚建好的一小段时间内会对 MKCOL 回 409
        #: `AncestorsNotFound`，几百毫秒后自行恢复。用这个开关复现「先失败后成功」，
        #: 才能验证客户端确实**重试**了，而不是重试了但依然放弃。
        self.mkcol_conflict_times = 0
        #: 同上，作用于 MOVE（发布文件时的 409 延迟）。
        self.move_conflict_times = 0
        #: `True` 时模拟真实坚果云的**非 RFC 行为**：`MOVE` 覆盖已存在目标一律回
        #: 409，且重试无效（RFC 4918 要求 `Overwrite: T` 时覆盖成功）。
        #:
        #: 默认 `False`（遵循 RFC），因为 mock 首先是协议参照物。只有专门验证
        #: 「覆盖场景下客户端懂得先删再搬」的测试才打开它——这个行为在真机上
        #: 会让 Manifest 每轮重写都失败，属于必须覆盖的路径。
        self.refuse_move_overwrite = False

        #: `True` 时所有方法回 503（真实坚果云的限流表现）。用于验证客户端把
        #: 「限流」与「目录建不出来」区分开——两者的正确用户动作完全不同。
        self.throttle_all = False
        outer = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *args):  # 静音
                pass

            # ---- helpers
            def _auth_ok(self) -> bool:
                header = self.headers.get("Authorization", "")
                import base64
                if not header.startswith("Basic "):
                    return False
                try:
                    raw = base64.b64decode(header[6:]).decode("utf-8")
                except Exception:  # noqa: BLE001
                    return False
                user, _, pwd = raw.partition(":")
                return user == outer.username and pwd == outer.password

            def _path(self) -> str:
                return unquote(urlparse(self.path).path)

            def _send(self, code: int, body: bytes = b"", ctype: str = "text/plain"):
                self.send_response(code)
                self.send_header("Content-Type", ctype)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                if body:
                    self.wfile.write(body)

            def _guard(self) -> bool:
                outer.log.append((self.command, self.path))
                outer.user_agents.append(self.headers.get("User-Agent", ""))
                if outer.delay_seconds:
                    time.sleep(outer.delay_seconds)
                if outer.redirect_everything:
                    self.send_response(302)
                    self.send_header("Location", "https://evil.example.com/dav/")
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return False
                if outer.throttle_all:
                    # 真实坚果云在密集请求下对所有方法回 503。用于验证错误文案
                    # 不要把限流错报成「目录创建失败」。
                    self._send(503)
                    return False
                if outer.fail_auth or not self._auth_ok():
                    self._send(401)
                    return False
                return True

            # ---- methods
            def do_MKCOL(self):
                if not self._guard():
                    return
                path = self._path().rstrip("/")
                if outer.mkcol_conflict:
                    self._send(409)
                    return
                if outer.mkcol_conflict_times > 0:
                    outer.mkcol_conflict_times -= 1
                    self._send(409)
                    return
                if outer.mkcol_existing_conflict and path in outer.dirs:
                    self._send(409)
                    return
                if path in outer.dirs:
                    self._send(405)
                    return
                outer.dirs.add(path)
                self._send(201)

            def do_PUT(self):
                if not self._guard():
                    return
                length = int(self.headers.get("Content-Length") or 0)
                outer.files[self._path()] = self.rfile.read(length)
                self._send(201)

            def do_MOVE(self):
                if not self._guard():
                    return
                src = self._path()
                dest = unquote(urlparse(self.headers.get("Destination", "")).path)
                overwrite = self.headers.get("Overwrite", "T").upper()
                if src not in outer.files:
                    self._send(404)
                    return
                if dest in outer.files and overwrite == "F":
                    self._send(412)
                    return
                # 真实坚果云**不接受 MOVE 覆盖已存在目标**：它回 409，且重试无效。
                # 见 tools/probe_move_overwrite.py 的实测表。
                #
                # 默认关闭（`refuse_move_overwrite = False`）是有意的：RFC 4918 要求
                # `Overwrite: T` 能覆盖，多数 DAV 服务也照做；把这个「不合规但真实」
                # 的行为设成默认，会让 mock 从「协议参照」退化成「坚果云复刻」。需要
                # 复现云端那一类失败时，测试里显式打开它。
                if outer.refuse_move_overwrite and dest in outer.files:
                    self._send(409)
                    return
                if outer.move_conflict:
                    self._send(409)
                    return
                if outer.move_conflict_times > 0:
                    outer.move_conflict_times -= 1
                    self._send(409)
                    return
                outer.files[dest] = outer.files.pop(src)
                self._send(201)

            def do_GET(self):
                if not self._guard():
                    return
                payload = outer.files.get(self._path())
                if payload is None:
                    self._send(404)
                    return
                body = payload
                if outer.truncate_download_bytes is not None:
                    body = payload[: outer.truncate_download_bytes]
                # 故意「声明的长度」用完整文件长度，模拟传输中断
                declared = (outer.declared_length_override
                            if outer.declared_length_override is not None else len(payload))
                self.send_response(200)
                self.send_header("Content-Type", "application/octet-stream")
                self.send_header("Content-Length", str(declared))
                self.end_headers()
                try:
                    self.wfile.write(body)
                except (BrokenPipeError, ConnectionResetError):
                    pass
                if outer.truncate_download_bytes is not None:
                    # 声明了更长却提前收工，模拟真实的中断：直接断开连接
                    self.close_connection = True

            def do_DELETE(self):
                """删文件或空目录。

                必须实现：客户端在发布失败后要把 `.uploading` 残骸收干净，
                而那段清理走的正是 `DELETE`。缺了它，测试里看到的是 501，
                真正的清理逻辑反而测不到。
                """
                if not self._guard():
                    return
                path = self._path()
                if path in outer.files:
                    del outer.files[path]
                    self._send(204)
                    return
                stripped = path.rstrip("/")
                if stripped in outer.dirs:
                    prefix = stripped + "/"
                    if (any(p.startswith(prefix) for p in outer.files)
                            or any(d.startswith(prefix) for d in outer.dirs)):
                        self._send(409)     # 非空，DAV 语义上不允许删
                        return
                    outer.dirs.discard(stripped)
                    self._send(204)
                    return
                # 删除不存在的对象：DAV 是 404，客户端把它当成功（幂等）
                self._send(404)

            def do_PROPFIND(self):
                if not self._guard():
                    return
                # 消费请求体，模拟真实 DAV 服务端；否则 keep-alive 连接上的 XML
                # 会被下一条 MKCOL 当成新的 HTTP 请求行，错误地回 400。
                length = int(self.headers.get("Content-Length") or 0)
                if length:
                    self.rfile.read(length)
                depth = (self.headers.get("Depth") or "1").strip()
                prefix = self._path()
                if depth == "0" and prefix.rstrip("/") not in outer.dirs and prefix not in outer.files:
                    self._send(404)
                    return
                hrefs = [prefix]
                if depth != "0":
                    hrefs += sorted(p for p in outer.files if p.startswith(prefix))
                    hrefs += sorted(p + "/" for p in outer.dirs
                                    if p.startswith(prefix) and p != prefix.rstrip("/"))
                parts = ['<?xml version="1.0" encoding="utf-8"?>',
                         '<d:multistatus xmlns:d="DAV:">']
                for href in hrefs:
                    is_file = href in outer.files
                    size = len(outer.files[href]) if is_file else 0
                    when = outer.mtimes.get(href)
                    if when is None:
                        import time as _t
                        when = _t.time()
                    stamp = datetime.datetime.fromtimestamp(
                        when, tz=datetime.timezone.utc
                    ).strftime("%a, %d %b %Y %H:%M:%S GMT")
                    parts.append(
                        "<d:response>"
                        f"<d:href>{escape(href)}</d:href>"
                        "<d:propstat><d:prop>"
                        f"<d:getcontentlength>{size}</d:getcontentlength>"
                        f"<d:getlastmodified>{stamp}</d:getlastmodified>"
                        "<d:resourcetype>"
                        + ("" if is_file else "<d:collection/>")
                        + "</d:resourcetype>"
                        "</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>"
                        "</d:response>"
                    )
                parts.append("</d:multistatus>")
                self._send(207, "".join(parts).encode("utf-8"), "application/xml")

        class QuietServer(ThreadingHTTPServer):
            """客户端主动中止连接时不要去打印一大堆 traceback。"""

            def handle_error(self, request, client_address):  # noqa: D102
                import sys
                exc = sys.exc_info()[1]
                if isinstance(exc, (ConnectionResetError, BrokenPipeError, ssl.SSLError)):
                    return
                super().handle_error(request, client_address)

        self._httpd = QuietServer(("127.0.0.1", 0), Handler)
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(cert_path, key_path)
        self._httpd.socket = context.wrap_socket(self._httpd.socket, server_side=True)
        self.port = self._httpd.server_address[1]
        self._thread = threading.Thread(target=self._httpd.serve_forever, daemon=True)
        self.cert_path = cert_path

    # ---- lifecycle
    def start(self) -> "MockWebDav":
        self._thread.start()
        return self

    def stop(self) -> None:
        self._httpd.shutdown()
        self._httpd.server_close()

    @property
    def url(self) -> str:
        return f"https://localhost:{self.port}/dav/"

    def seed(self, remote_folder: str, name: str, payload: bytes,
             mtime: float | None = None) -> str:
        """直接塞一份「已上传」的远端文件（跳过网络）。"""
        path = "/dav/" + remote_folder.strip("/") + "/" + name
        self.files[path] = payload
        if mtime is not None:
            self.mtimes[path] = mtime
        return path
