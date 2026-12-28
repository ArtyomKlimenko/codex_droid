"""Recognize voice messages on this computer."""

import asyncio
import os
import sys
from pathlib import Path


def model_directory():
    return Path(os.getenv("CODEX_DROID_VOICE_MODEL", "~/.cache/codex-droid/whisper")).expanduser()


def install_model():
    """Fetch weights only on explicit request. The worker always runs offline."""
    os.environ["HF_HUB_DISABLE_TELEMETRY"] = "1"
    try:
        from faster_whisper.utils import download_model
    except ImportError as err:
        raise ValueError(
            "Install the voice extra first. With pipx run 'pipx inject codex-droid faster-whisper'."
        ) from err
    download_model("small", output_dir=str(model_directory()))
    print("Voice model ready. Record a voice note in the app.")


async def transcribe(path: Path | str) -> str:
    """Return the transcript. Cancelling the task stops speech recognition."""
    from importlib.util import find_spec

    from .lang import tr

    model_dir = model_directory()
    python = sys.executable
    if not find_spec("faster_whisper") or not all(
        (model_dir / name).is_file() for name in ("model.bin", "tokenizer.json")
    ):
        raise RuntimeError(
            tr(
                "Для диктовки установите faster-whisper и запустите codex-droid voice на ПК.",
                "Install faster-whisper and run codex-droid voice on the PC to enable dictation.",
            )
        )

    process = await asyncio.create_subprocess_exec(
        str(python),
        "-I",
        str(Path(__file__).resolve()),
        str(model_dir.resolve()),
        str(Path(path).resolve(strict=True)),
        stdin=asyncio.subprocess.DEVNULL,
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.DEVNULL,
    )
    try:
        stdout, _ = await process.communicate()
    finally:
        if process.returncode is None:
            try:
                process.kill()
            except ProcessLookupError:
                pass
            await process.wait()
    if process.returncode:
        raise RuntimeError(
            tr(
                "Не удалось распознать голосовое сообщение на компьютере.",
                "Could not transcribe audio on the PC.",
            )
        )
    text = stdout.decode("utf-8").strip()
    if not text:
        raise ValueError(
            tr(
                "Речь не распознана. Попробуйте записать сообщение ещё раз.",
                "No speech recognized. Try recording again.",
            )
        )
    return text


def _recognize(model_dir: str, audio: str) -> str:
    # Explicit local tokenizer and model keep audio and inference on this host.
    os.environ["HF_HUB_OFFLINE"] = "1"
    from faster_whisper import WhisperModel

    model = WhisperModel(
        model_dir,
        device="cpu",
        compute_type="int8",
        local_files_only=True,
        cpu_threads=min(os.cpu_count() or 1, 4),
        num_workers=1,
    )
    segments, _ = model.transcribe(
        audio,
        language=os.getenv("CODEX_DROID_VOICE_LANGUAGE") or None,
        vad_filter=True,
        beam_size=3,
        # Leave room for soft initial consonants and pauses in short commands.
        vad_parameters={"threshold": 0.3, "speech_pad_ms": 800, "min_silence_duration_ms": 1500},
        condition_on_previous_text=False,
    )
    return " ".join(segment.text.strip() for segment in segments if segment.text.strip())


if __name__ == "__main__":
    sys.stdout.buffer.write(_recognize(sys.argv[1], sys.argv[2]).encode("utf-8"))
