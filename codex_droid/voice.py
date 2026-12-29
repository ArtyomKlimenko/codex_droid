"""Recognize voice messages on this computer."""

import asyncio
import io
import logging
import os
import sys
from importlib.metadata import PackageNotFoundError, version
from pathlib import Path

INSTALL = "pipx inject codex-droid 'faster-whisper==1.2.1' 'av==18.1.1' --force"
STAGES = {11: "imports", 12: "decode", 13: "model", 14: "inference"}


def _installed(package):
    try:
        return version(package)
    except PackageNotFoundError:
        return "missing"


def _log(stage, error):
    logging.warning(
        "Voice stage=%s error=%s faster-whisper=%s av=%s",
        stage,
        error,
        _installed("faster-whisper"),
        _installed("av"),
    )


def model_directory():
    return Path(os.getenv("CODEX_DROID_VOICE_MODEL", "~/.cache/codex-droid/whisper")).expanduser()


def _ready(directory):
    return all((directory / name).is_file() for name in ("model.bin", "tokenizer.json", "config.json"))


def check_decoder():
    """Run the exact M4A decoder used by the worker without user files or network access."""
    import av
    from faster_whisper.audio import decode_audio

    sample = io.BytesIO()
    with av.open(sample, mode="w", format="ipod") as dest:
        stream = dest.add_stream("aac", rate=44100)
        stream.layout = "mono"
        frame = av.AudioFrame(format="fltp", layout="mono", samples=4096)
        frame.sample_rate = 44100
        frame.planes[0].update(bytes(frame.planes[0].buffer_size))
        for packet in stream.encode(frame):
            dest.mux(packet)
        for packet in stream.encode(None):
            dest.mux(packet)
    sample.seek(0)
    if not decode_audio(sample).size:
        raise ValueError("Empty M4A sample")


def install_model():
    """Fetch weights only on explicit request. The worker always runs offline."""
    os.environ["HF_HUB_DISABLE_TELEMETRY"] = "1"
    try:
        check_decoder()
        from faster_whisper.utils import download_model
    except Exception as err:
        _log("decoder check", type(err).__name__)
        raise ValueError(f"M4A check failed. Install .[voice] or run {INSTALL}") from None
    if not _ready(model_directory()):
        try:
            download_model("small", output_dir=str(model_directory()))
        except Exception as err:
            _log("model download", type(err).__name__)
            raise ValueError("Voice model download failed. Check free space and connectivity.") from None
    if not _ready(model_directory()):
        raise ValueError("Missing voice model files. Run codex-droid voice again.")
    print("Voice model ready. Record a voice note in the app.")


async def transcribe(path: Path | str) -> str:
    """Return the transcript. Cancelling the task stops speech recognition."""
    from importlib.util import find_spec

    from .lang import tr

    model_dir = model_directory()
    python = sys.executable
    if not find_spec("faster_whisper") or not find_spec("av") or not _ready(model_dir):
        raise RuntimeError(
            tr(
                "Установите набор voice и запустите codex-droid voice на ПК.",
                "Install the voice extra and run codex-droid voice on the PC.",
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
        error = stdout.decode("ascii", "ignore")
        _log(
            STAGES.get(process.returncode, "worker"),
            error if error.isidentifier() and len(error) < 80 else "worker",
        )
        if process.returncode in (11, 12):
            raise RuntimeError(
                tr(
                    "Не удалось прочитать M4A. Проверьте запись и запустите codex-droid voice на ПК.",
                    "Could not decode M4A. Check the recording and run codex-droid voice on the PC.",
                )
            )
        if process.returncode == 13:
            raise RuntimeError(
                tr(
                    "Не удалось загрузить модель диктовки. Проверьте файлы модели на ПК.",
                    "Could not load the speech model. Check the model files on the PC.",
                )
            )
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
    stage = 11
    try:
        from faster_whisper import WhisperModel
        from faster_whisper.audio import decode_audio

        stage = 12
        samples = decode_audio(audio)
        stage = 13
        model = WhisperModel(
            model_dir,
            device="cpu",
            compute_type="int8",
            local_files_only=True,
            cpu_threads=min(os.cpu_count() or 1, 4),
            num_workers=1,
        )
        stage = 14
        return _infer(model, samples)
    except Exception as exc:
        sys.stdout.buffer.write(type(exc).__name__.encode("ascii", "ignore"))
        raise SystemExit(stage) from None


def _infer(model, audio):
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
