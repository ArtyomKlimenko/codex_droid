"""Exercise mobile-only routes without real prompts or a private chat."""

import asyncio
import unittest
from unittest.mock import AsyncMock, patch

from codex_droid.codex_adapter import (
    CheckQueue,
    RpcError,
    _catalog,
    _list_projects,
    _queue_position,
    _Rpc,
    _visible_turn_items,
)


class Pagination(unittest.IsolatedAsyncioTestCase):
    async def test_history_stops_on_a_cursor_cycle(self):
        rpc = AsyncMock()
        rpc.call.side_effect = [
            dict(data=[{"item": {"type": "userMessage"}}], nextCursor=token)
            for token in ("page2", "page3", "page2")
        ]
        with self.assertRaises(RpcError):
            await _visible_turn_items(rpc, "chat", "turn")
        self.assertEqual(rpc.call.await_count, 3)

    async def test_invalid_page_is_not_an_empty_catalog_or_queue(self):
        for page in [None, {}, {"data": {}}, dict(data=[], nextCursor=42)]:
            with self.subTest(page=page):
                rpc = AsyncMock()
                rpc.call.side_effect = [page] * 3
                self.assertEqual(await _list_projects(rpc), [])
                with self.assertRaises(RpcError):
                    _ = [entry async for entry in _catalog(rpc, "fixture")]
                with self.assertRaises(CheckQueue):
                    await _queue_position(rpc, "chat", "job")
                self.assertEqual(rpc.call.await_count, 3)

    async def test_empty_intermediate_page_and_queue_position(self):
        rpc = AsyncMock()
        rpc.call.side_effect = [
            dict(data=[dict(id="other")], nextCursor="next"),
            dict(data=[], nextCursor="last"),
            dict(data=[dict(id="wanted")]),
        ]
        self.assertEqual(await _queue_position(rpc, "chat", "wanted"), 1)
        self.assertEqual(
            [call.args[1]["cursor"] for call in rpc.call.await_args_list], [None, "next", "last"]
        )

    async def test_rpc_deadline_includes_sending(self):
        rpc = _Rpc(websocket=AsyncMock())

        async def stalled(_):
            await asyncio.Event().wait()

        rpc.send = AsyncMock(side_effect=stalled)
        deadline = asyncio.timeout(0.01)
        with patch("codex_droid.codex_adapter.asyncio.timeout", return_value=deadline):
            with self.assertRaises(TimeoutError):
                await asyncio.wait_for(rpc.call("thread/list", {}), 1)
        self.assertTrue(deadline.expired())


class HumanApproval(unittest.IsolatedAsyncioTestCase):
    async def test_user_choices_and_custom_answers(self):
        transport = AsyncMock()
        rpc = _Rpc(websocket=transport)
        rpc.own_turn = "t"
        rpc.on_event = AsyncMock(return_value="Другой ответ")
        from aiohttp import WSMsgType

        class Frame:
            type = WSMsgType.TEXT

            def __init__(self, value):
                self.value = value

            def json(self):
                return self.value

        transport.receive.side_effect = [
            Frame(
                {
                    "id": 4,
                    "method": "item/tool/requestUserInput",
                    "params": {
                        "turnId": "t",
                        "questions": [
                            {
                                "id": "f",
                                "header": "Формат",
                                "question": "Куда сохранить?",
                                "isOther": True,
                                "options": [
                                    {"label": "A", "description": "Диск A"},
                                    {"label": "B", "description": "Диск B"},
                                ],
                            },
                            {"id": "secret", "header": "Личное", "question": "Секрет", "isSecret": True},
                        ],
                    },
                }
            ),
            Frame({"method": "turn/completed", "params": {"turnId": "t"}}),
        ]
        await rpc.read()
        rpc.on_event.assert_awaited_once()
        question = rpc.on_event.await_args.args[1]
        self.assertTrue(question["other"])
        self.assertEqual(question["descriptions"], ["Диск A", "Диск B"])
        reply = transport.send_json.await_args.args[0]
        self.assertEqual(reply["result"]["answers"], {"f": {"answers": ["Другой ответ"]}})

    async def test_no_permission_unless_explicit(self):
        rpc = _Rpc(websocket=AsyncMock())
        params = dict(
            command="echo hello", itemId="qa", cwd="/tmp", availableDecisions=["accept", "decline"]
        )
        for choice in ["", "Да", "Отклонить", None, "Разрешить один раз"]:
            rpc.on_event = AsyncMock(return_value=choice)
            result = await rpc.approval("item/commandExecution/requestApproval", params)
            self.assertEqual(result["decision"], "accept" if choice == "Разрешить один раз" else "decline")
            self.assertTrue(rpc.on_event.await_args.args[1]["approval"])
        params.update(availableDecisions=["decline"])
        denied = await rpc.approval("item/commandExecution/requestApproval", params)
        self.assertEqual(denied, {"decision": "decline"})
        rpc.on_event = None
        denied = await rpc.approval(
            "item/permissions/requestApproval", {"permissions": {"network": {"enabled": True}}}
        )
        self.assertFalse(denied["permissions"])
