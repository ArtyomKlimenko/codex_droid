"""Codex Droid transport for Codex's local, persisted app-server threads."""

import asyncio
import fcntl
import json
import math
import os
import re
import shutil
import time
import uuid
from collections import deque
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager, suppress
from datetime import datetime
from pathlib import Path

import aiohttp

from .lang import tr


class RpcError(RuntimeError):
    pass


class ExternalTurn(RpcError):
    """The desktop owns this turn and its interruption wasn't confirmed."""


class IdleDesktop(RpcError):
    """A separate idle owner did not pick up our message, and deletion was confirmed."""


class CheckQueue(RpcError):
    """Reconcile the desktop queue or history before trying to send again."""


class _Rpc:
    def __init__(self, process=None, websocket=None):
        self.process = process
        self.websocket = websocket
        self.shared = websocket is not None
        self.serial = 0
        self.pending: deque[dict] = deque()
        self.own_turn = None
        self.on_event = None
        self.queue_thread = None
        self.queued_models = {}

    async def approval(self, method, params):
        labels = [tr("Разрешить один раз", "Allow once"), tr("Отклонить", "Decline")]
        if method == "item/permissions/requestApproval":
            details = json.dumps(params["permissions"], ensure_ascii=False)
        elif method == "item/fileChange/requestApproval":
            details = tr("Изменение файлов: ", "File change · ") + (
                params.get("grantRoot") or params["itemId"]
            )
        else:
            details = params.get("command") or ""
            if params.get("cwd"):
                details = str(params["cwd"]) + "\n" + details
            if params.get("additionalPermissions"):
                details += "\n" + json.dumps(params["additionalPermissions"], ensure_ascii=False)
            if params.get("availableDecisions") and "accept" not in params["availableDecisions"]:
                labels = labels[1:]
        question = "\n\n".join(
            filter(
                None,
                [
                    tr("Codex запрашивает разрешение.", "Codex requests approval."),
                    params.get("reason"),
                    details,
                ],
            )
        )
        allowed = False
        if self.on_event and len(question) <= 3200:
            choice = await self.on_event(
                "control", {"prompt": question, "choices": labels, "approval": True}
            )
            allowed = choice == tr("Разрешить один раз", "Allow once") and choice in labels
        if method == "item/permissions/requestApproval":
            permissions = (
                {k: v for k, v in params["permissions"].items() if v is not None} if allowed else {}
            )
            return {"permissions": permissions, "scope": "turn"}
        return {"decision": "accept" if allowed else "decline"}

    async def send(self, payload):
        if self.websocket is not None:
            await self.websocket.send_json(payload)
            return
        self.process.stdin.write(json.dumps(payload, ensure_ascii=False).encode() + b"\n")
        await self.process.stdin.drain()

    async def read(self):
        while True:
            if self.websocket is not None:
                message = await self.websocket.receive()
                if message.type != aiohttp.WSMsgType.TEXT:
                    raise RpcError(
                        tr("Потеряно соединение с локальным Codex.", "Lost connection to local Codex.")
                    )
                value = message.json()
            else:
                line = await self.process.stdout.readline()
                if not line:
                    raise RpcError(
                        tr("Потеряно соединение с локальным Codex.", "Lost connection to local Codex.")
                    )
                value = json.loads(line)
            if "id" not in value or "method" not in value:
                return value
            method = value["method"]
            params = value.get("params", {})
            if self.shared and (not self.own_turn or params.get("turnId") != self.own_turn):
                continue
            reply = {"id": value["id"]}
            if method == "currentTime/read":
                reply["result"] = {"currentTimeAt": int(time.time())}
            elif method in (
                "item/commandExecution/requestApproval",
                "item/fileChange/requestApproval",
                "item/permissions/requestApproval",
            ):
                reply["result"] = await self.approval(method, params)
            elif method == "item/tool/requestUserInput":
                answers = {}
                for question in params["questions"]:
                    if self.on_event and not question.get("isSecret"):
                        options = [opt["label"] for opt in question.get("options") or []]
                        answer = await self.on_event(
                            "control",
                            {
                                "prompt": question["question"],
                                "choices": options,
                                "header": question.get("header", ""),
                                "descriptions": [
                                    opt.get("description", "") for opt in question.get("options") or []
                                ],
                                "other": bool(question.get("isOther")),
                            },
                        )
                        answers[question["id"]] = {"answers": [answer]}
                reply["result"] = {"answers": answers}
            elif method == "mcpServer/elicitation/request":
                reply["result"] = {"action": "decline", "content": None}
            else:
                reply["error"] = {"code": -32601, "message": "Unavailable in Codex Droid"}
            await self.send(reply)

    async def call(self, method, params, *, buffer_events=False):
        self.serial += 1
        request_id = self.serial
        async with asyncio.timeout(90):
            await self.send({"id": request_id, "method": method, "params": params})
            while True:
                value = await self.read()
                if "method" not in value and value.get("id") == request_id:
                    if "error" in value:
                        raise RpcError(value["error"]["message"][:650])
                    return value["result"]
                if buffer_events and value.get("method") in (
                    "item/started",
                    "item/completed",
                    "turn/completed",
                    "turn/plan/updated",
                    "model/rerouted",
                ):
                    self.pending.append(value)
                elif self.queue_thread and value.get("method") == "model/rerouted":
                    fields = value["params"]
                    if fields["threadId"] == self.queue_thread:
                        self.queued_models[fields["turnId"]] = fields["toModel"]

    async def event(self):
        return self.pending.popleft() if self.pending else await self.read()

    async def initialize(self):
        await self.call(
            "initialize",
            {
                "clientInfo": {"name": "codex_droid", "title": "Codex Droid", "version": "1"},
                "capabilities": {
                    "experimentalApi": True,
                    "requiredHumanApproval": True,
                    "optOutNotificationMethods": [
                        "item/commandExecution/outputDelta",
                        "item/reasoning/textDelta",
                        "item/reasoning/summaryTextDelta",
                        "item/agentMessage/delta",
                        "item/fileChange/outputDelta",
                    ],
                },
            },
        )
        await self.send({"method": "initialized"})


