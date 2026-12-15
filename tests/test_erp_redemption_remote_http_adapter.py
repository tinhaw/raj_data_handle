from __future__ import annotations

import json
from dataclasses import replace
from datetime import date
from decimal import Decimal
from io import BytesIO

import httpx
import pytest
from openpyxl import Workbook

from packages.domain.services.erp_redemption_remote_adapter import (
    RemoteCreateCommand,
    RemoteCreationOptions,
    RemoteDownloadCommand,
)
from packages.domain.services.erp_redemption_remote_gate import ErpRemoteExecutionGrant
from packages.domain.services.erp_redemption_remote_http_adapter import (
    ErpRedemptionRemoteHttpError,
    ErpRedemptionRemoteReviewPending,
    ErpRemoteAccountReadGrant,
    RajAdminGiftCodeAdapter,
    _extract_code_text,
)


def _options() -> RemoteCreationOptions:
    return RemoteCreationOptions(
        publish_environment="test",
        flow_times=5,
        activity_recharge=None,
        activity_recharge_count=None,
        activity_id=None,
        key_number=1,
        single_user_limit=1,
        single_key_limit=3,
        require_bind_bank_card=False,
        require_bind_phone=True,
        check_uuid=True,
        uuid_reward_limit=1,
        check_login_ip=True,
        login_ip_reward_limit=1,
        check_register_ip=True,
        register_ip_reward_limit=1,
    )


@pytest.mark.asyncio
@pytest.mark.parametrize("message", [None, "触发风控规则，需主管审核通过后才可以生成配置"])
@pytest.mark.parametrize(
    "invalid_id", [-1, 0, "-1", "0", "00", "+1", "1.5", "1e3", "", "null", False, None, {}, []]
)
async def test_create_rejects_invalid_receipts_without_lookup_or_replay(
    invalid_id, message
) -> None:
    paths: list[str] = []

    def handler(request: httpx.Request) -> httpx.Response:
        paths.append(request.url.path)
        if request.url.path == "/api/system/login":
            return httpx.Response(200, json={"success": True, "data": {"token": "mock-session"}})
        if request.url.path == "/api/common/giftCodeConfig/save":
            return httpx.Response(
                200,
                json={"code": 200, "success": True, "message": message, "data": {"id": invalid_id}},
            )
        raise AssertionError("An invalid create receipt must not trigger a lookup or another write")

    grant = ErpRemoteExecutionGrant(
        account_id="account-1",
        source_id="rajwin",
        operation="CREATE",
        capability="ERP_REDEMPTION_CREATE",
    )
    async with RajAdminGiftCodeAdapter(
        account_id="account-1",
        source_id="rajwin",
        base_url="https://remote.example",
        username="fixture",
        password="fixture-only",
        totp_secret="JBSWY3DPEHPK3PXP",
        business_timezone="Asia/Shanghai",
        transport=httpx.MockTransport(handler),
    ) as adapter:
        with pytest.raises(ErpRedemptionRemoteHttpError, match="远端创建结果未确认") as error:
            await adapter.create_configuration(
                grant=grant,
                command=RemoteCreateCommand(
                    issue_id="fixture-issue",
                    description="fixture",
                    claim_date=date(2026, 11, 11),
                    deposit_window_start=date(2026, 11, 10),
                    deposit_window_end=date(2026, 11, 10),
                    label_ids=(),
                    bonus_amount=Decimal(1),
                    bonus_max_amount=Decimal(3),
                    options=_options(),
                ),
            )
    assert error.value.retryable is False
    assert error.value.fallback_allowed is False
    assert isinstance(error.value, ErpRedemptionRemoteReviewPending) == (
        str(invalid_id) == "-1" and message is not None
    )
    assert paths == ["/api/system/login", "/api/common/giftCodeConfig/save"]


@pytest.mark.parametrize(
    "codes,expected_count", [([], 1), (["A"], 5), (["A", "A"], 2), (["A\nB"], 1)]
)
def test_download_rejects_incomplete_duplicate_or_invalid_codes(codes, expected_count):
    workbook = Workbook()
    workbook.active.append(["兑换码号码"])
    for code in codes:
        workbook.active.append([code])
    output = BytesIO()
    workbook.save(output)
    with pytest.raises(ErpRedemptionRemoteHttpError):
        _extract_code_text(output.getvalue(), expected_count)


