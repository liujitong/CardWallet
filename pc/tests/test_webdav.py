"""WebDAV 客户端：真实 HTTPS 会话 + 故障注入。

覆盖提示词要求的场景：认证失败、目录创建、多条列表、临时上传、MOVE、
下载中断、超时、重复文件与冲突选择。
"""
from __future__ import annotations

import os

import pytest
import requests

from cardwallet_pc import __version__
from cardwallet_pc.sync import webdav
from cardwallet_pc.sync.webdav import (
    USER_AGENT,
    WebDavClient,
    WebDavError,
    WebDavFolder,
    WebDavSettings,
    parse_propfind,
)

from .mock_webdav import DEFAULT_PASSWORD, DEFAULT_USER, MockWebDav, make_self_signed

FOLDER = "CardWallet/Backups"


# ------------------------------------------------------------------ setup

@pytest.fixture(scope="module")
def server(tmp_path_factory):
    d = tmp_path_factory.mktemp("mockdav")
    cert, key = str(d / "cert.pem"), str(d / "key.pem")
    make_self_signed(cert, key)
    srv = MockWebDav(cert, key).start()
    try:
        yield srv
    finally:
        srv.stop()


@pytest.fixture
def dav(server, monkeypatch):
    """每个用例一个干净的服务端状态 + 信任自签证书的会话。"""
    server.files.clear()
    server.dirs.clear()
    server.log.clear()
    server.user_agents.clear()
    for attr, value in {
        "fail_auth": False, "redirect_everything": False, "mkcol_conflict": False,
        "mkcol_existing_conflict": False,
        "move_conflict": False, "truncate_download_bytes": None,
        "delay_seconds": 0.0, "declared_length_override": None,
        # 「先失败 N 次再成功」——真实坚果云的 409 可见性延迟
        "mkcol_conflict_times": 0, "move_conflict_times": 0,
        # 真实坚果云不接受 MOVE 覆盖已存在目标（非 RFC）。默认关，专门用例才开。
        "refuse_move_overwrite": False,
        # 全站 503（限流）。用于验证限流不被错报成目录问题。
        "throttle_all": False,
    }.items():
        setattr(server, attr, value)
    session = requests.Session()
    session.verify = server.cert_path
    session.trust_env = False
    return server, session


def make_client(server, session, *, folder=FOLDER, timeout=(12, 30), **overrides):
    settings = WebDavSettings(
        server_url=server.url,
        remote_folder=folder,
        username=overrides.pop("username", DEFAULT_USER),
        app_password=overrides.pop("app_password", DEFAULT_PASSWORD),
    )
    return WebDavClient(settings, timeout=timeout, session=session)


# ------------------------------------------------------------- URL 安全

@pytest.mark.parametrize("url", [
    "http://dav.jianguoyun.com/dav/",
    "ftp://dav.jianguoyun.com/dav/",
    "https://user:pass@dav.jianguoyun.com/dav/",
    "https://dav.jianguoyun.com/dav/?x=1",
    "https://dav.jianguoyun.com/dav/#frag",
    "not a url",
])
def test_rejects_unsafe_server_urls(url):
    with pytest.raises(WebDavError, match="HTTPS WebDAV 地址"):
        webdav.normalized_base(url)


@pytest.mark.parametrize("folder", [
    "../etc", "CardWallet/../../etc", "CardWallet/Back ups", "CardWallet/备份", "", "..",
])
def test_rejects_unsafe_remote_folders(folder):
    with pytest.raises(WebDavError, match="远端目录"):
        webdav.safe_segments(folder)


def test_accepts_default_folder():
    assert webdav.safe_segments("CardWallet/Backups") == ["CardWallet", "Backups"]


# ------------------------------------------------------------------ 认证

def test_auth_failure_reports_friendly_message(dav):
    server, session = dav
    server.fail_auth = True
    with pytest.raises(WebDavError, match="认证失败"):
        make_client(server, session).test()


def test_missing_credentials_are_refused_before_network(dav):
    server, session = dav
    with pytest.raises(WebDavError, match="请填写账号和应用密码"):
        make_client(server, session, username="", app_password="").test()


# ------------------------------------------------------------ 目录与连通

def test_creates_each_folder_segment(dav):
    server, session = dav
    make_client(server, session).test()
    assert "/dav/CardWallet" in server.dirs
    assert "/dav/CardWallet/Backups" in server.dirs