@asynccontextmanager
async def _connection(cwd):
    # Pass through local CLI configuration, not unrelated service credentials.
    public_keys = {
        "HOME",
        "USER",
        "LOGNAME",
        "SHELL",
        "PATH",
        "LANG",
        "DISPLAY",
        "WAYLAND_DISPLAY",
        "DBUS_SESSION_BUS_ADDRESS",
        "CODEX_HOME",
        "TMPDIR",
        "SSL_CERT_FILE",
        "SSL_CERT_DIR",
        "HTTP_PROXY",
        "HTTPS_PROXY",
        "ALL_PROXY",
        "NO_PROXY",
    }
    env = {k: v for k, v in os.environ.items() if k.upper() in public_keys or k.startswith(("XDG_", "LC_"))}
    binary = shutil.which("codex") or str(Path.home() / ".local/bin/codex")
    home = Path(env.get("CODEX_HOME", Path.home() / ".codex"))
    socket = home / "app-server-control/app-server-control.sock"
    if socket.is_socket():
        async with aiohttp.ClientSession(connector=aiohttp.UnixConnector(path=str(socket))) as client:
            try:
                async with asyncio.timeout(5):
                    ws = await client.ws_connect("http://localhost/", max_msg_size=64 * 1024 * 1024)
                    rpc = _Rpc(websocket=ws)
                    await rpc.initialize()
            except (OSError, aiohttp.ClientError, RpcError, TimeoutError):
                pass
            else:
                async with ws:
                    yield rpc
                    return
    process = await asyncio.create_subprocess_exec(
        binary,
        "app-server",
        "--listen",
        "stdio://",
        cwd=cwd,
        env=env,
        stdin=asyncio.subprocess.PIPE,
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.DEVNULL,
        limit=64 * 1024 * 1024,
    )
    try:
        rpc = _Rpc(process=process)
        await rpc.initialize()
        yield rpc
    finally:
        assert process.stdin is not None and process.stdout is not None
        process.stdin.close()

        # Drain residual notifications even during cancellation so the pipe cannot block exit.
        async def drain(stream: asyncio.StreamReader) -> None:
            while await stream.read(65536):
                pass

        reader = asyncio.create_task(drain(process.stdout))
        try:
            await asyncio.wait_for(process.wait(), 3)
        except TimeoutError:
            with suppress(ProcessLookupError):
                process.kill()
            await process.wait()
        finally:
            await reader


def _labels():
    return {
        "reasoning": tr("Обдумывает задачу", "Thinking"),
        "commandExecution": tr("Выполняет команду", "Running a command"),
        "fileChange": tr("Редактирует файлы", "Editing files"),
        "webSearch": tr("Ищет в интернете", "Searching the web"),
        "plan": tr("Обновляет план", "Updating the plan"),
        "collabAgentToolCall": tr("Работает с подзадачей", "Working on a subtask"),
        "contextCompaction": tr("Сжимает историю чата", "Compacting history"),
        "imageGeneration": tr("Создаёт изображение", "Generating an image"),
        "imageView": tr("Просматривает изображение", "Viewing an image"),
        "agentMessage": tr("Пишет ответ", "Writing a reply"),
    }


def _activity(item):
    kind = item["type"]
    if kind == "agentMessage" and item.get("phase") == "commentary" and item.get("text"):
        return " ".join(item["text"].split())[:270]
    if kind == "commandExecution":
        for action in item.get("commandActions", []):
            if action["type"] == "read":
                return tr("Читает ", "Reading ") + Path(action.get("name") or tr("файл", "file")).name[:80]
            if action["type"] == "search":
                return tr("Ищет по файлам", "Searching files")
            if action["type"] == "listFiles":
                return tr("Смотрит список файлов", "Listing files")
    if kind in ("mcpToolCall", "dynamicToolCall"):
        return tr("Инструмент · ", "Tool · ") + item["tool"][:90]
    return _labels().get(kind)


def _user_text(item):
    parts = []
    for part in item.get("content", []):
        kind = part.get("type")
        if kind == "text":
            text = part["text"]
            if re.fullmatch(r"\s*<(droid_context|realtime_delegation)>.*</\1>\s*", text, re.S):
                continue
            text = re.sub(
                r"^\s*<environment_context>.*?</environment_context>\s*", "", text, count=1, flags=re.S
            )
            reply = re.fullmatch(
                r"\s*<send_user_message_question_reply>(.*?)</send_user_message_question_reply>\s*",
                text,
                re.S,
            )
            if reply:
                with suppress(ValueError, KeyError, TypeError):
                    text = "\n".join(entry["answer"] for entry in json.loads(reply[1]))
            if text.strip():
                parts.append(text)
        elif kind in ("image", "localImage", "local_image"):
            parts.append("[Изображение]")
        elif kind in ("audio", "localAudio"):
            parts.append(tr("[Аудио]", "[Audio]"))
        elif kind in ("skill", "mention") and part.get("name"):
            parts.append(part["name"])
    return "\n".join(parts)