@pytest.mark.asyncio
@pytest.mark.parametrize(
    "minimum,maximum,gift_code,lookup_status",
    [
        ("10", "10", None, 200),
        ("5.00", "7.00", "RW123ABC", 200),
        ("5", "7", "RW123ABC", 503),
        ("1", "3", "0818raj1002", 200),
        ("1", "3", "0818rajg1002", 200),
    ],
)
async def test_http_adapter_maps_current_cloud_create_contract(
    minimum, maximum, gift_code, lookup_status
) -> None:
    game = gift_code in {"0818raj1002", "0818rajg1002"}
    captured: dict[str, object] = {}

    def handler(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/api/system/login":
            return httpx.Response(200, json={"success": True, "data": {"token": "test-jwt"}})
        if request.url.path == "/api/common/giftCodeConfig/save":
            captured.update(json.loads(request.content))
            if any(type(captured.get(field)) is not int for field in ("reward_min", "reward_max")):
                return httpx.Response(
                    500,
                    json={"message": "Argument #3 ($money) must be of type int, string given"},
                )
            if captured.get("gift_type") != int(gift_code is not None):
                return httpx.Response(
                    200,
                    json={"success": False, "message": "兑换码类型 字段是必须的"},
                )
            if captured.get("reward_condition_type") != 0:
                return httpx.Response(
                    200,
                    json={"success": False, "message": "领奖判断条件 字段是必须的"},
                )
            if captured.get("refresh_flag") != int(game):
                return httpx.Response(
                    200,
                    json={"success": False, "message": "是否刷新每日兑换码配置 字段是必须的"},
                )
            return httpx.Response(200, json={"success": True, "data": {"id": "cfg-1"}})
        if request.url.path == "/api/common/giftCodeConfig/index":
            return httpx.Response(
                lookup_status,
                json={
                    "success": True,
                    "data": {"items": [{"id": "cfg-1", "group_key": "group-1"}]},
                },
            )
        raise AssertionError(request.url)

    grant = ErpRemoteExecutionGrant(
        account_id="account-1",
        source_id="rajwin",
        operation="CREATE",
        capability="ERP_REDEMPTION_CREATE",
    )
    async with RajAdminGiftCodeAdapter(
        account_id="account-1",
        source_id="rajwin",
        base_url="https://remote.example",
        username="operator",
        password="password",
        totp_secret="JBSWY3DPEHPK3PXP",
        business_timezone="Asia/Shanghai",
        transport=httpx.MockTransport(handler),
    ) as adapter:
        result = await adapter.create_configuration(
            grant=grant,
            command=RemoteCreateCommand(
                issue_id="issue-1",
                description="RajWin 2026-08-18 100-499",
                claim_date=date(2026, 8, 18),
                deposit_window_start=date(2026, 8, 11),
                deposit_window_end=date(2026, 8, 17),
                label_ids=(10, 20),
                bonus_amount=Decimal(minimum),
                bonus_max_amount=Decimal(maximum),
                options=replace(_options(), refresh_daily=game),
                gift_code=gift_code,
            ),
        )
    assert result.remote_configuration_id == "cfg-1"
    assert result.remote_group_key == ("group-1" if lookup_status == 200 else None)
    assert captured["reward_min"] == int(Decimal(minimum))
    assert captured["reward_max"] == int(Decimal(maximum))
    assert captured["gift_type"] == int(gift_code is not None)
    if gift_code is not None:
        assert captured["gift_code"] == gift_code
        assert "key_number" not in captured
    else:
        assert captured["key_number"] == "1"
        assert "gift_code" not in captured
    assert captured["reward_condition_type"] == 0
    assert captured["refresh_flag"] == int(game)
    assert captured["label_array"] == [10, 20]
    assert captured["no_label_array"] == []
    assert captured["channel_type"] == 1
    assert captured["face_channel"] == []
    assert captured["no_face_channel"] == []
    assert captured["valid_time"] == ["2026-08-18 00:00:00", "2026-08-18 23:59:59"]


@pytest.mark.asyncio
async def test_http_adapter_maps_all_users_with_empty_audience_lists() -> None:
    captured: dict[str, object] = {}

    def handler(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/api/system/login":
            return httpx.Response(200, json={"success": True, "data": {"token": "test-jwt"}})
        if request.url.path == "/api/common/giftCodeConfig/save":
            captured.update(json.loads(request.content))
            return httpx.Response(200, json={"success": True, "data": {"id": "cfg-all"}})
        if request.url.path == "/api/common/giftCodeConfig/index":
            return httpx.Response(200, json={"success": True, "data": {"items": []}})
        raise AssertionError(request.url)

    grant = ErpRemoteExecutionGrant(
        account_id="account-1",
        source_id="rajwin",
        operation="CREATE",
        capability="ERP_REDEMPTION_CREATE",
    )
    async with RajAdminGiftCodeAdapter(
        account_id="account-1",
        source_id="rajwin",
        base_url="https://remote.example",
        username="operator",
        password="password",
        totp_secret="JBSWY3DPEHPK3PXP",
        business_timezone="Asia/Shanghai",
        transport=httpx.MockTransport(handler),
    ) as adapter:
        await adapter.create_configuration(
            grant=grant,
            command=RemoteCreateCommand(
                issue_id="issue-all",
                description="RajWin 2026-08-18 全部用户",
                claim_date=date(2026, 8, 18),
                deposit_window_start=date(2026, 8, 11),
                deposit_window_end=date(2026, 8, 17),
                label_ids=(),
                bonus_amount=Decimal("5.00"),
                bonus_max_amount=Decimal("7.00"),
                options=replace(_options(), key_number=50),
            ),
        )

    assert captured["user_type"] == "0"
    assert captured["gift_type"] == 0
    assert captured["reward_condition_type"] == 0
    assert captured["refresh_flag"] == 0
    assert captured["label_array"] == []
    assert captured["no_label_array"] == []
    assert captured["channel_type"] == 1
    assert captured["face_channel"] == []
    assert captured["no_face_channel"] == []
    assert type(captured["reward_min"]) is int and captured["reward_min"] == 5
    assert type(captured["reward_max"]) is int and captured["reward_max"] == 7
    assert captured["key_number"] == "50"
    assert captured["single_key_limit"] == 3


@pytest.mark.asyncio
@pytest.mark.parametrize("minimum,maximum", [("5.25", "7.00"), ("5.00", "7.50")])
async def test_create_rejects_fractional_rewards_before_any_remote_request(minimum, maximum):
    def handler(request: httpx.Request) -> httpx.Response:
        raise AssertionError("Fractional rewards must not trigger login or remote creation")

    grant = ErpRemoteExecutionGrant(
        account_id="account-1",
        source_id="rajwin",
        operation="CREATE",
        capability="ERP_REDEMPTION_CREATE",
    )
    async with RajAdminGiftCodeAdapter(
        account_id="account-1",
        source_id="rajwin",
        base_url="https://remote.example",
        username="operator",
        password="password",
        totp_secret="JBSWY3DPEHPK3PXP",
        business_timezone="Asia/Shanghai",
        transport=httpx.MockTransport(handler),
    ) as adapter:
        with pytest.raises(ErpRedemptionRemoteHttpError, match="兑换金额.*整数"):
            await adapter.create_configuration(
                grant=grant,
                command=RemoteCreateCommand(
                    issue_id="issue-fractional",
                    description="fractional reward",
                    claim_date=date(2026, 11, 1),
                    deposit_window_start=date(2026, 11, 1),
                    deposit_window_end=date(2026, 11, 1),
                    label_ids=(),
                    bonus_amount=Decimal(minimum),
                    bonus_max_amount=Decimal(maximum),
                    options=_options(),
                ),
            )


@pytest.mark.asyncio
@pytest.mark.parametrize("key_number", [1, 5])
async def test_http_adapter_downloads_all_requested_codes(key_number: int) -> None:
    workbook = Workbook()
    sheet = workbook.active
    sheet.append(["兑换码号码"])
    codes = [f"RAJ-TEST-CODE-{index}" for index in range(key_number)]
    for code in codes:
        sheet.append([code])
    buffer = BytesIO()
    workbook.save(buffer)

    def handler(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/api/system/login":
            return httpx.Response(200, json={"success": True, "token": "test-jwt"})
        if request.url.path == "/api/common/giftCodeConfig/export":
            assert request.url.params["groupKey"] == "group-1"
            return httpx.Response(200, content=buffer.getvalue())
        raise AssertionError(request.url)

    grant = ErpRemoteExecutionGrant(
        account_id="account-1",
        source_id="rajwin",
        operation="DOWNLOAD",
        capability="ERP_REDEMPTION_DOWNLOAD",
    )
    async with RajAdminGiftCodeAdapter(
        account_id="account-1",
        source_id="rajwin",
        base_url="https://remote.example",
        username="operator",
        password="password",
        totp_secret="JBSWY3DPEHPK3PXP",
        business_timezone="Asia/Shanghai",
        transport=httpx.MockTransport(handler),
    ) as adapter:
        result = await adapter.download(
            grant=grant,
            command=RemoteDownloadCommand(
                issue_id="issue-1",
                remote_configuration_id="cfg-1",
                remote_group_key="group-1",
                key_number=key_number,
            ),
        )
    assert result.redemption_code.splitlines() == codes


@pytest.mark.asyncio
@pytest.mark.parametrize("status_code", [400, 403, 404, 429, 500])
async def test_http_error_exposes_status_without_upstream_body(status_code: int) -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/api/system/login":
            return httpx.Response(200, json={"success": True, "token": "test-jwt"})
        assert request.url.path == "/api/common/giftCodeConfig/index"
        return httpx.Response(status_code, json={"message": "test-private-upstream-detail"})

    async with RajAdminGiftCodeAdapter(
        account_id="account-1",
        source_id="rajwin",
        base_url="https://remote.example",
        username="operator",
        password="password",
        totp_secret="JBSWY3DPEHPK3PXP",
        business_timezone="Asia/Shanghai",
        transport=httpx.MockTransport(handler),
    ) as adapter:
        with pytest.raises(ErpRedemptionRemoteHttpError) as error:
            await adapter.check_connection(
                grant=ErpRemoteAccountReadGrant(
                    account_id="account-1",
                    source_id="rajwin",
                    operation="CHECK",
                    capability="ERP_REMOTE_CHECK",
                )
            )
    assert str(error.value) == f"远端管理后台返回 HTTP {status_code}。"
    assert "test-private-upstream-detail" not in str(error.value)


@pytest.mark.asyncio
async def test_http_adapter_checks_access_and_reads_current_tag_contract() -> None:
    captured: dict[str, object] = {}

    def handler(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/api/system/login":
            return httpx.Response(200, json={"success": True, "token": "test-jwt"})
        if request.url.path == "/api/common/giftCodeConfig/index":
            assert request.url.params["pageSize"] == "1"
            return httpx.Response(
                200,
                headers={"x-request-id": "check-request"},
                json={"success": True, "data": {"items": []}},
            )
        if request.url.path == "/api/common/profileTag/remote":
            captured.update(json.loads(request.content))
            return httpx.Response(
                200,
                headers={"x-request-id": "tags-request"},
                json={
                    "success": True,
                    "data": [
                        {"tag_id": 901091, "name": "近 7 天充值 100-499"},
                        {"tag_id": 0, "name": "invalid"},
                    ],
                },
            )
        raise AssertionError(request.url)

    async with RajAdminGiftCodeAdapter(
        account_id="account-1",
        source_id="rajwin",
        base_url="https://remote.example",
        username="operator",
        password="password",
        totp_secret="JBSWY3DPEHPK3PXP",
        business_timezone="Asia/Shanghai",
        transport=httpx.MockTransport(handler),
    ) as adapter:
        message, check_request_id = await adapter.check_connection(
            grant=ErpRemoteAccountReadGrant(
                account_id="account-1",
                source_id="rajwin",
                operation="CHECK",
                capability="ERP_REMOTE_CHECK",
            )
        )
        tags, tags_request_id = await adapter.fetch_tags(
            grant=ErpRemoteAccountReadGrant(
                account_id="account-1",
                source_id="rajwin",
                operation="TAGS",
                capability="ERP_TAG_READ",
            )
        )
    assert "连接正常" in message
    assert check_request_id == "check-request"
    assert tags_request_id == "tags-request"
    assert [(tag.id, tag.name) for tag in tags] == [(901091, "近 7 天充值 100-499")]
    assert captured["pageSize"] == 500