def test_connection_probe_uses_current_release_user_agent(dav):
    """坚果云的网关会按 UA 策略处理请求，测试连接不能遗留旧版本标识。"""
    server, session = dav
    make_client(server, session).test()
    # Mock 日志记录的是请求头；每个试探请求都应使用当前发布版本。
    assert server.user_agents
    # 断言的是「UA 来自 __version__」这一事实，而不是某个写死的版本号：
    # 发布时改版本号不该让这条用例失败，但 UA 被去掉或退回默认值时会失败。
    assert set(server.user_agents) == {USER_AGENT}
    assert USER_AGENT == f"CardWallet/{__version__}"


def test_existing_folder_is_tolerated(dav):
    """MKCOL 返回 405（已存在）不能算失败。"""
    server, session = dav
    server.dirs.update({"/dav/CardWallet", "/dav/CardWallet/Backups"})
    make_client(server, session).test()  # 不抛异常即通过


def test_existing_folder_returning_409_is_verified_then_tolerated(dav):
    """坚果云可能将已存在集合返回为 409；确认可 PROPFIND 后才能继续。"""
    server, session = dav
    server.dirs.update({"/dav/CardWallet", "/dav/CardWallet/Backups"})
    server.mkcol_existing_conflict = True
    make_client(server, session).test()
    methods = [method for method, _path in server.log]
    assert "PROPFIND" in methods


def test_depth_one_listing_excludes_the_collection_itself(dav):
    """标准 DAV 会回当前集合；调用方只应看到其子项。"""
    server, session = dav
    folder = WebDavFolder(make_client(server, session, folder="CardWallet"), "Changes")
    assert folder.names() == []


def test_mkcol_conflict_surfaces(dav):
    server, session = dav
    server.mkcol_conflict = True
    with pytest.raises(WebDavError, match="远端目录创建失败"):
        make_client(server, session).test()


# ------------------------------------------------- 坚果云的 409 可见性延迟
#
# 2026-09-17 在真实坚果云上定位到的一类故障：目录被创建之后的**一小段时间内**，
# 服务端对它下面的 MKCOL 与对它的 MOVE 都回 409，几百毫秒后自行恢复。表现是
# 「测试连接通过 → 正式同步失败：远端目录创建失败」，而且 `Manifest/manifest.cwsync`
# 根本写不上去，首次绑定完全卡死。
#
# 下面两条用例分别复现这两个动作，断言「先失败后成功」时客户端确实重试且最终成功。

def test_mkcol_409_that_recovers_is_retried_until_success(dav):
    """前几次 MKCOL 回 409、之后恢复 → 必须重试到成功，不能当场放弃。"""
    server, session = dav
    server.mkcol_conflict_times = 3       # 少于重试预算，应当最终建出来
    make_client(server, session).test()   # 不抛异常即通过


def test_mkcol_409_beyond_budget_still_surfaces(dav):
    """重试预算用尽仍然 409 → 还是要报错，不能无限重试掩盖问题。"""
    server, session = dav
    server.mkcol_conflict_times = webdav.MKCOL_409_RETRIES + 5
    with pytest.raises(WebDavError, match="远端目录创建失败"):
        make_client(server, session).test()


def test_move_409_that_recovers_is_retried_until_published(dav, tmp_path):
    """`PUT` 成功但 `MOVE` 先回 409 → 必须重发 MOVE 把文件发布出去。

    这一条是首次绑定的最后一环：`Manifest/manifest.cwsync` 写不上去，同步就
    没有任何索引可用，两台设备都拿不到对方的游标。
    """
    server, session = dav
    src = tmp_path / "CardWallet-20260915-120000.cwbackup"
    src.write_bytes(b"encrypted-payload")
    server.move_conflict_times = 2        # 少于重试预算

    make_client(server, session).upload(str(src), src.name)

    assert "/dav/CardWallet/Backups/" + src.name in server.files
    # 临时文件不能留下：发布成功就该没了，失败也该被收干净。
    assert not [p for p in server.files if p.endswith(".uploading")]


def test_move_409_beyond_budget_cleans_up_temp_file(dav, tmp_path):
    """重试耗尽仍失败 → 报错，**并且**不能把 `.uploading` 残骸留在云端。"""
    server, session = dav
    src = tmp_path / "CardWallet-20260915-120000.cwbackup"
    src.write_bytes(b"encrypted-payload")
    server.move_conflict_times = webdav.MOVE_409_RETRIES + 5

    with pytest.raises(WebDavError, match="远端目录创建失败"):
        make_client(server, session).upload(str(src), src.name)

    assert not [p for p in server.files if p.endswith(".uploading")], (
        "重试失败后留下了 .uploading 残骸——下次同步会把它当成设备目录")