def _history_messages(items, *, include_images=False):
    # Older models omitted phase on assistant messages, including their progress updates.
    # The last unphased assistant message is the legacy final when no explicit final exists.
    legacy_answer = None
    if not any(i.get("phase") == "final_answer" and i.get("text") for i in items):
        legacy_answer = next(
            (
                i
                for i in reversed(items)
                if i["type"] == "agentMessage" and not i.get("phase") and i.get("text")
            ),
            None,
        )
    messages = []
    generated = [
        item["savedPath"]
        for item in items
        if include_images
        and item["type"] == "imageGeneration"
        and item.get("status") == "completed"
        and isinstance(item.get("savedPath"), str)
    ]
    for item in items:
        if item["type"] == "userMessage":
            text = _user_text(item)
            if text:
                paths = []
                if include_images:
                    paths = [
                        part["path"]
                        for part in item.get("content", [])
                        if part.get("type") in ("localImage", "local_image")
                        and isinstance(part.get("path"), str)
                    ]
                # Only the Android reader receives these references. It checks them
                # against the chat's archive and image roots before issuing an ID.
                messages.append(("Вы · " + text, paths) if paths else "Вы · " + text)
        elif item["type"] == "agentMessage" and (
            item.get("phase") == "final_answer" or item is legacy_answer
        ):
            if item.get("text"):
                answer = "Codex · " + item["text"]
                messages.append((answer, generated) if generated else answer)
                generated = []
        elif item["type"] == "plan" and item.get("text"):
            messages.append("Codex · " + item["text"])
    if generated:
        messages.append(("Codex · ", generated))
    return messages


_HISTORY_TURNS = 3
_LEGACY_CURSOR = "legacy:"


def _history_turn(turn, items, *, include_images=False):
    started = turn.get("startedAt")
    if not isinstance(started, (float, int)):
        started = 0
        # Older thread stores may only carry a UUIDv7 timestamp in the ID.
        with suppress(ValueError):
            identity = uuid.UUID(turn["id"])
            if identity.version == 7:
                started = (identity.int >> 80) / 1000
    messages = _history_messages(items, include_images=include_images)
    if include_images:
        # Preserve the text-only adapter API. The phone needs a stable turn identity
        # for reconciling its in-flight prompt with history after a steer.
        messages = [
            (*item, turn["id"]) if isinstance(item, tuple) else (item, [], turn["id"]) for item in messages
        ]
    return started, messages


async def _legacy_history_turns(rpc, chat_id, cursor, *, include_images=False):
    # Read-only fallback for app servers whose rollout store lacks native pagination.
    turns = (await rpc.call("thread/read", {"threadId": chat_id, "includeTurns": True}))["thread"]["turns"]
    end = len(turns)
    if cursor:
        anchor = cursor.removeprefix(_LEGACY_CURSOR)
        position = next((n for n, turn in enumerate(turns) if turn["id"] == anchor), None)
        if position is None:
            raise RpcError(
                tr("История изменилась. Откройте историю заново.", "History changed. Reopen this chat.")
            )
        end = position
    start = max(0, end - _HISTORY_TURNS)
    entries = [
        _history_turn(turn, turn["items"], include_images=include_images) for turn in turns[start:end]
    ]
    return entries, _LEGACY_CURSOR + turns[start]["id"] if start else None


def _paging_unavailable(exc):
    message = str(exc).lower()
    return any(s in message for s in ("not supported", "method not found", "unknown method"))


async def _pages(rpc: _Rpc, method: str, params: dict) -> AsyncIterator[list[dict]]:
    """Never interpret an interrupted listing as an empty or complete one."""
    seen: set[str] = set()
    cursor = None
    while True:
        page = await rpc.call(method, {**params, "cursor": cursor})
        rows = page.get("data") if isinstance(page, dict) else None
        if not isinstance(rows, list) or not all(isinstance(row, dict) for row in rows):
            raise RpcError(tr("Некорректный список от Codex.", "Invalid list from Codex."))
        cursor = page.get("nextCursor")
        if cursor is None or cursor == "":
            yield rows
            return
        if not isinstance(cursor, str) or cursor in seen:
            raise RpcError(
                tr("Не удалось дочитать список Codex.", "Could not finish reading the Codex list.")
            )
        seen.add(cursor)
        yield rows


async def _visible_turn_items(rpc, chat_id, turn_id):
    # Summary omits user messages added during a turn. Load full items in bounded batches so
    # command transcripts from a long turn cannot fill a single RPC frame.
    visible: list[dict] = []
    params = {"threadId": chat_id, "turnId": turn_id, "sortDirection": "asc", "limit": 32}
    async for rows in _pages(rpc, "thread/items/list", params):
        visible.extend(
            entry["item"]
            for entry in rows
            if entry["item"]["type"] in ("agentMessage", "userMessage", "plan", "imageGeneration")
        )
    return visible


def _answer(items):
    messages = [
        i for i in items if i["type"] == "agentMessage" and i.get("phase") != "commentary" and i.get("text")
    ]
    final = [i for i in messages if i.get("phase") == "final_answer"]
    plans = [i for i in items if i["type"] == "plan" and i.get("text")]
    return (final or plans or messages)[-1]["text"] if messages or plans else ""


def _completed(turn, final):
    if turn["status"] != "completed":
        detail = (turn.get("error") or {}).get("message") or turn["status"]
        raise RpcError(
            tr(f"Codex завершил ход со статусом {detail}", f"Codex finished with status {detail}")[:700]
        )
    return final or tr("Codex завершил ход без текстового ответа.", "Codex finished without a text reply.")


def _writer_held(chat_id):
    home = Path(os.environ.get("CODEX_HOME", Path.home() / ".codex"))
    try:
        with (home / "thread-writer-locks" / (str(uuid.UUID(chat_id)) + ".lock")).open("rb") as lock:
            fcntl.flock(lock, fcntl.LOCK_SH | fcntl.LOCK_NB)
    except BlockingIOError:
        return True
    except (FileNotFoundError, ValueError):
        return False
    return False


async def _queue_position(rpc, chat_id, queue_id):
    offset = 0
    try:
        async for rows in _pages(rpc, "thread/queue/list", {"threadId": chat_id, "limit": 100}):
            for i, entry in enumerate(rows):
                if entry["id"] == queue_id:
                    return offset + i
            offset += len(rows)
    except (RpcError, TimeoutError, KeyError) as exc:
        # Submission already happened. An incomplete read cannot establish its absence.
        raise CheckQueue("Check the queue on the PC before resending.") from exc
    return None


