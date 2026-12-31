"""Synthetic chats, files and turns. Never reads the user’s Codex sessions."""

import asyncio
import json
import os
import re
import time
import uuid
from pathlib import Path

from codex_droid.library import Library
from codex_droid.server import Service


def projects(root):
    os.environ["CODEX_HOME"] = str(root)
    folders = ["Погода", "Приложения", "Инструменты", "Сайт", "Учёба", "Наброски"]
    state = {
        "local-projects": {
            f"p{i}": {"name": name, "rootPaths": [str(root / name)]} for i, name in enumerate(folders)
        }
    }
    for name in folders:
        (root / name).mkdir(exist_ok=True)
    (root / ".codex-global-state.json").write_text(json.dumps(state))
    return folders


class Fake:
    def __init__(self, root, delay=0.1):
        self.delay = delay
        self.root = root
        self.folders = projects(root)
        self.records = {}
        self.history: dict[str, list[str | tuple[str, list[str], str]]] = {}
        titles = [
            "Прогноз погоды на неделю",
            "Клиент для домашнего компьютера",
            "Проверить сборку и обновить документацию",
            "Вёрстка главной страницы",
            "Визуализация чисел Фибоначчи",
            "Идеи на выходные",
            "Добавить график осадков",
            "Уведомления о готовых ответах",
            "Разобраться с расходом памяти на слабых телефонах",
            "Редизайн страницы загрузки",
            "Нарисовать карту звёзд",
            "Заметки к проекту",
        ]
        self.models = [
            dict(
                label="GPT-6.3 Astra",
                model="gpt-6.3-astra",
                current="high",
                levels=["low", "medium", "high", "xhigh"],
            ),
            dict(
                label="GPT-6.2 Sol", model="gpt-6.2-sol", current="medium", levels=["low", "medium", "high"]
            ),
            dict(label="GPT-6.1 Terra", model="gpt-6.1-terra", current="low", levels=["low", "medium"]),
        ]
        for i in range(206):
            tid = "mobile%d" % i
            self.records[tid] = dict(
                id=tid,
                title=titles[i] if i < len(titles) else "Проект № %d" % (i + 1),
                updated=int(time.time() - 50 - i * i * 211),
                cwd=str(root / self.folders[i % 6]),
                project_id=f"p{i % 6}",
                model=self.models[i % 3]["model"],
                effort=["xhigh", "medium", "low"][i % 3],
                active=False,
            )
            self.history[tid] = [
                "Вы · Что уже готово в этом проекте?",
                "Codex · Подготовил тестовую сборку. Она открывается на Android 9. Можно проверить на маленьком экране.",
                "Вы · Покажи, что изменилось сегодня",
                "Codex · **Обновил приложение** и проверил последние изменения.\n\n- Добавил выбор модели и уровня effort.\n- Вынес папки в отдельную вкладку.\n- Сохранил черновики для каждого чата.\n\nГотовый файл доступен в меню чата.",
            ]
        self.count = 0
        self.received = []
        self.steers = []

    async def list_library(self):
        return [r.copy() for r in self.records.values()], []

    async def model_options(self, *args, **kw):
        return dict(model=self.models[0]["model"], current="xhigh", models=self.models)

    async def history_page(self, tid, cursor, *, include_images=False):
        if cursor == "old":
            return ["Вы · Первое сообщение", "Codex · Старое сообщение.\n" + ("Тест истории. " * 900)], None
        return self.history[tid].copy(), "old" if tid.startswith("mobile") else None

    async def usage(self):
        return dict(
            text="5 ч · осталось 82%, обновление 28.12 03:15 UTC\n7 дн. · осталось 43%, обновление 01.01 00:00 UTC",
            summary="5 ч  82%  ·  7 дн.  43%",
            blocked=False,
        )

    async def run(self, tid, text, event, context, model=None, effort=None, images=(), observer=None, **kw):
        self.count += 1
        self.received.append((text, model, effort))
        if not tid:
            tid = str(uuid.uuid4())
            self.records[tid] = dict(
                id=tid,
                title=text,
                updated=int(time.time()),
                cwd=str(kw["cwd"]),
                project_id=kw.get("project_id"),
                model=model or "gpt-6.3-astra",
                effort=effort or "xhigh",
                active=False,
            )
            self.history[tid] = []
        await event("session", tid)
        turn = str(uuid.uuid4())
        await event("turn_id", turn)
        await event("settings", dict(model=model or "gpt-6.3-astra", effort=effort or "xhigh"))
        if images:
            paths = await kw["persist_images"](tid, images)
            self.history[tid].append(
                ("Вы · " + text + "\n[Изображение]" * len(paths), list(map(str, paths)), turn)
            )
        else:
            self.history[tid].append(("Вы · " + text, [], turn))

        async def steer(msg):
            self.steers.append(msg)
            self.history[tid].append(("Вы · " + msg, [], turn))

        await observer("turn", steer)
        await event("progress", "Изучаю структуру проекта")
        await asyncio.sleep(self.delay)
        if "slow" in text:
            await asyncio.sleep(130)
        if "hold" in text:
            await asyncio.sleep(8)
        answer = ""
        if "question" in text:
            answer = await event(
                "control",
                dict(
                    header="Формат",
                    prompt="В каком виде прислать результат?",
                    choices=["Документ Word", "Таблица", "Текст в чате"],
                    other=True,
                    descriptions=[
                        "Можно открыть и править на компьютере.",
                        "Для сортировки и расчётов.",
                        "Короткий ответ без вложения.",
                    ],
                ),
            )
        if "approval" in text:
            answer += " · " + await event(
                "control",
                dict(
                    prompt="Создать тестовый документ в папке проекта?",
                    choices=["Разрешить один раз", "Отклонить"],
                    approval=True,
                ),
            )
        await event("progress", "Проверяю итоговый файл")
        await observer(
            "activity",
            {
                "type": "fileChange",
                "changes": [
                    {
                        "path": "app/title.txt",
                        "kind": {"type": "update"},
                        "diff": "@@ -1 +1 @@\n-Привет\n+Добрый день",
                    }
                ],
            },
        )
        await asyncio.sleep(self.delay)
        target = re.search(r"in (/[^\n]+?/files)\.", context)
        if target is None:
            raise AssertionError("Missing outbox in the fixture context")
        out = Path(target[1])
        (out / "Ответ.txt").write_text("Проверка файла\n" + answer + "\n")
        msg = ("Готово. " + answer).strip() + "\n[[DROID_FILE:Ответ.txt]]"
        self.history[tid].append("Codex · " + msg)
        self.records[tid]["updated"] = int(time.time())
        return tid, msg


def make(root, delay=0.1):
    return Service(root, Library(root, Fake(root, delay), workspace=root))