def test_folder_ensure_creates_every_intermediate_level(dav):
    """`WebDavFolder.ensure()` 建的是**完整路径**，中间每一级都要真的存在。

    同步根（`CardWallet`）与配置目录（`CardWallet/Backups`）只差最后一段，
    但同步树挂在同步根上。早先的实现从 `folder_url()` 起算，于是同步根那一级
    **没有任何人负责创建**，`Snapshots/` 连查十次都是 404。
    """
    server, session = dav
    # 用同步根作为配置（`sync_root_settings` 剥掉 `Backups` 之后就是这样）。
    client = make_client(server, session, folder="CardWallet")
    WebDavFolder(client, "Snapshots").ensure()

    assert "/dav/CardWallet" in server.dirs
    assert "/dav/CardWallet/Snapshots" in server.dirs


def test_folder_ensure_from_nested_config_creates_all_ancestors(dav):
    """配置成多级目录时，从服务器根到目标之间的每一级都必须被建出来。"""
    server, session = dav
    client = make_client(server, session, folder="MyData/CardWallet")
    WebDavFolder(client, "Changes", "device-1").ensure()

    for path in ("/dav/MyData", "/dav/MyData/CardWallet",
                 "/dav/MyData/CardWallet/Changes",
                 "/dav/MyData/CardWallet/Changes/device-1"):
        assert path in server.dirs, f"缺少中间目录 {path}"


def test_existing_folder_issues_no_mkcol(dav):
    """已存在的目录不该再发 MKCOL。

    坚果云对已存在集合的 MKCOL 回 409（而不是 405），与「父级不可见」的 409
    从状态码上分不开。先查一次就能把最常见的情况彻底绕开，也顺带避免了同一轮
    同步里对同一路径反复 MKCOL。
    """
    server, session = dav
    server.dirs.update({"/dav/CardWallet", "/dav/CardWallet/Snapshots"})
    client = make_client(server, session, folder="CardWallet")

    WebDavFolder(client, "Snapshots").ensure()

    assert "MKCOL" not in [m for m, _ in server.log], (
        "目录已经存在，却仍然发了 MKCOL——会被坚果云误判成冲突")


# --------------------------------------------- 覆盖写（真实坚果云的非 RFC 行为）

def test_publish_over_existing_target_deletes_first(dav, tmp_path):
    """目标已存在时，发布必须**先删再搬**，而不是直接 `MOVE` 覆盖。

    2026-09-17 在真实坚果云上实测到：`MOVE` + `Overwrite: T` 在**目标已存在**
    时一律回 409，且**重试无效**（`tools/probe_move_overwrite.py` 有完整对照表）；
    目标不存在时则回 201。也就是说坚果云没有实现 RFC 4918 要求的覆盖语义，
    而是把「目标已存在」也归进了 409。

    这条为什么是最高优先级：Manifest **每一轮同步都要重写**，所以「目标已存在」
    不是边缘情况而是常态。只按状态码退避重试的写法会造成
    「首次绑定成功、之后每一次同步都失败」，而且报的是「远端目录创建失败」
    这种把人引向错误方向的文案。
    """
    server, session = dav
    server.refuse_move_overwrite = True          # 打开坚果云的真实行为
    server.seed(f"{FOLDER}/Manifest", "manifest.cwsync", b"old-content")
    client = make_client(server, session)
    folder = WebDavFolder(client, "Manifest")
    folder.ensure()

    folder.put(b"new-content", "manifest.cwsync", overwrite=True)

    assert server.files["/dav/CardWallet/Backups/Manifest/manifest.cwsync"] == (
        b"new-content"), "覆盖写没生效——Manifest 每轮重写都会失败"
    assert not [p for p in server.files if p.endswith(".uploading")]


def test_publish_over_existing_keeps_a_valid_file_at_all_times(dav, tmp_path):
    """先删再搬不能留下「正式名不存在且残骸已清」的窗口。

    删的是**旧的完整版**，删完立刻搬入**新的完整版**。中途失败只会留下
    `.uploading` 残骸（名字不同，不会被当成正式文件）。这里验证成功路径下
    正式名一定有内容，且残骸被收干净。
    """
    server, session = dav
    server.refuse_move_overwrite = True
    server.seed(f"{FOLDER}/Manifest", "manifest.cwsync", b"v1")
    client = make_client(server, session)
    folder = WebDavFolder(client, "Manifest")
    folder.ensure()

    # 连续覆盖三次，模拟多轮同步
    for i in range(2, 5):
        folder.put(f"v{i}".encode(), "manifest.cwsync", overwrite=True)
        assert folder.get("manifest.cwsync") == f"v{i}".encode()

    assert not [p for p in server.files if p.endswith(".uploading")]