async def _resume(rpc, chat_id):
    # A newly started thread can briefly report idle while its history store opens.
    for delay in (0, 0.2, 0.5, 1.0):
        if delay:
            await asyncio.sleep(delay)
        try:
            return await rpc.call("thread/resume", {"threadId": chat_id, "excludeTurns": True})
        except RpcError as exc:
            if str(exc) != "list_turns is not supported yet" or delay == 1.0:
                raise


def _foreign_effort():
    return (
        tr(
            "Сейчас этим чатом управляет другой процесс Codex на ПК. ",
            "Another Codex process is handling this chat on the PC. ",
        )
        + tr(
            "Для отправки в его очередь откройте список моделей и выберите «Использовать настройки чата». ",
            "Queue a message with the existing chat settings. ",
        )
        + tr("Сменить модель или effort можно на ПК.", "You can change the model and effort on the PC.")
    )


def _settings(source, effort=None):
    mode = (source.get("collaborationMode") or {}).get("settings") or {}
    model = source.get("model") or mode.get("model")
    current = effort or source.get("reasoningEffort")
    if current is None and model and model == mode.get("model"):
        current = mode.get("reasoning_effort")
    return {"model": model, "effort": current}


async def _configured_model(rpc, workdir, chat_id=None, isolated=False):
    if chat_id:
        thread = (await rpc.call("thread/read", {"threadId": chat_id}))["thread"]
        settings = _settings(thread)
        busy = not isolated and thread["status"]["type"] == "notLoaded" and _writer_held(chat_id)
        return settings["model"], settings["effort"], thread.get("modelProvider"), busy
    config = (await rpc.call("config/read", {"cwd": str(workdir)}))["config"]
    requirements = (await rpc.call("configRequirements/read", {})).get("requirements") or {}
    defaults = (requirements.get("models") or {}).get("newThread") or {}
    model = defaults.get("model") or config.get("model")
    current = defaults.get("modelReasoningEffort") or config.get("model_reasoning_effort")
    provider = requirements.get("modelProvider") or config.get("model_provider")
    return model, current, provider, False


async def _catalog(rpc, provider, *, include_hidden=False):
    seen = set()
    params = {"includeHidden": include_hidden, "limit": 100}
    if provider:
        params["modelProvider"] = provider
    async for rows in _pages(rpc, "model/list", params):
        for item in rows:
            model = item.get("model")
            if not model or model in seen or (item.get("hidden") and not include_hidden):
                continue
            if provider and item.get("modelProvider") and item["modelProvider"] != provider:
                continue
            seen.add(model)
            yield item


def _model_entry(item):
    levels = list(
        dict.fromkeys(option["reasoningEffort"] for option in item.get("supportedReasoningEfforts", []))
    )
    default = item.get("defaultReasoningEffort")
    label = item.get("displayName") or item["model"]
    label = re.sub(r"^(GPT-[\d.]+)-", r"\1 ", label, flags=re.I)
    return {
        "model": item["model"],
        "label": label,
        "levels": levels,
        "current": default if default in levels or not levels else None,
    }


async def _model_efforts(rpc, model, current, provider=None, *, explicit=False):
    # Existing chats can use a legacy model hidden from the picker. Only
    # explicit selection is restricted to the currently visible catalog.
    async for item in _catalog(rpc, provider, include_hidden=not explicit):
        if model in (item["model"], item.get("id")) if model else item.get("isDefault") and not explicit:
            entry = _model_entry(item)
            return {
                "model": entry["model"],
                "current": current or entry["current"],
                "levels": entry["levels"],
            }
    if explicit:
        return {
            "model": model,
            "current": None,
            "levels": [],
            "unavailable": True,
            "note": tr(
                f"Модель {model} больше недоступна. Выберите другую в списке моделей.",
                f"{model} is unavailable. Select another model.",
            ),
        }
    return {
        "model": model or "Codex",
        "current": current,
        "levels": [],
        "note": tr(
            "Codex не передал доступные уровни для этой модели.",
            "Codex has not listed the available effort levels for this model.",
        ),
    }


async def _turn_overrides(rpc, model, effort, provider):
    choices = await _model_efforts(rpc, model, None, provider, explicit=True)
    if choices.get("unavailable"):
        raise RpcError(choices["note"])
    if effort is not None and effort not in choices["levels"]:
        raise RpcError(
            tr(
                f"Уровень {effort} недоступен для {choices['model']}. Выберите уровень в настройках чата.",
                f"{effort} is unavailable for {choices['model']}. Change effort in chat settings.",
            )
        )
    return choices["model"], effort or choices["current"]


def _format_window(window, fallback_name):
    minutes = window.get("windowDurationMins")
    name = fallback_name
    if isinstance(minutes, int) and minutes > 0:
        if minutes % 1440 == 0:
            name = tr(f"{minutes // 1440} дн.", f"{minutes // 1440}d")
        elif minutes % 60 == 0:
            name = tr(f"{minutes // 60} ч", f"{minutes // 60}h")
        else:
            name = tr(f"{minutes} мин", f"{minutes} min")
    used = window.get("usedPercent")
    remaining = None
    left = tr("остаток неизвестен", "remaining usage unknown")
    if type(used) in (int, float) and math.isfinite(used):
        remaining = max(0, min(100, 100 - used))
        left = tr(f"осталось {remaining:g}%", f"{remaining:g}% left")
    reset = window.get("resetsAt")
    stamp = tr("время обновления неизвестно", "reset time unknown")
    if isinstance(reset, (int, float)):
        with suppress(ValueError, OverflowError, OSError):
            local = datetime.fromtimestamp(reset).astimezone()
            stamp = tr(f"обновление {local:%d.%m %H:%M %Z}", f"resets {local:%d %b %H:%M %Z}")
    return f"{name} · {left}, {stamp}", (f"{name}  {remaining:g}%" if remaining is not None else "")


