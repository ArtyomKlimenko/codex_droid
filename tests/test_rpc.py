"""Exercise mobile-only routes without real prompts or a private chat."""

import unittest
from unittest.mock import AsyncMock

from codex_droid.codex_adapter import _Rpc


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