def test_publish_over_existing_failure_cleans_up_and_reports(dav):
    """先删再搬仍然失败（如目录消失）→ 报错，且不留残骸。"""
    server, session = dav
    server.move_conflict = True                  # 永久 409
    server.seed(f"{FOLDER}/Manifest", "manifest.cwsync", b"old")
    client = make_client(server, session)
    folder = WebDavFolder(client, "Manifest")
    folder.ensure()

    with pytest.raises(WebDavError):
        folder.put(b"new", "manifest.cwsync", overwrite=True)

    assert not [p for p in server.files if p.endswith(".uploading")]


def test_publish_does_not_delete_target_when_overwrite_disabled(dav):
    """`overwrite=False` 时**不能**删目标。

    手动灾备备份走的是 `overwrite=False`：它的语义是「别覆盖我的历史备份」，
    先删再搬会把这个保护机制本身毁掉——用户以为留着的旧备份其实已经被换掉了。
    """
    server, session = dav
    server.seed(f"{FOLDER}/Manifest", "manifest.cwsync", b"precious")
    client = make_client(server, session)
    folder = WebDavFolder(client, "Manifest")
    folder.ensure()

    with pytest.raises(WebDavError, match="同名备份已存在"):
        folder.put(b"new", "manifest.cwsync", overwrite=False)

    assert server.files["/dav/CardWallet/Backups/Manifest/manifest.cwsync"] == (
        b"precious"), "overwrite=False 时旧内容被删掉了"


# ------------------------------------------------- 限流（503）与文案指向

def test_rate_limit_is_not_reported_as_a_folder_problem(dav):
    """被限流时，错误文案必须指向「稍后重试」，不能指向目录。

    `_ensure_one` 会在失败信息后面拼「目录 X 创建后仍无法访问」。那句话成立的
    隐含前提是「目录确实建不出来」；而被限流时目录可能**已经建成了**，只是查不到。
    把两者混在一起，用户会去检查目录名和权限——而正确动作是等一会儿再试。
    """
    server, session = dav
    server.throttle_all = True

    with pytest.raises(WebDavError) as exc:
        make_client(server, session).test()

    text = str(exc.value)
    assert "限流" in text or "稍后重试" in text, (
        f"限流的错误文案没有说明「稍后重试」：{text}")
    assert "创建后仍无法访问" not in text, (
        f"把限流错报成了目录问题，会误导用户去查目录：{text}")


def test_redirect_is_not_followed(dav):
    server, session = dav
    server.redirect_everything = True
    with pytest.raises(WebDavError, match="重定向"):
        make_client(server, session).test()


def test_timeout_is_reported(dav):
    server, session = dav
    server.delay_seconds = 2.0
    with pytest.raises(WebDavError, match="连接超时"):
        make_client(server, session, timeout=(0.4, 0.4)).test()


# --------------------------------------------------------------- 上传

def test_upload_uses_temp_name_then_move(dav, tmp_path):
    server, session = dav
    src = tmp_path / "CardWallet-20260915-120000.cwbackup"
    src.write_bytes(b"encrypted-payload")

    make_client(server, session).upload(str(src), src.name)

    assert "/dav/CardWallet/Backups/" + src.name in server.files
    assert not [p for p in server.files if p.endswith(".uploading")]
    methods = [m for m, _ in server.log]
    assert "PUT" in methods and "MOVE" in methods
    assert methods.index("PUT") < methods.index("MOVE")


def test_upload_refuses_to_overwrite_existing_backup(dav, tmp_path):
    server, session = dav
    name = "CardWallet-20260915-120000.cwbackup"
    server.seed(FOLDER, name, b"older")
    src = tmp_path / name
    src.write_bytes(b"newer")

    with pytest.raises(WebDavError, match="同名备份已存在"):
        make_client(server, session).upload(str(src), name)


def test_upload_rejects_bad_remote_name(dav, tmp_path):
    server, session = dav
    src = tmp_path / "x"
    src.write_bytes(b"data")
    with pytest.raises(WebDavError, match="文件名不合法"):
        make_client(server, session).upload(str(src), "evil/../../etc/passwd")


def test_move_failure_is_reported(dav, tmp_path):
    server, session = dav
    server.move_conflict = True
    src = tmp_path / "CardWallet-20260915-120000.cwbackup"
    src.write_bytes(b"data")
    with pytest.raises(WebDavError):
        make_client(server, session).upload(str(src), src.name)


# --------------------------------------------------------------- 列表