async def _list_projects(rpc):
    """Include empty projects. Older servers may expose only thread/list."""
    projects: list[dict] = []
    with suppress(RpcError, TimeoutError):
        async with asyncio.timeout(4):
            async for rows in _pages(rpc, "project/list", {"limit": 100}):
                projects.extend(rows)
            return projects
    # A partial catalog would hide folders from later pages. Fall back to the
    # Desktop snapshot if the request times out, fails or repeats a cursor.
    return []


class CodexAdapter:
    def __init__(self, cwd):
        self.cwd = Path(cwd).expanduser().resolve()

    async def fork(self, chat_id):
        async with _connection(self.cwd) as rpc:
            response = await rpc.call("thread/fork", {"threadId": chat_id, "excludeTurns": True})
            return response["thread"]["id"]

    async def model_options(self, chat_id=None, *, cwd=None, isolated=False):
        workdir = self.cwd if chat_id or cwd is None else Path(cwd).expanduser().absolute()
        async with _connection(workdir) as rpc:
            model, current, provider, busy = await _configured_model(rpc, workdir, chat_id, isolated)
            if busy:
                return {
                    "model": model or "Codex",
                    "current": current,
                    "models": [],
                    "note": _foreign_effort(),
                }
            models = []
            async for item in _catalog(rpc, provider):
                entry = _model_entry(item)
                models.append(entry)
                if model in (entry["model"], item.get("id")) if model else item.get("isDefault"):
                    model = entry["model"]
                    current = current or entry["current"]
            result = {"model": model or "Codex", "current": current, "models": models}
            if not models:
                result["unavailable"] = True
                result["note"] = tr(
                    "Codex не вернул доступные модели. Повторите список моделей позже.",
                    "No models returned. Open the picker again later.",
                )
            return result

    async def effort_options(self, chat_id=None, *, cwd=None, isolated=False, model=None):
        workdir = self.cwd if chat_id or cwd is None else Path(cwd).expanduser().absolute()
        async with _connection(workdir) as rpc:
            native, current, provider, busy = await _configured_model(rpc, workdir, chat_id, isolated)
            if busy:
                return {
                    "model": native or "Codex",
                    "current": current,
                    "levels": [],
                    "note": _foreign_effort(),
                }
            if model is not None:
                return await _model_efforts(rpc, model, None, provider, explicit=True)
            return await _model_efforts(rpc, native, current, provider)

    async def read_limits(self):
        async with _connection(self.cwd) as rpc:
            return await rpc.call("account/rateLimits/read", {"excludeResetCreditDetails": True})

    async def usage(self):
        result = await self.read_limits()
        buckets = dict(result.get("rateLimitsByLimitId") or {})
        main = result.get("rateLimits") or {}
        main_id = main.get("limitId") or "codex"
        if main and (main.get("primary") or main.get("secondary")):
            buckets.setdefault(main_id, main)
        summary_id = "codex" if "codex" in buckets else main_id
        summary = []
        lines = []
        for key, bucket in buckets.items():
            windows = [
                _format_window(bucket[k], name)
                for k, name in (
                    ("primary", tr("Основное окно", "Primary window")),
                    ("secondary", tr("Дополнительное окно", "Secondary window")),
                )
                if bucket.get(k)
            ]
            if windows:
                if len(buckets) > 1:
                    lines.append(bucket.get("limitName") or key)
                lines.extend(detail for detail, _ in windows)
                if key == summary_id:
                    summary = [short for _, short in windows if short]
        if not lines:
            lines.append(
                tr(
                    "Codex пока не передал данные по окнам лимита.",
                    "Codex has not reported its usage windows yet.",
                )
            )
        if result.get("ordinaryUsageAllowed") is False:
            lines.append(
                tr(
                    "По данным Codex обычные запросы сейчас недоступны.",
                    "Codex says regular requests are currently unavailable.",
                )
            )
        return dict(
            text="\n".join(lines),
            summary="  ·  ".join(summary),
            blocked=result.get("ordinaryUsageAllowed") is False,
        )

    async def list_chats(self, *, details=False):
        chats, _ = await self.list_library(details=details)
        return chats

    async def list_library(self, *, details=True):
        """Read both catalogs over one connection, including projects with no threads."""
        chats = []
        async with _connection(self.cwd) as rpc:
            params = {
                "limit": 100,
                "sortKey": "updated_at",
                "useStateDbOnly": True,
                "modelProviders": [],
                "sourceKinds": ["cli", "vscode", "exec", "appServer"],
            }
            async for rows in _pages(rpc, "thread/list", params):
                for t in rows:
                    title = t.get("name") or t.get("preview") or tr("Чат Codex", "Codex chat")
                    chats.append(
                        {
                            "id": t["id"],
                            "cwd": t["cwd"],
                            "project_id": t.get("projectId"),
                            "title": " ".join(title.split())[:180],
                        }
                    )
                    if details:
                        chats[-1].update(
                            updated=t.get("updatedAt") or 0,
                            model=t.get("model") or "",
                            effort=t.get("reasoningEffort") or "",
                            active=(t.get("status") or {}).get("type") == "active",
                        )
            if details:
                # Another desktop process can own a live thread which is "notLoaded" here.
                # Only query held locks and fetch no message bodies. Idle windows also hold locks.
                busy = await asyncio.to_thread(
                    lambda: [chat for chat in chats if chat["active"] or _writer_held(chat["id"])]
                )
                for chat in busy:
                    try:
                        page = await rpc.call(
                            "thread/turns/list",
                            dict(threadId=chat["id"], limit=1, itemsView="notLoaded", sortDirection="desc"),
                        )
                    except RpcError:
                        continue
                    turn = next(iter(page.get("data") or []), None)
                    chat["active"] = bool(
                        turn
                        and turn.get("completedAt") is None
                        and turn.get("status") not in ("completed", "failed")
                    )
                    if chat["active"] and turn is not None:
                        chat["started"] = turn.get("startedAt") or 0
            return chats, await _list_projects(rpc) if details else []

    async def history_turns(self, chat_id, cursor=None, *, include_images=False):
        async with _connection(self.cwd) as rpc:
            if cursor and cursor.startswith(_LEGACY_CURSOR):
                return await _legacy_history_turns(rpc, chat_id, cursor, include_images=include_images)
            params = {
                "threadId": chat_id,
                "sortDirection": "desc",
                "limit": _HISTORY_TURNS,
                "itemsView": "notLoaded",
                "cursor": cursor,
            }
            try:
                page = await rpc.call("thread/turns/list", params)
            except RpcError as exc:
                if cursor or not _paging_unavailable(exc):
                    raise
                return await _legacy_history_turns(rpc, chat_id, None, include_images=include_images)
            entries = []
            try:
                for turn in reversed(page["data"]):
                    items = await _visible_turn_items(rpc, chat_id, turn["id"])
                    entries.append(_history_turn(turn, items, include_images=include_images))
            except RpcError as exc:
                if not _paging_unavailable(exc):
                    raise
                # Some stores support turn pagination but not item pagination.
                page = await rpc.call("thread/turns/list", {**params, "itemsView": "full"})
                entries = [
                    _history_turn(turn, turn["items"], include_images=include_images)
                    for turn in reversed(page["data"])
                ]
            return entries, page.get("nextCursor")

    async def history_page(self, chat_id, cursor=None, *, include_images=False):
        turns, older = await self.history_turns(chat_id, cursor, include_images=include_images)
        return [text for _, messages in turns for text in messages], older

    async def history(self, chat_id):
        messages, _ = await self.history_page(chat_id)
        return "\n\n".join(messages) or tr(
            "В этом чате пока нет переписки.", "No messages in this chat yet."
        )

    async def run(
        self,
        chat_id,
        prompt,
        on_event,
        *,
        context="",
        cwd=None,
        project_id=None,
        workspace_roots=None,
        effort=None,
        images=(),
        model=None,
        observer=None,
        mode=None,
        persist_images=None,
        full_access=False,
    ):
        if mode not in (None, "plan", "default"):
            raise RpcError(tr("Неизвестный режим Codex.", "Unknown Codex mode."))
        if chat_id and full_access:
            raise RpcError(
                tr(
                    "Полный доступ можно выбрать при создании чата.",
                    "Select full access when creating a chat.",
                )
            )

        async def message(tid):
            # A newly created thread gets its ID only after thread/start.
            paths = await persist_images(tid, images) if images and persist_images else images
            return [
                {"type": "text", "text": prompt, "text_elements": []},
                *({"type": "localImage", "path": str(path)} for path in paths),
            ]

        workdir = Path(cwd).expanduser().absolute() if cwd is not None and not chat_id else self.cwd
        if not workdir.is_dir():
            raise RpcError(
                tr(f"Папка проекта недоступна: {workdir}", f"Project directory unavailable · {workdir}")
            )
        async with _connection(workdir) as rpc:
            if chat_id:
                try:
                    response = await _resume(rpc, chat_id)
                except RpcError as exc:
                    if "active writer" not in str(exc).lower():
                        raise
                    if mode:
                        raise RpcError(
                            tr(
                                "Сменить режим можно, когда чат освободится на ПК.",
                                "Wait until the PC finishes this task to change modes.",
                            )
                        ) from None
                    if model is not None or effort is not None:
                        raise RpcError(_foreign_effort()) from None
                    return await self._queued(
                        rpc, chat_id, await message(chat_id), context, on_event, settings=None
                    )
                if model is not None:
                    model, effort = await _turn_overrides(rpc, model, effort, response.get("modelProvider"))
            else:
                options: dict = {"cwd": str(workdir)}
                if full_access:
                    options["sandbox"] = "danger-full-access"
                if project_id:
                    try:
                        project = (await rpc.call("project/read", {"projectId": project_id}))["project"]
                    except RpcError as exc:
                        # Older Desktop projects can have only a sidebar ID. Their cwd remains usable.
                        if not str(exc).lower().startswith("project not found:"):
                            raise
                    else:
                        options["projectId"] = project["id"]
                        if workspace_roots is None:
                            workspace_roots = [root["path"] for root in project["roots"]]
                if workspace_roots:
                    roots = [str(Path(root).expanduser().absolute()) for root in workspace_roots]
                    if cwd is None:
                        options["cwd"] = roots[0]
                    options["runtimeWorkspaceRoots"] = list(dict.fromkeys([options["cwd"], *roots]))
                if model is not None:
                    # Check before creating the thread, so an obsolete picker
                    # cannot leave an empty chat or trigger a provider fallback.
                    _, _, provider, _ = await _configured_model(rpc, Path(options["cwd"]))
                    model, effort = await _turn_overrides(rpc, model, effort, provider)
                    options.update(model=model, allowProviderModelFallback=False)
                    if effort is not None:
                        options["config"] = {"model_reasoning_effort": effort}
                response = await rpc.call("thread/start", options)
                if full_access and (response.get("sandbox") or {}).get("type") != "dangerFullAccess":
                    raise RpcError(
                        tr(
                            "Codex на ПК не подтвердил полный доступ.",
                            "Codex on the PC did not confirm full access.",
                        )
                    )
                chat_id = response["thread"]["id"]
            if model is None and effort is not None:
                choices = await _model_efforts(
                    rpc, response["model"], response.get("reasoningEffort"), response.get("modelProvider")
                )
                if effort not in choices["levels"]:
                    raise RpcError(
                        tr(
                            f"Уровень {effort} недоступен для {choices['model']}. Выберите уровень в настройках чата.",
                            f"{effort} is unavailable for {choices['model']}. Change effort in chat settings.",
                        )
                    )
            overrides = {}
            if model is not None:
                overrides["model"] = model
            if effort is not None:
                overrides["effort"] = effort
            settings = (
                {"model": model, "effort": effort} if model is not None else _settings(response, effort)
            )
            if mode:
                options = {"model": settings["model"]}
                if settings.get("effort"):
                    options["reasoning_effort"] = settings["effort"]
                overrides["collaborationMode"] = {"mode": mode, "settings": options}
            if response["thread"]["status"]["type"] == "active":
                if mode:
                    raise RpcError(
                        tr(
                            "Сменить режим можно, когда чат освободится на ПК.",
                            "Wait until the PC finishes this task to change modes.",
                        )
                    )
                if overrides:
                    await rpc.call("thread/settings/update", {"threadId": chat_id, **overrides})
                return await self._queued(
                    rpc,
                    chat_id,
                    await message(chat_id),
                    context,
                    on_event,
                    settings=settings,
                    requested_effort=effort,
                )
            await on_event("session", chat_id)
            await on_event("settings", settings)
            rpc.on_event = on_event
            params = {"threadId": chat_id, "input": await message(chat_id), **overrides}
            if context:
                params["additionalContext"] = {"droid": {"kind": "application", "value": context}}
            # If /stop races with dispatch, finish receiving the ID before interrupting.
            start = asyncio.create_task(rpc.call("turn/start", params, buffer_events=True))
            steering = {}
            try:
                result = await asyncio.shield(start)
                turn_id = rpc.own_turn = result["turn"]["id"]
                await on_event("turn_id", turn_id)
                if observer:

                    async def steer(text):
                        # Keep a single reader on this RPC connection. A later turn cannot
                        # accidentally receive a message meant for the previous one.
                        rpc.serial += 1
                        key = rpc.serial
                        pending = steering[key] = asyncio.get_running_loop().create_future()
                        try:
                            await rpc.send(
                                {
                                    "method": "turn/steer",
                                    "id": key,
                                    "params": {
                                        "threadId": chat_id,
                                        "expectedTurnId": turn_id,
                                        "input": [{"type": "text", "text": text, "text_elements": []}],
                                    },
                                }
                            )
                            async with asyncio.timeout(12):
                                await pending
                        finally:
                            steering.pop(key, None)

                    await observer("turn", steer)
                final: list[dict] = []
                while True:
                    event = await rpc.event()
                    if "method" not in event and event.get("id") in steering:
                        future = steering[event["id"]]
                        if not future.done():
                            if event.get("error"):
                                future.set_exception(
                                    RpcError(
                                        tr(
                                            "Codex не принял уточнение. Проверьте ход задачи.",
                                            "Codex did not accept the follow-up. Check progress.",
                                        )
                                    )
                                )
                            else:
                                future.set_result(True)
                        continue
                    fields = event.get("params", {})
                    if fields.get("threadId") != chat_id:
                        continue
                    method = event.get("method")
                    if method == "turn/completed" and fields["turn"]["id"] == turn_id:
                        return chat_id, _completed(
                            fields["turn"], _answer(final) or _answer(fields["turn"]["items"])
                        )
                    if method == "model/rerouted" and fields.get("turnId") == turn_id:
                        settings = {**settings, "model": fields["toModel"]}
                        await on_event("settings", settings)
                    if observer and method == "turn/plan/updated" and fields.get("turnId") == turn_id:
                        await observer("plan", fields.get("plan") or [])
                    if fields.get("turnId") != turn_id or method not in ("item/started", "item/completed"):
                        continue
                    item = fields["item"]
                    if (
                        observer
                        and method == "item/completed"
                        and item["type"] in ("fileChange", "commandExecution")
                    ):
                        await observer("activity", item)
                    if method == "item/completed" and item["type"] in ("agentMessage", "plan"):
                        final.append(item)
                        if observer and item.get("phase") == "commentary" and item.get("text"):
                            await on_event("progress", _activity(item))
                    elif method == "item/completed":
                        continue
                    status = _activity(item)
                    if status:
                        await on_event("progress", status)
            except asyncio.CancelledError:
                started = await start
                await rpc.call("turn/interrupt", {"threadId": chat_id, "turnId": started["turn"]["id"]})
                raise
            finally:
                for pending in steering.values():
                    if not pending.done():
                        pending.set_exception(
                            RpcError(
                                tr(
                                    "Ход завершён. Проверьте историю перед повтором.",
                                    "Turn finished. Check the history before resending.",
                                )
                            )
                        )

    async def _queued(
        self, rpc, chat_id, user_input, context, on_event, *, settings, requested_effort=None
    ):
        # The owning desktop consumes the persisted queue. Match our user message ID even
        # if somebody at the computer finishes another turn or sends a different message.
        await on_event("session", chat_id)
        rpc.queue_thread = chat_id
        if settings is not None:
            await on_event("settings", settings)
        if context:
            user_input = [
                *user_input,
                {
                    "type": "text",
                    "text": f"<droid_context>\n{context}\n</droid_context>",
                    "text_elements": [],
                },
            ]
        client_id = str(uuid.uuid4())
        enqueue = asyncio.create_task(
            rpc.call(
                "thread/queue/add",
                {"threadId": chat_id, "input": user_input, "clientUserMessageId": client_id},
            )
        )
        turn_id = None
        previous = None
        missing_since = None
        idle_since = None
        owns_recovered_thread = False
        recovery = None
        writer_missing = False
        try:
            result = await asyncio.shield(enqueue)
            queue_id = result["queuedSubmission"]["id"]
            await on_event(
                "progress", tr("Сообщение в очереди открытого чата Codex", "Message queued on the PC")
            )
            while True:
                page = await rpc.call(
                    "thread/turns/list",
                    {"threadId": chat_id, "limit": 8, "itemsView": "summary", "sortDirection": "desc"},
                )
                for turn in page["data"]:
                    if not any(item.get("clientId") == client_id for item in turn["items"]):
                        continue
                    if turn_id is None:
                        await on_event("turn_id", turn["id"])
                        # The owner can change its settings while our message is queued.
                        # A separate writer exposes its persisted settings through thread/read.
                        try:
                            async with asyncio.timeout(2):
                                thread = (await rpc.call("thread/read", {"threadId": chat_id}))["thread"]
                        except (RpcError, TimeoutError):
                            pass
                        else:
                            latest = _settings(thread)
                            latest["model"] = latest["model"] or (settings or {}).get("model")
                            latest["effort"] = latest["effort"] or requested_effort
                            if latest != settings:
                                settings = latest
                                await on_event("settings", settings)
                    turn_id = turn["id"]
                    rerouted = rpc.queued_models.pop(turn_id, None)
                    if rerouted:
                        settings = {**(settings or _settings({})), "model": rerouted}
                        await on_event("settings", settings)
                    # Disk-only reads report 'interrupted' while another writer is still running.
                    if turn.get("completedAt") is not None or turn["status"] in ("completed", "failed"):
                        return chat_id, _completed(turn, _answer(turn["items"]))
                    if turn["status"] == "interrupted" and not _writer_held(chat_id):
                        # Read again in case the writer completed and released its lock after our query.
                        if writer_missing:
                            raise RpcError(
                                tr(
                                    "Codex на компьютере закрыл этот ход до завершения.",
                                    "Codex on the computer closed the turn early.",
                                )
                            )
                        writer_missing = True
                    else:
                        writer_missing = False
                    if rpc.shared or owns_recovered_thread:
                        rpc.own_turn = turn_id
                        rpc.on_event = on_event
                    recent = await rpc.call(
                        "thread/items/list",
                        {"threadId": chat_id, "turnId": turn_id, "limit": 8, "sortDirection": "desc"},
                    )
                    status = next(
                        (s for entry in recent["data"] if (s := _activity(entry["item"]))),
                        tr("Codex работает", "Codex is working"),
                    )
                    if previous != status:
                        await on_event("progress", status)
                        previous = status
                    break
                else:
                    position = await _queue_position(rpc, chat_id, queue_id)
                    if position is None:
                        idle_since = None
                        # The owner dequeues just before persisting the first user item.
                        if missing_since is None:
                            missing_since = time.monotonic()
                        elif time.monotonic() - missing_since > 8:
                            raise CheckQueue(
                                tr(
                                    "Сообщение исчезло из очереди Codex до начала хода.",
                                    "The message left the queue before the turn started.",
                                )
                            )
                    elif not owns_recovered_thread and not await asyncio.to_thread(_writer_held, chat_id):
                        try:
                            resumed = await _resume(rpc, chat_id)
                        except RpcError as exc:
                            if "active writer" not in str(exc).lower():
                                raise
                        else:
                            owns_recovered_thread = True
                            rpc.on_event = on_event
                            # A new owner can resume an idle thread without consuming its queue.
                            # Start only our persisted submission, never a new message or another
                            # person's entry. Recheck after acquiring the writer lock.
                            if resumed["thread"]["status"]["type"] == "idle":
                                position = await _queue_position(rpc, chat_id, queue_id)
                                if position is None:
                                    continue
                                if position:
                                    # An earlier submission is not ours to start or remove.
                                    removed = await rpc.call(
                                        "thread/queue/delete",
                                        {"threadId": chat_id, "queuedSubmissionId": queue_id},
                                    )
                                    if removed.get("deleted"):
                                        raise IdleDesktop()
                                    continue
                                recovery = asyncio.create_task(
                                    rpc.call(
                                        "thread/queue/start",
                                        {"threadId": chat_id, "queuedSubmissionId": queue_id},
                                    )
                                )
                                try:
                                    started = await asyncio.shield(recovery)
                                except RpcError as exc:
                                    raise CheckQueue("Check the queue on the PC before resending.") from exc
                                rpc.own_turn = started["turn"]["id"]
                                continue
                    else:
                        # A *separate* desktop process can keep the writer lock while idle.
                        # Its queue runs automatically only at the end of an active turn.
                        # In a disk-only view a running turn is reported as interrupted
                        # without completedAt. Never withdraw a message in that case.
                        latest = next(iter(page["data"]), None)
                        if (
                            latest
                            and latest.get("completedAt") is None
                            and latest.get("status")
                            not in (
                                "completed",
                                "failed",
                            )
                        ):
                            idle_since = None
                        elif idle_since is None:
                            idle_since = time.monotonic()
                        elif time.monotonic() - idle_since >= 8:
                            removed = await rpc.call(
                                "thread/queue/delete", {"threadId": chat_id, "queuedSubmissionId": queue_id}
                            )
                            if removed.get("deleted"):
                                raise IdleDesktop()
                            # The owner may have picked it up between the two RPCs.
                            idle_since = None
                await asyncio.sleep(2)
        except asyncio.CancelledError:
            result = await enqueue
            queue_id = result["queuedSubmission"]["id"]
            if recovery is not None:
                turn_id = (await recovery)["turn"]["id"]
            result = await rpc.call(
                "thread/queue/delete", {"threadId": chat_id, "queuedSubmissionId": queue_id}
            )
            if result.get("deleted"):
                raise
            if turn_id:
                try:
                    await rpc.call("turn/interrupt", {"threadId": chat_id, "turnId": turn_id})
                except RpcError:
                    pass
                else:
                    raise
            raise ExternalTurn(
                tr(
                    "Слежение остановлено. Сообщение уже забрал Codex на ПК. Остановить этот ход можно в открытом чате Codex.",
                    "Stopped watching. The PC picked up this message. Stop the turn in the open Codex chat.",
                )
            ) from None