def test_list_filters_and_sorts(dav):
    """只返回 .cwbackup，且按修改时间**从新到旧**排列。"""
    server, session = dav
    server.seed(FOLDER, "CardWallet-20260901-080000.cwbackup", b"a" * 10,
                mtime=1_700_000_000)
    server.seed(FOLDER, "CardWallet-20260910-080000.cwbackup", b"b" * 20,
                mtime=1_800_000_000)
    server.seed(FOLDER, "readme.txt", b"not a backup", mtime=1_900_000_000)

    items = make_client(server, session).list()
    names = [i.name for i in items]
    assert names == ["CardWallet-20260910-080000.cwbackup",
                     "CardWallet-20260901-080000.cwbackup"]
    assert [i.bytes for i in items] == [20, 10]


def test_list_of_empty_folder(dav):
    server, session = dav
    assert make_client(server, session).list() == []


def test_propfind_parser_handles_other_namespaces():
    """坚果云等服务的 XML 前缀不一定是 d:，解析必须命名空间无关。"""
    xml = b"""<?xml version="1.0"?>
    <D:multistatus xmlns:D="DAV:">
      <D:response>
        <D:href>/dav/CardWallet/Backups/CardWallet-20260915-120000.cwbackup</D:href>
        <D:propstat><D:prop>
          <D:getcontentlength>4096</D:getcontentlength>
          <D:getlastmodified>Mon, 15 Sep 2026 12:00:00 GMT</D:getlastmodified>
        </D:prop></D:propstat>
      </D:response>
    </D:multistatus>"""
    items = parse_propfind(xml)
    assert len(items) == 1
    assert items[0].name == "CardWallet-20260915-120000.cwbackup"
    assert items[0].bytes == 4096
    assert items[0].modified_at_ms > 0


def test_propfind_parser_handles_garbage():
    with pytest.raises(WebDavError, match="无法解析"):
        parse_propfind(b"<not xml")


# --------------------------------------------------------------- 下载

def test_download_writes_exact_bytes(dav, tmp_path):
    server, session = dav
    payload = os.urandom(300_000)
    name = "CardWallet-20260915-120000.cwbackup"
    server.seed(FOLDER, name, payload)

    dest = tmp_path / "downloaded.cwbackup"
    written = make_client(server, session).download(name, str(dest))
    assert written == len(payload)
    assert dest.read_bytes() == payload


def test_truncated_download_is_detected_and_cleaned(dav, tmp_path):
    """服务器声明 1000 字节却只给 300：必须报错且不留半成品。

    真实网络里这既可能表现为「长度对不上」，也可能表现为「连接被提前断开」，
    两种都必须被识别成失败。
    """
    server, session = dav
    name = "CardWallet-20260915-120000.cwbackup"
    server.seed(FOLDER, name, os.urandom(1000))
    server.truncate_download_bytes = 300

    dest = tmp_path / "partial.cwbackup"
    with pytest.raises(WebDavError, match="下载不完整|下载中断"):
        make_client(server, session, timeout=(5, 5)).download(name, str(dest))
    assert not dest.exists()


def test_oversized_backup_is_refused_before_writing(dav, tmp_path):
    server, session = dav
    name = "CardWallet-20260915-120000.cwbackup"
    server.seed(FOLDER, name, b"small")
    server.declared_length_override = 600 * 1024 * 1024

    dest = tmp_path / "huge.cwbackup"
    with pytest.raises(WebDavError, match="512 MB"):
        make_client(server, session).download(name, str(dest))
    assert not dest.exists()


def test_download_rejects_unexpected_name(dav, tmp_path):
    server, session = dav
    server.seed(FOLDER, "passwd", b"x")
    with pytest.raises(WebDavError, match="远端文件名无效"):
        make_client(server, session).download("passwd", str(tmp_path / "x"))


def test_download_missing_file(dav, tmp_path):
    server, session = dav
    with pytest.raises(WebDavError, match="不存在"):
        make_client(server, session).download(
            "CardWallet-20260915-999999.cwbackup", str(tmp_path / "x")
        )


# --------------------------------------------------------------- 脱敏

def test_settings_masked_view_never_leaks_passwords():
    settings = WebDavSettings(username="u", app_password="super-secret")
    masked = settings.masked()
    assert "super-secret" not in str(masked)
    assert masked["app_password"] == "••••••"


def test_client_does_not_log_credentials(dav, caplog):
    """即使请求失败，日志里也不能出现密码。"""
    import logging
    server, session = dav
    client = make_client(server, session)
    with caplog.at_level(logging.DEBUG):
        client.test()
        server.fail_auth = True
        try:
            client.test()
        except WebDavError:
            pass
    assert DEFAULT_PASSWORD not in caplog.text
    assert DEFAULT_USER not in caplog.text
